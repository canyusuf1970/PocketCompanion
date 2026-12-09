package io.github.solvai.pocketcompanion

interface SpeechVoice {
    fun synthesize(text: String): ByteArray?
    fun release()

    companion object {
        const val AVATAR_RATE = 16000
    }
}
