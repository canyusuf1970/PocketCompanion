package io.github.solvai.pocketcompanion

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineLMConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import kotlin.math.ceil

/**
 * Isolated SEDA final-model WAV diagnostic.
 * Uses final encoder/decoder/joiner, root tokens and RNNLM.
 * This is not the complete official accurate mode because Kotlin's
 * OnlineLMConfig in the bundled Sherpa version has no LODR option.
 */
internal object FinalWavDiagnostic {
    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    private const val FINAL_CHUNK_SECONDS = 5.12

    fun recognize(root: File, samples: FloatArray, threads: Int): String {
        require(samples.isNotEmpty()) { "WAV ses verisi boş." }

        val encoder = File(root, "final/encoder.int8.onnx")
        val decoder = File(root, "final/decoder.onnx")
        val joiner = File(root, "final/joiner.int8.onnx")
        val tokens = File(root, "tokens.txt")
        val lm = File(root, "lm/rnnlm.int8.onnx")

        listOf(encoder, decoder, joiner, tokens, lm).forEach {
            require(it.isFile && it.length() > 0L) { "Model dosyası bulunamadı: ${it.path}" }
        }

        val recognizer = OnlineRecognizer(
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = FEATURE_DIM
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoder.path,
                        decoder = decoder.path,
                        joiner = joiner.path
                    ),
                    tokens = tokens.path,
                    numThreads = threads,
                    modelType = "zipformer2"
                ),
                lmConfig = OnlineLMConfig(
                    model = lm.path,
                    scale = 0.6f
                ),
                decodingMethod = "modified_beam_search",
                maxActivePaths = 8,
                enableEndpoint = false
            )
        )

        var stream: OnlineStream? = null
        try {
            val current = recognizer.createStream()
            stream = current

            fun decodeReady() {
                while (recognizer.isReady(current)) {
                    recognizer.decode(current)
                }
            }

            // Feed the same recorded waveform in 100 ms blocks.
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(offset + 1600, samples.size)
                current.acceptWaveform(samples.copyOfRange(offset, end), SAMPLE_RATE)
                decodeReady()
                offset = end
            }

            // SEDA final pass padding: align to its 5.12 s chunk schedule.
            val seconds = samples.size.toDouble() / SAMPLE_RATE
            val endChunks = ceil((seconds + 0.5) / FINAL_CHUNK_SECONDS)
            val paddingSeconds = endChunks * FINAL_CHUNK_SECONDS - seconds + 0.5
            var remaining = (paddingSeconds * SAMPLE_RATE).toInt().coerceAtLeast(0)

            while (remaining > 0) {
                val count = minOf(remaining, 1600)
                current.acceptWaveform(FloatArray(count), SAMPLE_RATE)
                decodeReady()
                remaining -= count
            }

            current.inputFinished()
            decodeReady()

            return recognizer.getResult(current).text.trim()
        } finally {
            stream?.release()
            recognizer.release()
        }
    }
}
