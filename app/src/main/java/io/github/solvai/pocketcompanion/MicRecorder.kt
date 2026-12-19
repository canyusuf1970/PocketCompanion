package io.github.solvai.pocketcompanion

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Records mono speech while the talk button is held and hands it on in 100 ms pieces, as floats. */
class MicRecorder(
    private val rate: Int,
    private val onSamples: (FloatArray) -> Unit,
    private val captureRawAudio: Boolean = false
) {
    private val rawCapture = if (captureRawAudio) ShortArray(rate * 8) else null
    private var rawCount = 0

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
        rawCount = 0
        stopRequested = false
        Diag.log("MIC START REQUEST: rate=$rate rawCapture=${rawCapture != null} minBuffer=$minBuffer")
        running = true
        activeRecord = record
        val startup = CountDownLatch(1)
        val started = booleanArrayOf(false)

        val worker = Thread {
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord did not enter recording state")
                }
                started[0] = true
                Diag.log("MIC STARTED: source=VOICE_RECOGNITION rate=$rate state=${record.recordingState} rawCapture=${rawCapture != null}")
                startup.countDown()

                val buffer = ShortArray(rate / 10)
                var meterSamples = 0
                var meterSquares = 0.0
                var meterPeak = 0.0
                var lastHeartbeatSamples = 0L

                while (running) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        if (running) throw IllegalStateException("AudioRecord.read returned $read")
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
                    for (sample in samples) {
                        val level = kotlin.math.abs(sample.toDouble())
                        if (level > meterPeak) meterPeak = level
                        meterSquares += sample.toDouble() * sample
                    }
                    meterSamples += read
                    if (recorded - lastHeartbeatSamples >= rate) {
                        lastHeartbeatSamples = recorded
                        Diag.log("MIC READ HEARTBEAT: samples=$recorded seconds=" + (recorded.toDouble() / rate) + " rawSamples=$rawCount running=$running")
                    }
                    if (meterSamples >= rate) {
                        val rms = kotlin.math.sqrt(meterSquares / meterSamples)
                        Diag.log("MIC LEVEL: peak=%.4f rms=%.4f".format(meterPeak, rms))
                        meterSamples = 0
                        meterSquares = 0.0
                        meterPeak = 0.0
                    }
                    onSamples(samples)
                }
            } catch (e: Exception) {
                Diag.log("MIC READ/THREAD ERROR: ${e.stackTraceToString()}")
            } finally {
                val unexpected = started[0] && !stopRequested
                Diag.log("MIC THREAD EXIT: samples=$recorded seconds=" + (recorded.toDouble() / rate) + " stopRequested=$stopRequested unexpected=$unexpected rawSamples=$rawCount")
                running = false
                startup.countDown()
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                } catch (e: Exception) {
                    Diag.log("MIC stop error: ${e.message}")
                }
                record.release()
                if (activeRecord === record) activeRecord = null
                Diag.log("MIC RELEASED: samples=$recorded seconds=" + (recorded.toDouble() / rate) + " unexpected=$unexpected")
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

    /** Stops recording and returns how many seconds were captured. */
    fun stop(): Double {
        val caller = Thread.currentThread().stackTrace.take(9).joinToString(" <- ") { it.className.substringAfterLast(".") + "." + it.methodName + ":" + it.lineNumber }
        Diag.log("MIC STOP REQUEST: samples=$recorded seconds=" + (recorded.toDouble() / rate) + " running=$running stopRequested=$stopRequested threadAlive=${thread?.isAlive} recordState=${activeRecord?.recordingState} caller=$caller")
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
        Diag.log("MIC STOP COMPLETE: samples=$recorded seconds=" + (recorded.toDouble() / rate) + " rawSamples=$rawCount threadAlive=${worker?.isAlive}")
        return recorded.toDouble() / rate
    }

    /** Returns the captured raw mono PCM16 samples after stop() has joined the worker. */
    fun takeRawPcm16(): ByteArray? {
        val samples = rawCapture ?: return null
        val count = rawCount
        Diag.log("MIC RAW TAKE: samples=$count bytes=${count * 2} recorded=$recorded")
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
