package io.github.solvai.pocketcompanion

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Streams generated PCM into the avatar. Duix accepts incremental PCM while its audio
 * and lip-sync queues are being filled.
 */
class SpeechQueue(
    private val player: LipSyncPlayer,
    private val onDrained: () -> Unit,
    /** Receives each sentence's subtitles just before its audio goes to the avatar. */
    private val onSentence: (List<SubtitleChunk>) -> Unit,
) {

    private class Sentence(val text: String, val generation: Int) {
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val sentences = LinkedBlockingQueue<Sentence>()
    private val splitter = SentenceSplitter()
    private val held = ArrayList<String>()
    private var quickStartPending = true
    private val idleLock = Object()
    private val voiceReady = CountDownLatch(1)
    private val active = AtomicInteger(0)

    @Volatile private var voice: SpeechVoice? = null
    @Volatile private var generation = 0
    @Volatile private var running = true
    private var speaking = false
    private var speakingSentence: Sentence? = null
    private var speakingUntil = 0L

    private val worker = Thread { speakLoop() }.apply {
        name = "yi-yao-speech"
        start()
    }

    /** True when nothing is queued, being synthesized or being played. */
    val isIdle: Boolean get() = active.get() == 0

    fun attachVoice(speechVoice: SpeechVoice) {
        voice = speechVoice
        voiceReady.countDown()
    }

    fun startResponse() {
        splitter.flush()
        held.clear()
        quickStartPending = true
    }

    fun addText(delta: String) {
        val complete = splitter.add(delta, splitOpeningClause = quickStartPending)
        if (complete.isEmpty()) return

        val ready = if (splitter.splitEarlyClause) {
            quickStartPending = false
            complete
        } else if (quickStartPending) {
            quickStartPending = false
            SentenceSplitter.quickStart(complete)
        } else {
            complete
        }
        ready.forEach(::enqueue)
    }

    fun finishResponse() {
        val last = splitter.flush() ?: return
        val ready = if (quickStartPending) {
            quickStartPending = false
            SentenceSplitter.quickStart(listOf(last))
        } else {
            listOf(last)
        }
        ready.forEach(::enqueue)
    }

    /** Speaks one line outside of a reply, such as a voice sample. */
    fun speakNow(text: String) {
        enqueue(text)
    }

    /** Called when the avatar has finished playing the current sentence. */
    fun onPlayEnded() {
        val finished = synchronized(idleLock) {
            val current = if (speaking) speakingSentence else null
            speaking = false
            speakingSentence = null
            idleLock.notifyAll()
            current
        }
        finished?.let(::finishOne)
    }

    /** Stops speaking now and forgets everything that was queued. */
    fun interrupt() {
        generation++
        sentences.clear()
        splitter.flush()
        held.clear()
        active.set(0)
        player.interrupt()
        synchronized(idleLock) {
            speaking = false
            speakingSentence = null
            idleLock.notifyAll()
        }
    }

    fun shutdown() {
        running = false
        interrupt()
        worker.interrupt()
        if (Thread.currentThread() != worker) {
            try {
                worker.join()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun enqueue(text: String) {
        active.incrementAndGet()
        sentences.put(Sentence(text, generation))
    }

    private fun finishOne(sentence: Sentence) {
        if (!sentence.completed.compareAndSet(false, true) || sentence.generation != generation) return
        while (true) {
            val count = active.get()
            if (count <= 0) return
            if (active.compareAndSet(count, count - 1)) {
                if (count == 1 && sentence.generation == generation) onDrained()
                return
            }
        }
    }

    private fun speakLoop() {
        try {
            voiceReady.await()
            while (running) {
                val sentence = sentences.take()
                if (sentence.generation != generation) continue
                var playerOpened = false
                try {
                    // Keep the worker alive if one sentence fails during synthesis or playback.
                    val avatarBusy = synchronized(idleLock) { speaking }
                    val deferredPcm = if (avatarBusy) ByteArrayOutputStream() else null
                    val completePcm = ByteArrayOutputStream()
                    val startedAt = System.currentTimeMillis()
                    if (!avatarBusy) {
                        player.begin()
                        playerOpened = true
                    }

                    val outputSamples = voice?.synthesizeStreaming(sentence.text) { chunk ->
                        completePcm.write(chunk)
                        if (deferredPcm != null) deferredPcm.write(chunk) else player.feed(chunk)
                    }
                    if (sentence.generation != generation) continue
                    if (outputSamples == null || outputSamples <= 0 || completePcm.size() == 0) {
                        if (playerOpened) {
                            player.end()
                            playerOpened = false
                        }
                        finishOne(sentence)
                        continue
                    }

                    val pcm = completePcm.toByteArray()
                    val seconds = outputSamples / SpeechVoice.AVATAR_RATE.toDouble()
                    val tookMs = System.currentTimeMillis() - startedAt
                    Diag.log("tts-stream: ${sentence.text.length} chars, %.2f s audio in $tookMs ms, RTF %.2f".format(seconds, tookMs / 1000.0 / seconds))

                    if (avatarBusy) {
                        awaitAvatarIdle(sentence.generation)
                        if (sentence.generation != generation) continue
                        player.begin()
                        playerOpened = true
                        player.feed(deferredPcm!!.toByteArray())
                    }

                    synchronized(idleLock) {
                        speakingSentence = sentence
                        speaking = true
                        speakingUntil = System.currentTimeMillis() + (seconds * 1000).toLong() + PLAY_END_GRACE_MS
                    }
                    playerOpened = false // completion now belongs to the avatar callback
                    val samples = ShortArray(pcm.size / 2)
                    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    val words = SubtitleTiming.estimateWords(sentence.text, samples, SpeechVoice.AVATAR_RATE)
                    onSentence(SubtitleTiming.buildChunks(words, 0.0, sentence.text, seconds))

                    Diag.speechStarted()
                    DemoAudio.sentenceQueued(pcm)
                    player.end()
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    Diag.log("TTS SENTENCE FAILURE: ${e.javaClass.simpleName}: ${e.message}\\n${e.stackTraceToString().take(3000)}")
                    val ownedPlayback = synchronized(idleLock) {
                        if (speakingSentence === sentence) {
                            speaking = false
                            speakingSentence = null
                            idleLock.notifyAll()
                            true
                        } else false
                    }
                    if (ownedPlayback) runCatching { player.interrupt() }
                    else if (playerOpened) runCatching { player.end() }
                    finishOne(sentence)
                }
            }
        } catch (e: InterruptedException) {
            // Shutting down.
        }
    }

    private fun awaitAvatarIdle(sentenceGeneration: Int) {
        var timedOut: Sentence? = null
        synchronized(idleLock) {
            while (speaking && sentenceGeneration == generation) {
                val remaining = speakingUntil - System.currentTimeMillis()
                if (remaining <= 0) {
                    Diag.log("no play-end callback from the avatar, continuing")
                    timedOut = speakingSentence
                    speaking = false
                    speakingSentence = null
                    break
                }
                idleLock.wait(remaining)
            }
        }
        timedOut?.let(::finishOne)
    }

    private companion object {
        const val PLAY_END_GRACE_MS = 4_000L
    }
}
