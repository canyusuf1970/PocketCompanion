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
        var stream: OnlineStream? = null
        try {
            stream = recognizer.createStream()
            stream.acceptWaveform(
                FloatArray((StreamingAsr.SAMPLE_RATE * 0.5f).toInt()),
                StreamingAsr.SAMPLE_RATE,
            )
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(offset + StreamingAsr.SAMPLE_RATE / 10, samples.size)
                stream.acceptWaveform(samples.copyOfRange(offset, end), StreamingAsr.SAMPLE_RATE)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                offset = end
            }
            stream.acceptWaveform(
                FloatArray((StreamingAsr.SAMPLE_RATE * 1.5f).toInt()),
                StreamingAsr.SAMPLE_RATE,
            )
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            stream.inputFinished()
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            stream?.release()
            recognizer.release()
        }
    }
}
