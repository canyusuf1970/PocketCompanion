package io.github.solvai.pocketcompanion

interface SpeechVoice {
    fun synthesize(text: String): ByteArray?

    /**
     * Emits PCM as the TTS engine generates it. Returns the number of 16 kHz
     * avatar samples produced. Implementations without streaming support fall
     * back to one complete PCM buffer.
     */
    fun synthesizeStreaming(text: String, onPcmChunk: (ByteArray) -> Unit): Int? {
        val pcm = synthesize(text) ?: return null
        onPcmChunk(pcm)
        return pcm.size / 2
    }

    fun release()

    companion object {
        const val AVATAR_RATE = 16000
    }
}
