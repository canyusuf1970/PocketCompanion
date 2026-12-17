package io.github.solvai.pocketcompanion

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synthesizes sentences sequentially while the avatar plays the previous sentence.
 * Only one worker accesses the OfflineTts instance.
 */
class SpeechQueue(
    private val player: LipSyncPlayer,
    private val onDrained: () -> Unit,
    private val onSentence: (List<SubtitleChunk>) -> Unit,
) {
    private class Sentence(val text: String, val generation: Int)
    private class ReadySentence(
        val text: String,
        val generation: Int,
        val pcm: ByteArray
    )

    private val sentences = LinkedBlockingQueue<Sentence>()
    private val ready = LinkedBlockingQueue<ReadySentence>(1)
    private val splitter = SentenceSplitter()
    private var quickStartPending = true
    private val idleLock = Object()
    private val voiceReady = CountDownLatch(1)
    private val active = AtomicInteger(0)

    @Volatile private var voice: SpeechVoice? = null
    @Volatile private var generation = 0
    @Volatile private var running = true

    private var speaking = false
    private var speakingGeneration = -1
    private var speakingUntil = 0L
    private var awaitingOldEnd = false
    private var oldEndUntil = 0L

    private val synthesisWorker = Thread { synthesisLoop() }.apply {
        name = "yi-yao-tts"
        start()
    }

    private val playbackWorker = Thread { playbackLoop() }.apply {
        name = "yi-yao-playback"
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
        quickStartPending = true
    }

    fun addText(delta: String) {
        val complete = splitter.add(delta)
        if (complete.isEmpty()) return

        val readySentences = if (quickStartPending) {
            quickStartPending = false
            SentenceSplitter.quickStart(complete)
        } else {
            complete
        }
        readySentences.forEach(::enqueue)
    }

    fun finishResponse() {
        val last = splitter.flush() ?: return
        val readySentences = if (quickStartPending) {
            quickStartPending = false
            SentenceSplitter.quickStart(listOf(last))
        } else {
            listOf(last)
        }
        readySentences.forEach(::enqueue)
    }

    /** Speaks one line outside of a reply, such as a voice sample. */
    fun speakNow(text: String) {
        enqueue(text)
    }

    /**
     * Duix does not provide a sentence ID in its playback callback.
     * After an interruption, briefly quarantine the old callback before
     * allowing a new sentence to start.
     */
    fun onPlayEnded() {
        val completedGeneration = synchronized(idleLock) {
            if (awaitingOldEnd) {
                awaitingOldEnd = false
                idleLock.notifyAll()
                null
            } else if (speaking) {
                speaking = false
                val completed = speakingGeneration
                speakingGeneration = -1
                idleLock.notifyAll()
                completed
            } else {
                null
            }
        }

        if (completedGeneration != null) finishOne(completedGeneration)
    }

    /** Stops speaking now and forgets everything queued for the old response. */
    fun interrupt() {
        synchronized(idleLock) {
            generation++
            if (speaking) {
                awaitingOldEnd = true
                oldEndUntil = System.currentTimeMillis() + INTERRUPT_CALLBACK_GUARD_MS
            }
            speaking = false
            speakingGeneration = -1
            active.set(0)
            idleLock.notifyAll()
        }

        sentences.clear()
        ready.clear()
        splitter.flush()
        quickStartPending = true
        player.interrupt()
    }

    fun shutdown() {
        running = false
        interrupt()
        synthesisWorker.interrupt()
        playbackWorker.interrupt()

        try {
            if (Thread.currentThread() != synthesisWorker) synthesisWorker.join()
            if (Thread.currentThread() != playbackWorker) playbackWorker.join()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun enqueue(text: String) {
        if (text.isBlank() || !running) return

        synchronized(idleLock) {
            val currentGeneration = generation
            active.incrementAndGet()
            sentences.offer(Sentence(text, currentGeneration))
        }
    }

    private fun finishOne(sentenceGeneration: Int) {
        val drained = synchronized(idleLock) {
            if (sentenceGeneration != generation) return

            val remaining = active.decrementAndGet()
            if (remaining < 0) {
                active.set(0)
                Diag.log("speech queue: active counter underflow prevented")
                false
            } else {
                remaining == 0
            }
        }

        if (drained) onDrained()
    }

    /** The only worker allowed to call voice.synthesize(). */
    private fun synthesisLoop() {
        try {
            voiceReady.await()

            while (running) {
                val sentence = sentences.take()
                if (sentence.generation != generation) continue

                val startedAt = System.currentTimeMillis()
                val pcm = try {
                    voice?.synthesize(sentence.text)
                } catch (e: Exception) {
                    Diag.log("TTS sentence error: ${e.message}")
                    finishOne(sentence.generation)
                    continue
                }

                if (sentence.generation != generation) continue

                if (pcm == null) {
                    finishOne(sentence.generation)
                    continue
                }

                val seconds = pcm.size / 2.0 / SpeechVoice.AVATAR_RATE
                val tookMs = System.currentTimeMillis() - startedAt
                Diag.log(
                    "tts: ${sentence.text.length} chars, %.2f s audio in %d ms, RTF %.2f".format(
                        seconds,
                        tookMs,
                        tookMs / 1000.0 / seconds
                    )
                )

                ready.put(ReadySentence(sentence.text, sentence.generation, pcm))
            }
        } catch (_: InterruptedException) {
            // Worker is shutting down.
        } catch (e: Exception) {
            Diag.log("TTS worker error: ${e.message}")
        }
    }

    /** Plays prepared audio in order while the synthesis worker prepares the next sentence. */
    private fun playbackLoop() {
        try {
            while (running) {
                val item = ready.take()
                if (item.generation != generation) continue

                awaitAvatarIdle(item.generation)
                if (item.generation != generation) continue

                val pcm = item.pcm
                val seconds = pcm.size / 2.0 / SpeechVoice.AVATAR_RATE

                try {
                    val samples = ShortArray(pcm.size / 2)
                    ByteBuffer.wrap(pcm)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .get(samples)

                    val words = SubtitleTiming.estimateWords(
                        item.text,
                        samples,
                        SpeechVoice.AVATAR_RATE
                    )
                    onSentence(
                        SubtitleTiming.buildChunks(words, 0.0, item.text, seconds)
                    )

                    val shouldPlay = synchronized(idleLock) {
                        if (item.generation != generation) {
                            false
                        } else {
                            speaking = true
                            speakingGeneration = item.generation
                            speakingUntil = System.currentTimeMillis() +
                                (seconds * 1000).toLong() + PLAY_END_GRACE_MS

                            Diag.speechStarted()
                            DemoAudio.sentenceQueued(pcm)
                            player.begin()
                            player.feed(pcm)
                            player.end()
                            true
                        }
                    }
                    if (!shouldPlay) continue
                } catch (e: Exception) {
                    Diag.log("speech playback error: ${e.message}")
                    try {
                        player.interrupt()
                    } catch (_: Exception) {
                    }
                    val failed = synchronized(idleLock) {
                        if (generation == item.generation) {
                            if (speakingGeneration == item.generation) {
                                speaking = false
                                speakingGeneration = -1
                            }
                            idleLock.notifyAll()
                            true
                        } else {
                            false
                        }
                    }
                    if (failed) finishOne(item.generation)
                }
            }
        } catch (_: InterruptedException) {
            // Worker is shutting down.
        } catch (e: Exception) {
            Diag.log("playback worker error: ${e.message}")
        }
    }

    private fun awaitAvatarIdle(sentenceGeneration: Int) {
        var timedOutGeneration: Int? = null

        synchronized(idleLock) {
            while (
                running &&
                sentenceGeneration == generation &&
                (speaking || awaitingOldEnd)
            ) {
                val deadline = if (speaking) speakingUntil else oldEndUntil
                val remaining = deadline - System.currentTimeMillis()

                if (remaining <= 0) {
                    if (speaking) {
                        Diag.log("no play-end callback from avatar, continuing")
                        timedOutGeneration = speakingGeneration
                        speaking = false
                        speakingGeneration = -1
                        // Briefly guard against a late callback from the timed-out audio.
                        awaitingOldEnd = true
                        oldEndUntil = System.currentTimeMillis() + LATE_CALLBACK_GUARD_MS
                        idleLock.notifyAll()
                        idleLock.wait(LATE_CALLBACK_GUARD_MS)
                    } else {
                        awaitingOldEnd = false
                        idleLock.notifyAll()
                        break
                    }
                } else {
                    idleLock.wait(remaining)
                }
            }
        }

        timedOutGeneration?.let(::finishOne)
    }

    private companion object {
        const val PLAY_END_GRACE_MS = 4_000L
        const val INTERRUPT_CALLBACK_GUARD_MS = 1_000L
        const val LATE_CALLBACK_GUARD_MS = 750L
    }
}
