package io.github.solvai.pocketcompanion

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Keeps a mono AudioRecord session alive and hands audio to the consumer in 100 ms float chunks. */
class MicRecorder(
    private val context: Context,
    private val rate: Int,
    private val onSamples: (FloatArray) -> Unit,
    private val captureRawAudio: Boolean = false
) {
    private val rawCapture = if (captureRawAudio) ShortArray(rate * 8) else null
    private var rawCount = 0

    @Volatile
    var echoCancellationEnabled: Boolean = false
        private set

    @Volatile
    private var running = false
    @Volatile
    private var stopRequested = false
    @Volatile
    private var activeRecord: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile
    private var recorded = 0L

    @SuppressLint("MissingPermission")
    fun start(onUnexpectedStop: (() -> Unit)? = null): Boolean {
        if (thread?.isAlive == true) {
            Diag.log("MIC ERROR: previous recording thread is still alive")
            return false
        }

        val minBuffer = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING)
        if (minBuffer <= 0) {
            Diag.log("MIC ERROR: invalid minimum buffer size: $minBuffer")
            return false
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate, CHANNEL, ENCODING,
                maxOf(minBuffer * 2, rate / 5 * 2),
            )
        } catch (e: Exception) {
            Diag.log("MIC ERROR: AudioRecord creation failed: ${e.message}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Diag.log("MIC ERROR: AudioRecord not initialized, state=${record.state}")
            record.release()
            return false
        }

        recorded = 0
        stopRequested = false
        running = true
        activeRecord = record
        val startup = CountDownLatch(1)
        val started = booleanArrayOf(false)

        // Android reports when the system reroutes or silences this capture session.
        val recordingCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                logRecordingConfiguration(record, "callback")
            }
        }
        var callbackRegistered = false
        try {
            record.registerAudioRecordingCallback(context.mainExecutor, recordingCallback)
            callbackRegistered = true
            Diag.log("MIC recording callback registered")
        } catch (e: Exception) {
            Diag.log("MIC recording callback unavailable: ${e.message}")
        }

        val worker = Thread {
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord did not enter recording state")
                }
                started[0] = true
                Diag.log("MIC started: source=VOICE_RECOGNITION rate=$rate state=${record.recordingState} session=${record.audioSessionId}")
                logRecordingConfiguration(record, "started")
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)
                        if (echoCanceler != null) {
                            echoCanceler.enabled = true
                            echoCancellationEnabled = echoCanceler.enabled
                            Diag.log("MIC AEC: created=true enabled=${echoCancellationEnabled} hasControl=${echoCanceler.hasControl()}")
                        } else Diag.log("MIC AEC: create returned null")
                    } else Diag.log("MIC AEC: unavailable")
                } catch (e: Exception) {
                    Diag.log("MIC AEC: setup failed: ${e.message}")
                }
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)
                        if (noiseSuppressor != null) {
                            noiseSuppressor.enabled = true
                            Diag.log("MIC NS: created=true enabled=${noiseSuppressor.enabled} hasControl=${noiseSuppressor.hasControl()}")
                        } else Diag.log("MIC NS: create returned null")
                    } else Diag.log("MIC NS: unavailable")
                } catch (e: Exception) {
                    Diag.log("MIC NS: setup failed: ${e.message}")
                }
                startup.countDown()

                val buffer = ShortArray(rate / 10)
                var meterSamples = 0
                var meterSquares = 0.0
                var meterPeak = 0.0

                while (running) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        if (running) {
                            val reason = when (read) {
                                AudioRecord.ERROR -> "ERROR"
                                AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
                                AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
                                AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
                                else -> "UNKNOWN"
                            }
                            Diag.log("MIC READ FAILURE: code=$read reason=$reason recordingState=${record.recordingState}")
                            throw IllegalStateException("AudioRecord.read returned $read ($reason)")
                        }
                        break
                    }
                    if (read == 0) continue

                    recorded += read
                    rawCapture?.let { target ->
                        val count = minOf(read, target.size - rawCount)
                        if (count > 0) {
                            buffer.copyInto(target, rawCount, 0, count)
                            rawCount += count
                        }
                    }
                    val samples = FloatArray(read) { buffer[it] / 32768f }
                    var chunkSquares = 0.0
                    var chunkPeak = 0.0
                    for (sample in samples) {
                        val level = kotlin.math.abs(sample.toDouble())
                        if (level > chunkPeak) chunkPeak = level
                        chunkSquares += sample.toDouble() * sample
                    }
                    val chunkRms = kotlin.math.sqrt(chunkSquares / read)
                    val chunkRmsDbfs = 20.0 * kotlin.math.log10(chunkRms.coerceAtLeast(1e-7))
                    val chunkPeakDbfs = 20.0 * kotlin.math.log10(chunkPeak.coerceAtLeast(1e-7))
                    val chunkNumber = recorded / (rate / 10)
                    if (chunkNumber % 5L == 0L) {
                        Diag.log("MIC CHUNK LEVEL: n=$chunkNumber peak=%.4f (%.1f dBFS) rms=%.4f (%.1f dBFS)".format(
                            chunkPeak, chunkPeakDbfs, chunkRms, chunkRmsDbfs,
                        ))
                    }
                    for (sample in samples) {
                        val level = kotlin.math.abs(sample.toDouble())
                        if (level > meterPeak) meterPeak = level
                        meterSquares += sample.toDouble() * sample
                    }
                    meterSamples += read
                    if (meterSamples >= rate) {
                        val rms = kotlin.math.sqrt(meterSquares / meterSamples)
                        val rmsDbfs = 20.0 * kotlin.math.log10(rms.coerceAtLeast(1e-7))
                        val peakDbfs = 20.0 * kotlin.math.log10(meterPeak.coerceAtLeast(1e-7))
                        Diag.log("MIC LEVEL: peak=%.4f (%.1f dBFS) rms=%.4f (%.1f dBFS)".format(
                            meterPeak, peakDbfs, rms, rmsDbfs,
                        ))
                        meterSamples = 0
                        meterSquares = 0.0
                        meterPeak = 0.0
                    }
                    onSamples(samples)
                }
            } catch (e: Exception) {
                Diag.log("MIC ERROR: recording exception: ${e.message}")
            } finally {
                val unexpected = started[0] && !stopRequested
                running = false
                echoCancellationEnabled = false
                startup.countDown()
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                } catch (e: Exception) {
                    Diag.log("MIC stop error: ${e.message}")
                }
                try {
                    echoCanceler?.release()
                    noiseSuppressor?.release()
                    Diag.log("MIC AUDIO EFFECTS: released")
                } catch (e: Exception) {
                    Diag.log("MIC AUDIO EFFECTS: release failed: ${e.message}")
                }
                if (callbackRegistered) {
                    try {
                        record.unregisterAudioRecordingCallback(recordingCallback)
                        Diag.log("MIC recording callback unregistered")
                    } catch (e: Exception) {
                        Diag.log("MIC callback unregister error: ${e.message}")
                    }
                }
                record.release()
                if (activeRecord === record) activeRecord = null
                Diag.log("MIC released: samples=$recorded unexpected=$unexpected")
                if (unexpected) onUnexpectedStop?.invoke()
            }
        }.also {
            it.name = "PocketMicRecorder"
            it.start()
        }
        thread = worker

        val ready = try {
            startup.await(3, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!ready || !started[0]) {
            Diag.log("MIC ERROR: recording startup failed or timed out")
            stop()
            return false
        }
        return true
    }

    private fun logRecordingConfiguration(record: AudioRecord, source: String) {
        try {
            val config = record.activeRecordingConfiguration
            if (config == null) {
                Diag.log("MIC CONFIG $source: no active recording configuration")
                return
            }
            val device = config.audioDevice
            val format = config.clientFormat
            Diag.log(
                "MIC CONFIG $source: silenced=${config.isClientSilenced} " +
                    "device=${device?.productName ?: "unknown"} type=${device?.type} " +
                    "rate=${format.sampleRate} channels=${format.channelCount} encoding=${format.encoding}"
            )
        } catch (e: Exception) {
            Diag.log("MIC CONFIG $source: query failed: ${e.message}")
        }
    }

    /** Stops recording and returns how many seconds were captured. */
    fun stop(): Double {
        stopRequested = true
        running = false
        try {
            activeRecord?.let { record ->
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
        } catch (e: Exception) {
            Diag.log("MIC stop request error: ${e.message}")
        }

        val worker = thread
        if (worker != null && worker !== Thread.currentThread()) {
            try {
                worker.join()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (worker == null || !worker.isAlive) thread = null
        return recorded.toDouble() / rate
    }

    /** Returns the captured raw mono PCM16 samples after stop() has joined the worker. */
    fun takeRawPcm16(): ByteArray? {
        val samples = rawCapture ?: return null
        val count = rawCount
        if (count <= 0) return null
        val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asShortBuffer().put(samples, 0, count)
        return bytes.array()
    }

    private companion object {
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
