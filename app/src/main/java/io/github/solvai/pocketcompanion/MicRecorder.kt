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
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, rate, CHANNEL, ENCODING, minBuffer * 2)
        recorded = 0
        running = true
        thread = Thread {
            val buffer = ShortArray(rate / 10)
            var meterSamples = 0
            var meterSquares = 0.0
            var meterPeak = 0.0
            record.startRecording()
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) continue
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
            record.stop()
            record.release()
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
