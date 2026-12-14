package io.github.solvai.pocketcompanion

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Utterance-based multilingual Whisper for push-to-talk.
 * Live mode deliberately continues to use the existing SEDA StreamingAsr.
 */
class WhisperAsr(dir: File, threads: Int) {
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(dir, ENCODER).path,
                    decoder = File(dir, DECODER).path,
                    language = "tr",
                    task = "transcribe",
                    tailPaddings = 2000,
                ),
                tokens = File(dir, TOKENS).path,
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = "whisper",
            ),
        ),
    )

    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val lock = Any()
    private val chunks = ArrayList<FloatArray>()

    fun start() {
        generation.incrementAndGet()
        synchronized(lock) {
            chunks.clear()
        }
        Diag.log("WHISPER PTT session started")
    }

    /** MicRecorder supplies fresh 100 ms float chunks at 16 kHz. */
    fun accept(samples: FloatArray) {
        synchronized(lock) {
            chunks.add(samples.copyOf())
        }
    }

    /** Decoding happens off the UI thread after recording has completely stopped. */
    fun finish(onResult: (String) -> Unit) {
        val session = generation.get()
        val audio = synchronized(lock) {
            val snapshot = chunks.toList()
            chunks.clear()
            snapshot
        }

        worker.execute {
            try {
                val sampleCount = audio.sumOf { it.size }
                if (sampleCount == 0) {
                    if (generation.get() == session) onResult("")
                    return@execute
                }

                val samples = FloatArray(sampleCount)
                var offset = 0
                audio.forEach { part ->
                    part.copyInto(samples, offset)
                    offset += part.size
                }

                val started = System.nanoTime()
                val stream: OfflineStream = recognizer.createStream()
                val text = try {
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    recognizer.decode(stream)
                    recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }

                val seconds = sampleCount.toDouble() / SAMPLE_RATE
                val elapsed = (System.nanoTime() - started) / 1e9
                Diag.log(
                    "WHISPER PTT %.2f s audio, decode %.2f s (RTF %.2f), chars=%d, text=%s".format(
                        seconds,
                        elapsed,
                        elapsed / seconds.coerceAtLeast(0.1),
                        text.length,
                        text,
                    ),
                )
                if (generation.get() == session) onResult(text)
            } catch (e: Exception) {
                Diag.log("WHISPER PTT ERROR: ${e.stackTraceToString()}")
                if (generation.get() == session) onResult("")
            }
        }
    }

    fun cancel() {
        generation.incrementAndGet()
        synchronized(lock) {
            chunks.clear()
        }
        Diag.log("WHISPER PTT session cancelled")
    }

    fun release() {
        cancel()
        worker.execute { recognizer.release() }
        worker.shutdown()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FEATURE_DIM = 80

        const val ENCODER = "small-encoder.int8.onnx"
        const val DECODER = "small-decoder.int8.onnx"
        const val TOKENS = "small-tokens.txt"
        val FILES = listOf(ENCODER, DECODER, TOKENS)
    }
}
