package io.github.solvai.pocketcompanion

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** Records mono speech while the talk button is held and hands it on in 100 ms pieces, as floats. */
class MicRecorder(private val rate: Int, private val onSamples: (FloatArray) -> Unit) {

    @Volatile
    private var running = false
    private var thread: Thread? = null
    @Volatile
    private var recorded = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        val minBuffer = AudioRecord.getMinBufferSize(rate, CHANNEL, ENCODING)
        if (minBuffer <= 0) {
            Diag.log("MIC ERROR: invalid minimum buffer size: $minBuffer")
            return
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate, CHANNEL, ENCODING,
                maxOf(minBuffer * 2, rate / 5 * 2),
            )
        } catch (e: Exception) {
            Diag.log("MIC ERROR: AudioRecord creation failed: ${e.message}")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Diag.log("MIC ERROR: AudioRecord not initialized, state=${record.state}")
            record.release()
            return
        }

        recorded = 0
        running = true
        thread = Thread {
            try {
                record.startRecording()
                Diag.log("MIC started: source=VOICE_RECOGNITION rate=$rate state=${record.recordingState}")
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Diag.log("MIC ERROR: recording did not start")
                    return@Thread
                }

                val buffer = ShortArray(rate / 10)
                var meterSamples = 0
                var meterSquares = 0.0
                var meterPeak = 0.0

                while (running) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        Diag.log("MIC ERROR: AudioRecord.read returned $read")
                        break
                    }
                    if (read == 0) continue

                    recorded += read
                    val samples = FloatArray(read) { buffer[it] / 32768f }
                    for (sample in samples) {
                        val level = kotlin.math.abs(sample.toDouble())
                        if (level > meterPeak) meterPeak = level
                        meterSquares += sample.toDouble() * sample
                    }
                    meterSamples += read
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
                Diag.log("MIC ERROR: recording exception: ${e.message}")
            } finally {
                running = false
                try {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                } catch (e: Exception) {
                    Diag.log("MIC stop error: ${e.message}")
                }
                record.release()
                Diag.log("MIC released: samples=$recorded")
            }
        }.also { it.start() }
    }

    /** Stops recording and returns how many seconds were captured. */
    fun stop(): Double {
        running = false
        thread?.join()
        thread = null
        return recorded.toDouble() / rate
    }

    private companion object {
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
