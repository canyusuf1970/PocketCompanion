package io.github.solvai.pocketcompanion

import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SupertonicVoice(dir: File, threads: Int = 4) : SpeechVoice {
    @Volatile var speakerId: Int = 0
    private val tts = OfflineTts(
        config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    File(dir, "duration_predictor.int8.onnx").path,
                    File(dir, "text_encoder.int8.onnx").path,
                    File(dir, "vector_estimator.int8.onnx").path,
                    File(dir, "vocoder.int8.onnx").path,
                    File(dir, "tts.json").path,
                    File(dir, "unicode_indexer.bin").path,
                    File(dir, "voice.bin").path
                ),
                numThreads = threads,
                provider = "cpu"
            )
        )
    )

    override fun release() = tts.release()

    override fun synthesize(text: String): ByteArray? {
        if (text.isBlank()) return null

        val config = GenerationConfig().apply {
            sid = speakerId.coerceIn(0, 9)
            numSteps = 6
            speed = 1.0f
            extra = mapOf("lang" to "tr")
        }

        val audio = tts.generateWithConfig(text, config)
        if (audio.samples.isEmpty()) return null

        val pcm = ShortArray(audio.samples.size) { i ->
            (audio.samples[i] * 32767f).toInt()
                .coerceIn(-32768, 32767).toShort()
        }

        val resampled = Resampler(audio.sampleRate, AVATAR_RATE).process(pcm)
        val out = ByteBuffer.allocate(resampled.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.asShortBuffer().put(resampled)
        return out.array()
    }

    override fun synthesizeStreaming(text: String, onPcmChunk: (ByteArray) -> Unit): Int? {
        if (text.isBlank()) return null

        val config = GenerationConfig().apply {
            sid = speakerId.coerceIn(0, 9)
            numSteps = 6
            speed = 1.0f
            extra = mapOf("lang" to "tr")
        }

        // Sherpa calls this callback repeatedly while the vocoder is generating,
        // so the avatar can begin playing before the complete sentence exists.
        val resampler = Resampler(tts.sampleRate(), AVATAR_RATE)
        var streamedSamples = 0
        val audio = tts.generateWithConfigAndCallback(text, config) { samples ->
            val pcm = ShortArray(samples.size) { i ->
                (samples[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
            val converted = resampler.process(pcm)
            if (converted.isNotEmpty()) {
                val bytes = ByteBuffer.allocate(converted.size * 2)
                    .order(ByteOrder.LITTLE_ENDIAN)
                bytes.asShortBuffer().put(converted)
                val chunk = bytes.array()
                streamedSamples += converted.size
                onPcmChunk(chunk)
            }
            1
        }

        if (audio.samples.isEmpty() || streamedSamples == 0) return null
        return streamedSamples
    }

    companion object {
        const val AVATAR_RATE = 16_000
        const val MODEL_NAME = "supertonic-3-tts-int8"

        val FILES = listOf(
            "duration_predictor.int8.onnx",
            "text_encoder.int8.onnx",
            "vector_estimator.int8.onnx",
            "vocoder.int8.onnx",
            "tts.json",
            "unicode_indexer.bin",
            "voice.bin"
        )
    }
}
