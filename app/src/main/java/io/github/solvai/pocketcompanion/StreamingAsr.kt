package io.github.solvai.pocketcompanion

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineLMConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-device Turkish streaming speech recognition (SEDA v0.2, through sherpa-onnx).
 */
class StreamingAsr(dir: File, threads: Int) {

    interface Listener {
        fun onHeardSoFar(text: String)
        fun onHeard(text: String)
    }

    private val recognizer = OnlineRecognizer(
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, ENCODER).path,
                    decoder = File(dir, DECODER).path,
                    joiner = File(dir, JOINER).path,
                ),
                tokens = File(dir, TOKENS).path,
                numThreads = threads,
                modelType = "zipformer2",
            ),
            lmConfig = OnlineLMConfig(
                model = File(dir, LM).path,
                scale = 0.6f,
            ),
            decodingMethod = "modified_beam_search",
            maxActivePaths = 4,
            // Avoid ending on short stretches of silence before the user speaks.
            // Once speech is detected, keep the shorter 1.2 s endpoint for natural turn-taking.
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 8.0f, 0.0f),
                rule2 = EndpointRule(true, 1.2f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
        ),
    )

    private class Session(
        val id: Int,
        val listener: Listener,
        val autoEndpoint: Boolean,
    ) {
        // Serializes audio enqueueing with endpoint finalization.
        val queueLock = Any()
        @Volatile var endpointRequested = false
        var lastText = ""
        var lastNonBlankText = ""
        var audioSamples = 0L
        var decodeNanos = 0L
        var processingNanos = 0L
        var queueWaitNanos = 0L
        var maxQueueWaitNanos = 0L
        @Volatile var maxQueueDepth = 0
        var processedChunks = 0
        var rejectedAfterEndpointChunks = 0
        var rejectedAfterEndpointSamples = 0L
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val pendingAudioChunks = AtomicInteger(0)
    private var stream: OnlineStream? = null
    @Volatile private var activeSession: Session? = null
    private var nextSessionId = 0

    fun start(listener: Listener, autoEndpoint: Boolean = false) {
        val state = Session(++nextSessionId, listener, autoEndpoint)
        activeSession = state

        worker.execute {
            if (activeSession !== state) return@execute

            stream?.release()
            stream = recognizer.createStream().also {
                it.acceptWaveform(
                    FloatArray((SAMPLE_RATE * LEAD_PADDING_SECONDS).toInt()),
                    SAMPLE_RATE,
                )
            }
            Diag.log("ASR session ${state.id} started: autoEndpoint=${state.autoEndpoint}")
        }
    }

    fun accept(samples: FloatArray) {
        val state = activeSession ?: return
        synchronized(state.queueLock) {
            if (activeSession !== state) return
            if (state.endpointRequested) {
                state.rejectedAfterEndpointChunks++
                state.rejectedAfterEndpointSamples += samples.size
                if (state.rejectedAfterEndpointChunks == 1 || state.rejectedAfterEndpointChunks % 10 == 0) {
                    Diag.log(
                        "ASR AUDIO REJECTED AFTER ENDPOINT session=${state.id} " +
                            "chunks=${state.rejectedAfterEndpointChunks} " +
                            "samples=${state.rejectedAfterEndpointSamples} " +
                            "duration=%.2fs".format(state.rejectedAfterEndpointSamples.toDouble() / SAMPLE_RATE),
                    )
                }
                return
            }
            val enqueuedAt = System.nanoTime()
            val depth = pendingAudioChunks.incrementAndGet()
            if (depth > state.maxQueueDepth) state.maxQueueDepth = depth

            worker.execute {
            pendingAudioChunks.decrementAndGet()
            if (activeSession !== state) return@execute
            val current = stream ?: return@execute

            val wait = System.nanoTime() - enqueuedAt
            state.queueWaitNanos += wait
            if (wait > state.maxQueueWaitNanos) state.maxQueueWaitNanos = wait

            val started = System.nanoTime()
            current.acceptWaveform(samples, SAMPLE_RATE)
            state.audioSamples += samples.size
            decodeReady(state, current)
            state.processingNanos += System.nanoTime() - started
            state.processedChunks++

            if (state.processedChunks % 20 == 0) {
                val n = state.processedChunks.toDouble()
                Diag.log(
                    "ASR QUEUE session=${state.id} chunks=${state.processedChunks} " +
                        "pending=${pendingAudioChunks.get()} maxPending=${state.maxQueueDepth} " +
                        "avgWaitMs=%.1f maxWaitMs=%.1f avgProcessMs=%.1f".format(
                            state.queueWaitNanos / n / 1e6,
                            state.maxQueueWaitNanos / 1e6,
                            state.processingNanos / n / 1e6,
                        ),
                )
            }

            val text = textOf(current)
            if (text != state.lastText) {
                Diag.log("ASR PARTIAL: $text")
                state.lastText = text
                if (text.isNotBlank()) state.lastNonBlankText = text
                if (activeSession === state) state.listener.onHeardSoFar(text)
            }

            if (state.autoEndpoint && recognizer.isEndpoint(current)) {
                // Queue finalization behind all audio chunks already accepted.
                // The lock prevents a concurrent accept() from landing after it.
                synchronized(state.queueLock) {
                    if (activeSession === state && !state.endpointRequested) {
                        Diag.log(
                            "ASR ENDPOINT DETECTED session=${state.id} " +
                                "audio=%.2fs chunks=${state.processedChunks} " +
                                "pending=${pendingAudioChunks.get()} partial='${textOf(current)}'".format(
                                    state.audioSamples.toDouble() / SAMPLE_RATE,
                                ),
                        )
                        state.endpointRequested = true
                        worker.execute {
                            if (activeSession === state) {
                                val endpointStream = stream
                                if (endpointStream != null) {
                                    finishSession(state, endpointStream, live = true)
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }

    fun finish(onFinished: (() -> Unit)? = null) {
        val state = activeSession
        if (state == null) {
            onFinished?.invoke()
            return
        }
        val requestedAt = System.nanoTime()

        worker.execute {
            if (activeSession === state) {
                val current = stream
                if (current != null) {
                    finishSession(state, current, live = false, requestedAt = requestedAt)
                }
            }
            onFinished?.invoke()
        }
    }

    private fun finishSession(
        state: Session,
        current: OnlineStream,
        live: Boolean,
        requestedAt: Long = System.nanoTime(),
    ) {
        if (activeSession !== state || stream !== current) return

        current.acceptWaveform(
            FloatArray((SAMPLE_RATE * TAIL_PADDING_SECONDS).toInt()),
            SAMPLE_RATE,
        )
        // Match SEDA: decode tail padding before inputFinished().
        decodeReady(state, current)
        current.inputFinished()
        decodeReady(state, current)

        val finalText = textOf(current)
        val savedText = state.lastNonBlankText
        // Preserve valid short utterances when the final result is blank.
        val usedFallback = finalText.isBlank() && savedText.isNotBlank()
        val text = if (finalText.isNotBlank()) finalText else savedText

        Diag.log(
            "ASR FINAL: final='$finalText', saved='$savedText', " +
                "usedFallback=$usedFallback, used='$text'",
        )

        val seconds = state.audioSamples.toDouble() / SAMPLE_RATE
        val elapsedMs = (System.nanoTime() - requestedAt) / 1_000_000

        val n = state.processedChunks.toDouble().coerceAtLeast(1.0)
        Diag.log(
            "ASR QUEUE FINAL session=${state.id} chunks=${state.processedChunks} " +
                "pending=${pendingAudioChunks.get()} maxPending=${state.maxQueueDepth} " +
                "avgWaitMs=%.1f maxWaitMs=%.1f avgProcessMs=%.1f".format(
                    state.queueWaitNanos / n / 1e6,
                    state.maxQueueWaitNanos / 1e6,
                    state.processingNanos / n / 1e6,
                ),
        )

        if (live) {
            Diag.log(
                "LIVE ASR %.1f s audio, decoding %.2f s (RTF %.2f): %s".format(
                    seconds,
                    state.decodeNanos / 1e9,
                    state.decodeNanos / 1e9 / seconds.coerceAtLeast(0.1),
                    text,
                ),
            )
        } else {
            Diag.log(
                "asr %.1f s of speech, decoding took %.2f s (RTF %.2f), final text %.0f ms after release: %s".format(
                    seconds,
                    state.decodeNanos / 1e9,
                    state.decodeNanos / 1e9 / seconds.coerceAtLeast(0.1),
                    elapsedMs.toDouble(),
                    text,
                ),
            )
        }

        current.release()
        stream = null
        if (activeSession === state) activeSession = null

        state.listener.onHeard(text)
    }

    fun cancel() {
        activeSession = null
        worker.execute {
            stream?.release()
            stream = null
        }
    }

    fun release() {
        cancel()
        worker.execute { recognizer.release() }
        worker.shutdown()
    }

    private fun decodeReady(state: Session, current: OnlineStream) {
        val startedAt = System.nanoTime()
        while (recognizer.isReady(current)) {
            recognizer.decode(current)
        }
        state.decodeNanos += System.nanoTime() - startedAt
    }

    private fun textOf(current: OnlineStream): String =
        recognizer.getResult(current).text.trim()

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val FEATURE_DIM = 80
        private const val LEAD_PADDING_SECONDS = 0.5f
        private const val TAIL_PADDING_SECONDS = 1.5f

        const val ENCODER = "encoder.int8.onnx"
        const val DECODER = "decoder.onnx"
        const val JOINER = "joiner.int8.onnx"
        const val TOKENS = "tokens.txt"
        const val LM = "lm/rnnlm.int8.onnx"
        val FILES = listOf(ENCODER, DECODER, JOINER, TOKENS, LM)

        fun tail(text: String, maxChars: Int = 90): String {
            if (text.length <= maxChars) return text
            val cut = text.length - maxChars
            val wordStart = text.indexOf(' ', cut)
                .takeIf { it in cut until text.length - 1 } ?: cut
            return "…" + text.substring(wordStart).trimStart()
        }
    }
}
