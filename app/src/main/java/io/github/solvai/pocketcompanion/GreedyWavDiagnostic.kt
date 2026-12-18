package io.github.solvai.pocketcompanion

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Controlled WAV diagnostics using the same SEDA acoustic model:
 * greedy without LM, and beam search without LM.
 */
object GreedyWavDiagnostic {
    fun recognize(dir: File, samples: FloatArray, threads: Int): String =
        run(dir, samples, threads, "greedy_search")

    fun recognizeBeamNoLm(dir: File, samples: FloatArray, threads: Int): String =
        run(dir, samples, threads, "modified_beam_search")

    private fun run(
        dir: File,
        samples: FloatArray,
        threads: Int,
        decodingMethod: String,
    ): String {
        require(samples.isNotEmpty()) { "Ses örneği boş." }
        val tag = if (decodingMethod == "greedy_search") "GREEDY" else "BEAM"
        val startedAt = System.nanoTime()
        fun mark(message: String) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000
            Diag.log("WAV $tag DIAG +${elapsed}ms: $message")
        }

        mark("recognizer create begin")
        val recognizer = OnlineRecognizer(
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = StreamingAsr.SAMPLE_RATE,
                    featureDim = 80,
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, StreamingAsr.ENCODER).path,
                        decoder = File(dir, StreamingAsr.DECODER).path,
                        joiner = File(dir, StreamingAsr.JOINER).path,
                    ),
                    tokens = File(dir, StreamingAsr.TOKENS).path,
                    numThreads = threads,
                    modelType = "zipformer2",
                ),
                decodingMethod = decodingMethod,
                maxActivePaths = 4,
                enableEndpoint = false,
            ),
        )
        mark("recognizer create done")
        var stream: OnlineStream? = null
        try {
            mark("stream create begin")
            stream = recognizer.createStream()
            mark("stream create done")
            stream.acceptWaveform(
                FloatArray((StreamingAsr.SAMPLE_RATE * 0.5f).toInt()),
                StreamingAsr.SAMPLE_RATE,
            )
            var offset = 0
            var chunks = 0
            while (offset < samples.size) {
                val end = minOf(offset + StreamingAsr.SAMPLE_RATE / 10, samples.size)
                stream.acceptWaveform(samples.copyOfRange(offset, end), StreamingAsr.SAMPLE_RATE)
                while (recognizer.isReady(stream)) {
                    mark("decode begin phase=audio chunk=$chunks")
                    recognizer.decode(stream)
                    mark("decode done phase=audio chunk=$chunks")
                }
                offset = end
                chunks++
            }
            mark("audio feed done chunks=$chunks")
            stream.acceptWaveform(
                FloatArray((StreamingAsr.SAMPLE_RATE * 1.5f).toInt()),
                StreamingAsr.SAMPLE_RATE,
            )
            while (recognizer.isReady(stream)) {
                mark("decode begin phase=tail")
                recognizer.decode(stream)
                mark("decode done phase=tail")
            }
            mark("tail decode done; inputFinished begin")
            stream.inputFinished()
            while (recognizer.isReady(stream)) {
                mark("decode begin phase=final")
                recognizer.decode(stream)
                mark("decode done phase=final")
            }
            val result = recognizer.getResult(stream).text.trim()
            mark("result ready chars=${result.length}")
            return result
        } finally {
            mark("release begin")
            stream?.release()
            recognizer.release()
            mark("release done")
        }
    }
}
