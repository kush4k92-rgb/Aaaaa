package com.example.core.voice

import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.voice.adapters.DeepgramLiveSttClient
import com.example.core.voice.adapters.VoiceProviderAdapterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Buffers streamed AI Brain text tokens and flushes speech-ready phrases cleanly:
 * - `append(delta)` flushes on strong sentence terminators (`.`, `?`, `!`, `।`, `\n`) while preserving decimals (`3.14`), versions (`v1.2`), and URLs (`google.com`).
 * - `appendStreaming(delta, nowMs)` & `pollTimeFlush(nowMs)` also flush the FIRST phrase within
 *   25–50 characters at a word boundary OR 300ms after the first buffered token, cutting TTS startup latency drastically.
 */
class SentenceChunker(
    private val minClauseChars: Int = 12,
    private val firstPhraseMinChars: Int = 20,
    private val firstPhraseMaxChars: Int = 40,
    private val firstFlushTimeoutMs: Long = 250L
) {
    private val buffer = StringBuilder()
    private var firstTokenAtMs: Long = 0L
    private var hasFlushedFirstChunk: Boolean = false

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        if (buffer.isEmpty()) firstTokenAtMs = 0L
        buffer.append(delta)
        val emitted = mutableListOf<String>()
        while (true) {
            val splitIdx = findSentenceSplitIndex(buffer, allowSoftClause = false)
            if (splitIdx < 0) break
            val sentence = buffer.substring(0, splitIdx + 1).trim()
            buffer.delete(0, splitIdx + 1)
            if (sentence.isNotEmpty()) {
                emitted += sentence
                hasFlushedFirstChunk = true
            }
        }
        return emitted
    }

    fun appendStreaming(delta: String, nowMs: Long = System.currentTimeMillis()): List<String> {
        if (delta.isEmpty()) return pollTimeFlush(nowMs)
        if (buffer.isEmpty()) {
            firstTokenAtMs = nowMs
        }
        buffer.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
            val splitIdx = findSentenceSplitIndex(buffer, allowSoftClause = hasFlushedFirstChunk)
            if (splitIdx >= 0) {
                val sentence = buffer.substring(0, splitIdx + 1).trim()
                buffer.delete(0, splitIdx + 1)
                if (sentence.isNotEmpty()) {
                    emitted += sentence
                    hasFlushedFirstChunk = true
                    firstTokenAtMs = if (buffer.isNotEmpty()) nowMs else 0L
                    continue
                }
            }
            if (!hasFlushedFirstChunk) {
                val earlyIdx = findEarlyFirstPhraseSplit(buffer, nowMs)
                if (earlyIdx >= 0) {
                    val phrase = buffer.substring(0, earlyIdx + 1).trim()
                    buffer.delete(0, earlyIdx + 1)
                    if (phrase.isNotEmpty()) {
                        emitted += phrase
                        hasFlushedFirstChunk = true
                        firstTokenAtMs = if (buffer.isNotEmpty()) nowMs else 0L
                        continue
                    }
                }
            }
            break
        }
        return emitted
    }

    fun pollTimeFlush(nowMs: Long = System.currentTimeMillis()): List<String> {
        if (hasFlushedFirstChunk || buffer.isEmpty() || firstTokenAtMs <= 0L) return emptyList()
        if ((nowMs - firstTokenAtMs) < firstFlushTimeoutMs) return emptyList()
        if (buffer.length < minClauseChars) return emptyList()
        val lastSpace = buffer.lastIndexOf(' ')
        val cutIdx = if (lastSpace >= minClauseChars) lastSpace else buffer.length - 1
        val phrase = buffer.substring(0, cutIdx + 1).trim()
        if (phrase.isEmpty()) return emptyList()
        buffer.delete(0, cutIdx + 1)
        hasFlushedFirstChunk = true
        firstTokenAtMs = if (buffer.isNotEmpty()) nowMs else 0L
        return listOf(phrase)
    }

    fun flush(): List<String> {
        val tail = buffer.toString().trim()
        buffer.clear()
        firstTokenAtMs = 0L
        hasFlushedFirstChunk = false
        return if (tail.isNotEmpty()) listOf(tail) else emptyList()
    }

    fun clear() {
        buffer.clear()
        firstTokenAtMs = 0L
        hasFlushedFirstChunk = false
    }

    private fun findEarlyFirstPhraseSplit(text: CharSequence, nowMs: Long): Int {
        // 1) Comma/colon/semicolon after at least 20 chars -> clean natural pause
        for (i in 0 until text.length) {
            val c = text[i]
            if ((c == ',' || c == ':' || c == ';' || c == '—') && i + 1 >= 20) {
                return i
            }
        }
        // 2) Length within [35..60] at a word boundary
        if (text.length >= firstPhraseMinChars) {
            val scanLimit = text.length.coerceAtMost(firstPhraseMaxChars)
            for (i in scanLimit - 1 downTo firstPhraseMinChars - 1) {
                if (text[i].isWhitespace()) {
                    return i
                }
            }
            if (text.length >= firstPhraseMaxChars) {
                return firstPhraseMaxChars - 1
            }
        }
        // 3) Elapsed >= 500ms since first token -> flush cleanly at word boundary
        if (firstTokenAtMs > 0L && (nowMs - firstTokenAtMs) >= firstFlushTimeoutMs && text.length >= minClauseChars) {
            for (i in text.length - 1 downTo minClauseChars - 1) {
                if (text[i].isWhitespace()) return i
            }
            if (text.length >= 24) return text.length - 1
        }
        return -1
    }

    private fun findSentenceSplitIndex(text: CharSequence, allowSoftClause: Boolean): Int {
        for (i in 0 until text.length) {
            val c = text[i]
            val isStrong = c == '.' || c == '?' || c == '!' || c == '।' || c == '\n'
            val isSoft = allowSoftClause && (c == ',' || c == ':' || c == ';') && (i + 1) >= 42
            if (!isStrong && !isSoft) continue
            if (c == '.') {
                val prevIsDigit = i > 0 && text[i - 1].isDigit()
                val nextChar = if (i + 1 < text.length) text[i + 1] else null
                if (prevIsDigit && nextChar?.isDigit() == true) continue
                if (nextChar != null && (nextChar.isLetterOrDigit() || nextChar == '/' || nextChar == '_')) continue
            }
            val candidateLen = i + 1
            if (c == '\n' || candidateLen >= minClauseChars) {
                return i
            }
        }
        return -1
    }
}

sealed interface SlotResult<out T> {
    data class Success<T>(val value: T) : SlotResult<T>
    data class Failure(val error: VoiceError) : SlotResult<Nothing>
}

data class SynthesizedAudio(
    val pcm16: ByteArray,
    val sampleRateHz: Int
)

/**
 * Pipeline 2: Low-latency Streaming STT -> Streaming AI Brain -> Incremental Streaming TTS.
 * - Keeps `AudioRecord` and Deepgram Live WebSocket continuously open across turns (zero per-turn reconnects).
 * - Preserves 350ms pre-roll PCM and uses adaptive endpointing (520ms/800ms/1600ms).
 * - Streams AI Brain tokens incrementally (`thinkingBudget = 0` on ordinary Gemini 2.5 turns).
 * - Flushes TTS at 35–60 char phrases / 500ms first-token timeout and streams audio bytes directly into `AudioTrack`.
 * - Tracks monotonic `turnGenerationId` and cancels inflight HTTP calls instantly on barge-in.
 * - ZERO automatic model switching, ZERO provider switching, ZERO key rotation.
 */
class StreamingVoicePipeline(
    private val audioEngine: AudioCapturePlaybackEngine? = null,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val latencyTracker: VoiceLatencyTracker = VoiceLatencyTracker(),
    private val onStateChanged: (VoiceSessionState) -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onStageHint: (String?) -> Unit = {},
    private val onUserTranscript: (String) -> Unit = {},
    private val onUserPartialTranscript: (String) -> Unit = {},
    private val onAssistantTranscript: (String) -> Unit = {},
    private val onError: (VoiceError) -> Unit = {},
    private val historyProvider: () -> List<Pair<String, String>> = { emptyList() },
    private val fastToolActionHandler: (suspend (NluIntent) -> String?)? = null,
    private val brainOverride: (suspend (userText: String, onToken: (String) -> Unit) -> SlotResult<String>)? = null,
    private val ttsDispatcherOverride: (suspend (sentence: String, slot: ResolvedModelSlot) -> SlotResult<SynthesizedAudio>)? = null,
    private val responseTimeLimitSecProvider: () -> Int = { 3 }
) {
    private sealed interface CapturedTurnInput {
        data class WavTurn(val wavBytes: ByteArray, val endpointDelayMs: Long, val turnId: Long) : CapturedTurnInput
        data class StreamingTextTurn(val text: String, val endpointDelayMs: Long, val turnId: Long) : CapturedTurnInput
    }

    private val active = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)
    private val sessionGenerationId = AtomicLong(0L)
    private val turnGenerationId = AtomicLong(0L)

    private var turnProcessorJob: Job? = null
    private var sttSendJob: Job? = null
    private var keepAliveJob: Job? = null
    private var slowHintJob: Job? = null
    private var ttsQueueJob: Job? = null
    private var sentenceChannel: Channel<String>? = null
    private var turnInputChannel: Channel<CapturedTurnInput>? = null
    private var sttSendChannel: Channel<ByteArray>? = null
    private var deepgramClient: DeepgramLiveSttClient? = null

    private val inflightCalls = CopyOnWriteArrayList<Call>()

    @Volatile private var latestPartialHint: String = ""
    @Volatile private var activeTurnUtteranceComplete: CompletableDeferred<String>? = null

    private var activeSttSlot: ResolvedModelSlot? = null
    private var activeBrainSlot: ResolvedModelSlot? = null
    private var activeTtsSlot: ResolvedModelSlot? = null
    @Volatile private var activeVoiceName: String = ""
    @Volatile private var activeLanguageTag: String = ""
    @Volatile private var activeSystemPrompt: String = ""
    @Volatile private var runtimeSpeedTargetSec: Int? = null

    val isActive: Boolean get() = active.get()
    internal val currentTurnGeneration: Long get() = turnGenerationId.get()

    fun applyResponseSpeedTarget(targetSec: Int) {
        val clamped = targetSec.coerceIn(1, 15)
        runtimeSpeedTargetSec = clamped
        vad.applyResponseSpeedTarget(clamped)
    }

    private fun effectiveSpeedTargetSec(): Int =
        (runtimeSpeedTargetSec ?: responseTimeLimitSecProvider()).coerceIn(1, 15)

    private fun clientWithSafeTimeout(userText: String = ""): OkHttpClient {
        val targetSec = effectiveSpeedTargetSec()
        val isLongStory = com.example.core.voice.adapters.isLongStoryOrDetailedQuery(userText)
        val timeoutMs = if (isLongStory) maxOf(targetSec * 1000L, 45_000L) else maxOf(targetSec, 6) * 1000L
        return httpClient.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
    }

    fun start(
        sttSlot: ResolvedModelSlot,
        brainSlot: ResolvedModelSlot,
        ttsSlot: ResolvedModelSlot,
        voiceName: String,
        languageTag: String,
        systemPrompt: String,
        scope: CoroutineScope
    ) {
        stop()
        val sttAdapter = VoiceProviderAdapterRegistry.resolve(sttSlot.provider)
        val brainAdapter = VoiceProviderAdapterRegistry.resolve(brainSlot.provider)
        val ttsAdapter = VoiceProviderAdapterRegistry.resolve(ttsSlot.provider)
        if (!VoiceProviderAdapterRegistry.isSlotSupported(sttAdapter, VoiceSlotType.STT)) {
            onError(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, sttSlot.modelId, VoiceProviderAdapterRegistry.unsupportedReason(sttAdapter, VoiceSlotType.STT)))
            return
        }
        if (!VoiceProviderAdapterRegistry.isSlotSupported(brainAdapter, VoiceSlotType.AI_BRAIN)) {
            onError(VoiceError.EndpointIncompatible(VoiceSlotType.AI_BRAIN.displayTitle, brainSlot.modelId, VoiceProviderAdapterRegistry.unsupportedReason(brainAdapter, VoiceSlotType.AI_BRAIN)))
            return
        }
        if (!VoiceProviderAdapterRegistry.isSlotSupported(ttsAdapter, VoiceSlotType.TTS)) {
            onError(VoiceError.EndpointIncompatible(VoiceSlotType.TTS.displayTitle, ttsSlot.modelId, VoiceProviderAdapterRegistry.unsupportedReason(ttsAdapter, VoiceSlotType.TTS)))
            return
        }

        val mySessionGen = sessionGenerationId.incrementAndGet()
        turnGenerationId.incrementAndGet()
        activeSttSlot = sttSlot
        activeBrainSlot = brainSlot
        activeTtsSlot = ttsSlot
        activeVoiceName = ttsSlot.voiceId.ifBlank { voiceName }
        activeLanguageTag = languageTag
        activeSystemPrompt = systemPrompt
        active.set(true)
        onStageHint(null)
        audioEngine?.requestAudioFocus()
        onStateChanged(VoiceSessionState.READY)
        startContinuousSession(scope, mySessionGen)
    }

    private fun startContinuousSession(scope: CoroutineScope, mySessionGen: Long) {
        val engine = audioEngine ?: return
        val sttSlot = activeSttSlot ?: run {
            onError(VoiceError.SlotNotConfigured(VoiceSlotType.STT.displayTitle))
            return
        }
        val brainSlot = activeBrainSlot ?: run {
            onError(VoiceError.SlotNotConfigured(VoiceSlotType.AI_BRAIN.displayTitle))
            return
        }
        val ttsSlot = activeTtsSlot ?: run {
            onError(VoiceError.SlotNotConfigured(VoiceSlotType.TTS.displayTitle))
            return
        }

        val sttAdapter = VoiceProviderAdapterRegistry.resolve(sttSlot.provider)
        val useLiveDeepgram = sttAdapter.providerKey == "deepgram" && sttAdapter.capabilities.supportsStreamingStt

        val turnQueue = Channel<CapturedTurnInput>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        turnInputChannel = turnQueue

        val sttChannel = if (useLiveDeepgram) {
            Channel<ByteArray>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        } else null
        sttSendChannel = sttChannel

        val dgClient = if (useLiveDeepgram) DeepgramLiveSttClient().also { deepgramClient = it } else null

        if (useLiveDeepgram && dgClient != null && sttChannel != null) {
            val wsUrl = sttAdapter.buildStreamingSttUrl(
                baseUrl = sttSlot.provider.baseUrl,
                modelId = sttSlot.modelId,
                sampleRateHz = 16000,
                languageTag = activeLanguageTag
            )
            if (wsUrl == null) {
                onError(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, sttSlot.modelId, "Missing streaming STT URL"))
                stop()
                return
            }

            sttSendJob = scope.launch(Dispatchers.IO) {
                val connected = dgClient.connect(
                    url = wsUrl,
                    apiKey = sttSlot.apiKey,
                    modelId = sttSlot.modelId,
                    onPartial = { partial ->
                        if (active.get() && sessionGenerationId.get() == mySessionGen) {
                            latestPartialHint = partial
                            onUserPartialTranscript(partial)
                        }
                    },
                    onFinal = { _ -> },
                    onUtteranceEnd = { full ->
                        activeTurnUtteranceComplete?.complete(full)
                    },
                    onError = { err ->
                        if (active.get() && sessionGenerationId.get() == mySessionGen) {
                            onError(err)
                        }
                    }
                )
                if (!connected) {
                    if (active.get() && sessionGenerationId.get() == mySessionGen) {
                        onError(VoiceError.NetworkDisconnected("Could not open Deepgram live STT stream.", "STT Stream", sttSlot.modelId))
                        stop()
                    }
                    return@launch
                }

                for (pcm in sttChannel) {
                    if (!active.get() || sessionGenerationId.get() != mySessionGen) break
                    if (!dgClient.isConnected) {
                        dgClient.connect(
                            url = wsUrl,
                            apiKey = sttSlot.apiKey,
                            modelId = sttSlot.modelId,
                            onPartial = { partial ->
                                latestPartialHint = partial
                                onUserPartialTranscript(partial)
                            },
                            onFinal = { _ -> },
                            onUtteranceEnd = { full -> activeTurnUtteranceComplete?.complete(full) },
                            onError = { err -> if (active.get() && sessionGenerationId.get() == mySessionGen) onError(err) }
                        )
                    }
                    if (pcm.isNotEmpty()) {
                        dgClient.sendPcm16(pcm, pcm.size)
                    }
                }
            }

            keepAliveJob = scope.launch(Dispatchers.IO) {
                while (active.get() && sessionGenerationId.get() == mySessionGen) {
                    delay(8_000L)
                    if (active.get() && dgClient.isConnected && !vad.isSpeechActive) {
                        dgClient.sendKeepAlive()
                    }
                }
            }
        }

        // Single continuous AudioRecord capture across ALL turns (0ms inter-turn restart overhead!)
        val pcmBuffer = ByteArrayOutputStream()
        var capturingSpeech = false
        vad.reset()

        val micErr = engine.startCapture(
            scope = scope,
            sampleRateHz = 16000,
            resetMute = true,
            onCaptureError = { err ->
                if (active.get() && sessionGenerationId.get() == mySessionGen) {
                    onError(err)
                }
            }
        ) { chunk, length, rms ->
            if (!active.get() || sessionGenerationId.get() != mySessionGen) return@startCapture
            onAudioLevel(rms)
            if (chunk.isEmpty() || length <= 0) return@startCapture

            if (!vad.isSpeechActive && !isSpeaking.get()) {
                vad.pushPreRollFrame(chunk, length)
            }

            val signals = vad.processFrame(
                rmsLevel = rms,
                nowMs = System.currentTimeMillis(),
                isAssistantSpeaking = isSpeaking.get(),
                partialTranscriptHint = latestPartialHint
            )

            if (VadSignal.BargeInDetected in signals) {
                cancelActiveTurn()
                capturingSpeech = true
                pcmBuffer.reset()
                dgClient?.resetTurn()
                latestPartialHint = ""
                val preRoll = vad.drainPreRoll()
                if (preRoll.isNotEmpty()) {
                    if (useLiveDeepgram) sttChannel?.trySend(preRoll)
                    else pcmBuffer.write(preRoll)
                }
            }

            if (VadSignal.SpeechStart in signals && !capturingSpeech) {
                capturingSpeech = true
                pcmBuffer.reset()
                dgClient?.resetTurn()
                latestPartialHint = ""
                val preRoll = vad.drainPreRoll()
                if (preRoll.isNotEmpty()) {
                    if (useLiveDeepgram) sttChannel?.trySend(preRoll)
                    else pcmBuffer.write(preRoll)
                }
            }

            if (capturingSpeech) {
                val frame = if (length == chunk.size) chunk else chunk.copyOf(length)
                if (useLiveDeepgram) {
                    sttChannel?.trySend(frame)
                } else {
                    if (pcmBuffer.size() + length <= MAX_TURN_PCM_BYTES) {
                        pcmBuffer.write(frame)
                    } else {
                        capturingSpeech = false
                        val wav = wrapPcm16AsWav(pcmBuffer.toByteArray(), 16000, 1)
                        pcmBuffer.reset()
                        val turnId = latencyTracker.startTurn(
                            pipelineMode = VoicePipelineMode.STREAMING_STT_BRAIN_TTS.name,
                            providerLabel = brainSlot.provider.vendor,
                            modelId = brainSlot.modelId,
                            speechEndDetectionMs = vad.lastCommitSilenceMs
                        )
                        turnQueue.trySend(CapturedTurnInput.WavTurn(wav, vad.lastCommitSilenceMs, turnId))
                    }
                }
            }

            if (VadSignal.SpeechEnd in signals) {
                capturingSpeech = false
                if (useLiveDeepgram && dgClient != null) {
                    val turnId = latencyTracker.startTurn(
                        pipelineMode = VoicePipelineMode.STREAMING_STT_BRAIN_TTS.name,
                        providerLabel = brainSlot.provider.vendor,
                        modelId = brainSlot.modelId,
                        speechEndDetectionMs = vad.lastCommitSilenceMs
                    )
                    val waitDeferred = CompletableDeferred<String>()
                    activeTurnUtteranceComplete = waitDeferred
                    dgClient.finalizeStream()
                    scope.launch(Dispatchers.IO) {
                        val settled = withTimeoutOrNull(750L) { waitDeferred.await() }
                        activeTurnUtteranceComplete = null
                        val finalText = settled?.ifBlank { null }
                            ?: dgClient.aggregator.drainUtterance()
                        latestPartialHint = ""
                        if (finalText.isNotBlank() && active.get() && sessionGenerationId.get() == mySessionGen) {
                            latencyTracker.markSttFinal(turnId)
                            turnQueue.trySend(CapturedTurnInput.StreamingTextTurn(finalText, vad.lastCommitSilenceMs, turnId))
                        }
                    }
                } else {
                    val rawPcm = pcmBuffer.toByteArray()
                    pcmBuffer.reset()
                    if (rawPcm.size > 3200) {
                        val wav = wrapPcm16AsWav(rawPcm, 16000, 1)
                        val turnId = latencyTracker.startTurn(
                            pipelineMode = VoicePipelineMode.STREAMING_STT_BRAIN_TTS.name,
                            providerLabel = brainSlot.provider.vendor,
                            modelId = brainSlot.modelId,
                            speechEndDetectionMs = vad.lastCommitSilenceMs
                        )
                        turnQueue.trySend(CapturedTurnInput.WavTurn(wav, vad.lastCommitSilenceMs, turnId))
                    }
                }
            }
        }

        if (micErr != null) {
            onError(micErr)
            stop()
            return
        }

        onStateChanged(VoiceSessionState.LISTENING)

        turnProcessorJob = scope.launch(Dispatchers.IO) {
            for (input in turnQueue) {
                if (!active.get() || sessionGenerationId.get() != mySessionGen) break
                val thisTurnGen = turnGenerationId.incrementAndGet()

                val userText: String = when (input) {
                    is CapturedTurnInput.StreamingTextTurn -> input.text.trim()
                    is CapturedTurnInput.WavTurn -> {
                        onStateChanged(VoiceSessionState.TRANSCRIBING)
                        scheduleSlowStageHint(scope, mySessionGen, thisTurnGen, "${sttAdapter.displayName} (STT)")
                        val sttRes = transcribeWavWithSlot(sttSlot, input.wavBytes, activeLanguageTag)
                        slowHintJob?.cancel()
                        onStageHint(null)
                        if (!active.get() || sessionGenerationId.get() != mySessionGen || turnGenerationId.get() != thisTurnGen) {
                            continue
                        }
                        when (sttRes) {
                            is SlotResult.Failure -> {
                                onError(sttRes.error)
                                stop()
                                return@launch
                            }
                            is SlotResult.Success -> {
                                latencyTracker.markSttFinal(input.turnId)
                                sttRes.value.trim()
                            }
                        }
                    }
                }

                if (userText.isEmpty() || !active.get() || turnGenerationId.get() != thisTurnGen) {
                    if (active.get()) onStateChanged(VoiceSessionState.LISTENING)
                    continue
                }

                val activeTurnId = when (input) {
                    is CapturedTurnInput.WavTurn -> input.turnId
                    is CapturedTurnInput.StreamingTextTurn -> input.turnId
                }

                onUserPartialTranscript("")
                onUserTranscript(userText)

                // Fast voice tool bypass: execute instant device/app intents + <1.5s short confirmation
                val parsedIntent = MultilingualNlu.parse(userText)
                val quickToolReply = if (fastToolActionHandler != null && isImmediateVoiceTool(parsedIntent)) {
                    onStateChanged(VoiceSessionState.THINKING)
                    fastToolActionHandler.invoke(parsedIntent)
                } else null

                val turnErr = if (!quickToolReply.isNullOrBlank()) {
                    latencyTracker.markAiFirstToken(activeTurnId)
                    synthesizeAndPlaySinglePhrase(ttsSlot, quickToolReply, activeVoiceName, scope, activeTurnId, mySessionGen, thisTurnGen)
                } else {
                    onStateChanged(VoiceSessionState.THINKING)
                    runStreamingTurn(
                        userText = userText,
                        brainSlot = brainSlot,
                        ttsSlot = ttsSlot,
                        voiceName = activeVoiceName,
                        systemPrompt = activeSystemPrompt,
                        scope = scope,
                        latencyTurnId = activeTurnId,
                        expectedSessionGen = mySessionGen,
                        expectedTurnGen = thisTurnGen
                    )
                }

                if (turnErr != null && active.get() && turnGenerationId.get() == thisTurnGen) {
                    onError(turnErr)
                    stop()
                    return@launch
                }
                if (active.get() && turnGenerationId.get() == thisTurnGen) {
                    // Guard Turn 2: wait briefly for final PCM drain if still playing, then always return to LISTENING
                    val waitStart = System.currentTimeMillis()
                    while (active.get() &&
                        sessionGenerationId.get() == mySessionGen &&
                        turnGenerationId.get() == thisTurnGen &&
                        audioEngine.playing &&
                        (System.currentTimeMillis() - waitStart) < 4_000L
                    ) {
                        delay(30L)
                    }
                    isSpeaking.set(false)
                    onStateChanged(VoiceSessionState.LISTENING)
                }
            }
        }
    }

    private fun isImmediateVoiceTool(intent: NluIntent): Boolean = when (intent) {
        is NluIntent.OpenApp,
        is NluIntent.AppAutomation,
        is NluIntent.ToggleTorch,
        is NluIntent.AdjustVolume,
        is NluIntent.SetVolumePercent,
        is NluIntent.MediaControl,
        is NluIntent.GlobalNav,
        is NluIntent.InAppSearch,
        is NluIntent.InAppOpenSection,
        is NluIntent.InAppSelectItem,
        is NluIntent.OpenSystemSetting,
        is NluIntent.CreateTask,
        is NluIntent.CallContact,
        is NluIntent.WebSearch,
        is NluIntent.Interrupt -> true
        else -> false
    }

    private suspend fun synthesizeAndPlaySinglePhrase(
        ttsSlot: ResolvedModelSlot,
        replyText: String,
        voiceName: String,
        scope: CoroutineScope,
        latencyTurnId: Long,
        expectedSessionGen: Long,
        expectedTurnGen: Long
    ): VoiceError? {
        onAssistantTranscript(replyText)
        val err = streamSingleSentenceTts(
            ttsSlot = ttsSlot,
            sentence = replyText,
            voiceName = ttsSlot.voiceId.ifBlank { voiceName },
            scope = scope,
            latencyTurnId = latencyTurnId,
            onBecameIdle = {
                if (active.get() && sessionGenerationId.get() == expectedSessionGen &&
                    turnGenerationId.get() == expectedTurnGen && isSpeaking.getAndSet(false)
                ) {
                    onStateChanged(VoiceSessionState.LISTENING)
                }
            }
        )
        return err
    }

    private fun scheduleSlowStageHint(
        scope: CoroutineScope,
        expectedSessionGen: Long,
        expectedTurnGen: Long,
        @Suppress("UNUSED_PARAMETER") stageLabel: String
    ) {
        slowHintJob?.cancel()
        val hintDelayMs = effectiveSpeedTargetSec() * 1000L
        slowHintJob = scope.launch(Dispatchers.IO) {
            delay(hintDelayMs)
            if (active.get() && sessionGenerationId.get() == expectedSessionGen && turnGenerationId.get() == expectedTurnGen) {
                onStageHint("Generating...")
            }
        }
    }

    /**
     * Runs AI Brain SSE streaming -> phrase + 500ms chunking -> ordered incremental TTS playback.
     * Directly callable from unit tests without Android audio hardware.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal suspend fun runStreamingTurn(
        userText: String,
        brainSlot: ResolvedModelSlot,
        ttsSlot: ResolvedModelSlot,
        voiceName: String,
        systemPrompt: String,
        scope: CoroutineScope,
        latencyTurnId: Long = 0L,
        expectedSessionGen: Long = sessionGenerationId.get(),
        expectedTurnGen: Long = turnGenerationId.get(),
        onSentenceDispatched: ((String) -> Unit)? = null
    ): VoiceError? {
        val chunker = createSentenceChunkerForTarget(effectiveSpeedTargetSec())
        val queue = Channel<String>(Channel.UNLIMITED)
        sentenceChannel = queue
        var fatalError: VoiceError? = null
        val fullAssistant = StringBuilder()
        val effectiveVoice = ttsSlot.voiceId.ifBlank { voiceName }
        val brainAdapter = VoiceProviderAdapterRegistry.resolve(brainSlot.provider)

        var firstTokenRecorded = false
        var timeFlushTickerJob: Job? = null

        val ttsConsumer = scope.launch(Dispatchers.IO) {
            for (sentence in queue) {
                currentCoroutineContext().ensureActive()
                if (expectedSessionGen != sessionGenerationId.get() || expectedTurnGen != turnGenerationId.get()) {
                    break
                }
                onSentenceDispatched?.invoke(sentence)

                if (ttsDispatcherOverride != null) {
                    when (val synth = ttsDispatcherOverride.invoke(sentence, ttsSlot)) {
                        is SlotResult.Failure -> {
                            fatalError = synth.error
                            queue.close()
                            break
                        }
                        is SlotResult.Success -> {
                            if (latencyTurnId > 0L) latencyTracker.markTtsFirstAudioByte(latencyTurnId)
                            if (!isSpeaking.getAndSet(true)) {
                                onStateChanged(VoiceSessionState.SPEAKING)
                            }
                            if (audioEngine != null) {
                                audioEngine.enqueuePlayback(
                                    pcm16 = synth.value.pcm16,
                                    sampleRateHz = synth.value.sampleRateHz,
                                    scope = scope,
                                    onFirstAudible = {
                                        if (latencyTurnId > 0L) latencyTracker.markFirstAudibleFrame(latencyTurnId)
                                    }
                                ) { playing ->
                                    if (!playing && queue.isEmpty && isSpeaking.getAndSet(false)) {
                                        if (active.get() && expectedTurnGen == turnGenerationId.get()) {
                                            onStateChanged(VoiceSessionState.LISTENING)
                                        }
                                    }
                                }
                            } else if (latencyTurnId > 0L) {
                                latencyTracker.markFirstAudibleFrame(latencyTurnId)
                            }
                        }
                    }
                } else {
                    val ttsErr = streamSingleSentenceTts(
                        ttsSlot = ttsSlot,
                        sentence = sentence,
                        voiceName = effectiveVoice,
                        scope = scope,
                        latencyTurnId = latencyTurnId,
                        onBecameIdle = {
                            if (queue.isEmpty && isSpeaking.getAndSet(false)) {
                                if (active.get() && expectedTurnGen == turnGenerationId.get()) {
                                    onStateChanged(VoiceSessionState.LISTENING)
                                }
                            }
                        }
                    )
                    if (ttsErr != null) {
                        fatalError = ttsErr
                        queue.close()
                        break
                    }
                }
            }
        }
        ttsQueueJob = ttsConsumer

        try {
            if (latencyTurnId > 0L) {
                scheduleSlowStageHint(scope, expectedSessionGen, expectedTurnGen, "${brainAdapter.displayName} (AI Brain)")
            }

            // 500ms first-phrase timeout flush ticker so slow mid-sentence generation never stalls TTS startup
            timeFlushTickerJob = scope.launch(Dispatchers.IO) {
                while (true) {
                    delay(120L)
                    if (expectedSessionGen != sessionGenerationId.get() || expectedTurnGen != turnGenerationId.get()) break
                    val flushed = synchronized(chunker) { chunker.pollTimeFlush(System.currentTimeMillis()) }
                    if (flushed.isNotEmpty()) {
                        flushed.forEach { queue.trySend(it) }
                        break
                    }
                }
            }

            val brainResult = if (brainOverride != null) {
                brainOverride.invoke(userText) { token ->
                    if (!firstTokenRecorded) {
                        firstTokenRecorded = true
                        slowHintJob?.cancel()
                        onStageHint(null)
                        if (latencyTurnId > 0L) latencyTracker.markAiFirstToken(latencyTurnId)
                    }
                    fullAssistant.append(token)
                    synchronized(chunker) {
                        chunker.appendStreaming(token, System.currentTimeMillis())
                    }.forEach { phrase -> queue.trySend(phrase) }
                }
            } else {
                streamAiBrainWithSlot(
                    slot = brainSlot,
                    userText = userText,
                    systemPrompt = systemPrompt,
                    history = historyProvider(),
                    onToken = { token ->
                        if (!firstTokenRecorded) {
                            firstTokenRecorded = true
                            slowHintJob?.cancel()
                            onStageHint(null)
                            if (latencyTurnId > 0L) latencyTracker.markAiFirstToken(latencyTurnId)
                        }
                        fullAssistant.append(token)
                        synchronized(chunker) {
                            chunker.appendStreaming(token, System.currentTimeMillis())
                        }.forEach { phrase -> queue.trySend(phrase) }
                    }
                )
            }

            timeFlushTickerJob.cancel()
            slowHintJob?.cancel()
            onStageHint(null)

            when (brainResult) {
                is SlotResult.Failure -> {
                    queue.close()
                    ttsConsumer.cancel()
                    return brainResult.error
                }
                is SlotResult.Success -> {
                    synchronized(chunker) { chunker.flush() }.forEach { sentence ->
                        queue.trySend(sentence)
                    }
                    queue.close()
                    ttsConsumer.join()
                    val finalText = fullAssistant.toString().trim()
                    if (finalText.isNotEmpty()) {
                        onAssistantTranscript(finalText)
                    }
                    return fatalError
                }
            }
        } catch (ce: CancellationException) {
            timeFlushTickerJob?.cancel()
            slowHintJob?.cancel()
            queue.close()
            ttsConsumer.cancel()
            throw ce
        }
    }

    /**
     * Streams TTS audio incrementally via `body.byteStream()` for streaming-capable providers
     * (OpenAI PCM, ElevenLabs `/stream`, Deepgram `/speak`), falling back cleanly to JSON decode
     * for non-streaming batch TTS (e.g., Gemini REST base64 TTS).
     */
    internal suspend fun streamSingleSentenceTts(
        ttsSlot: ResolvedModelSlot,
        sentence: String,
        voiceName: String,
        scope: CoroutineScope,
        latencyTurnId: Long,
        onBecameIdle: () -> Unit
    ): VoiceError? = withContext(Dispatchers.IO) {
        val adapter = VoiceProviderAdapterRegistry.resolve(ttsSlot.provider)
        val effectiveVoice = ttsSlot.voiceId.ifBlank { voiceName }
        val reqRes = adapter.buildTtsRequest(
            baseUrl = ttsSlot.provider.baseUrl,
            modelId = ttsSlot.modelId,
            apiKey = ttsSlot.apiKey,
            text = sentence,
            voiceId = effectiveVoice
        )
        val req = when (reqRes) {
            is SlotResult.Failure -> return@withContext reqRes.error
            is SlotResult.Success -> reqRes.value
        }

        val call = clientWithSafeTimeout(sentence).newCall(req)
        inflightCalls.add(call)
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) {
                    val errBody = r.body?.string().orEmpty()
                    return@withContext VoiceErrorParser.fromHttp(
                        code = r.code,
                        rawBody = errBody,
                        providerLabel = adapter.displayName,
                        slotType = VoiceSlotType.TTS,
                        modelId = ttsSlot.modelId,
                        retryAfterHeader = r.header("Retry-After")
                    )
                }

                val body = r.body ?: return@withContext VoiceError.ProtocolError(
                    0, "Empty TTS response", VoiceSlotType.TTS.displayTitle, ttsSlot.modelId
                )
                val ct = r.header("Content-Type").orEmpty()

                if (adapter.capabilities.supportsIncrementalTtsStream && !ct.contains("json", ignoreCase = true) && !ct.contains("html", ignoreCase = true)) {
                    val stream = body.byteStream()
                    val readBuf = ByteArray(4800) // ~100ms @ 24kHz PCM16 mono
                    var carryByte: Byte? = null
                    var checkedHeader = false
                    var streamRate = adapter.capabilities.ttsSampleRateHz
                    var emittedAny = false

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = stream.read(readBuf)
                        if (n <= 0) break

                        var slice = readBuf.copyOf(n)
                        if (!checkedHeader) {
                            val headerText = slice.copyOf(minOf(slice.size, 200)).toString(Charsets.UTF_8).trim()
                            if (headerText.startsWith("{") && headerText.contains("\"error\"", true)) {
                                val parsedErr = VoiceErrorParser.fromHttp(500, headerText, adapter.displayName, VoiceSlotType.TTS, ttsSlot.modelId)
                                return@withContext parsedErr
                            }
                            if (headerText.startsWith("<html", true) || headerText.startsWith("<!doctype", true)) {
                                return@withContext VoiceError.ProtocolError(200, "Unexpected HTML portal response from TTS endpoint", VoiceSlotType.TTS.displayTitle, ttsSlot.modelId)
                            }
                            checkedHeader = true
                            val (stripped, detectedRate) = AudioCapturePlaybackEngine.normalizeAudioChunk(slice, streamRate)
                            slice = stripped
                            streamRate = detectedRate
                        }
                        if (carryByte != null) {
                            val merged = ByteArray(slice.size + 1)
                            merged[0] = carryByte
                            System.arraycopy(slice, 0, merged, 1, slice.size)
                            carryByte = null
                            slice = merged
                        }
                        if (slice.size % 2 != 0) {
                            carryByte = slice[slice.lastIndex]
                            slice = slice.copyOf(slice.size - 1)
                        }
                        if (slice.isEmpty()) continue

                        if (!emittedAny) {
                            emittedAny = true
                            if (latencyTurnId > 0L) latencyTracker.markTtsFirstAudioByte(latencyTurnId)
                            if (!isSpeaking.getAndSet(true)) {
                                onStateChanged(VoiceSessionState.SPEAKING)
                            }
                        }
                        audioEngine?.enqueuePlayback(
                            pcm16 = slice,
                            sampleRateHz = streamRate,
                            scope = scope,
                            onFirstAudible = {
                                if (latencyTurnId > 0L) latencyTracker.markFirstAudibleFrame(latencyTurnId)
                            }
                        ) { playing ->
                            if (!playing) onBecameIdle()
                        }
                    }

                    if (!emittedAny) {
                        return@withContext VoiceError.ProtocolError(
                            0, "${adapter.displayName} returned empty TTS stream", VoiceSlotType.TTS.displayTitle, ttsSlot.modelId
                        )
                    }
                    null
                } else {
                    val bytes = body.bytes()
                    when (val parsed = adapter.parseTtsResponse(bytes, ct, ttsSlot.modelId)) {
                        is SlotResult.Failure -> parsed.error
                        is SlotResult.Success -> {
                            if (latencyTurnId > 0L) latencyTracker.markTtsFirstAudioByte(latencyTurnId)
                            if (!isSpeaking.getAndSet(true)) {
                                onStateChanged(VoiceSessionState.SPEAKING)
                            }
                            audioEngine?.enqueuePlayback(
                                pcm16 = parsed.value.pcm16,
                                sampleRateHz = parsed.value.sampleRateHz,
                                scope = scope,
                                onFirstAudible = {
                                    if (latencyTurnId > 0L) latencyTracker.markFirstAudibleFrame(latencyTurnId)
                                }
                            ) { playing ->
                                if (!playing) onBecameIdle()
                            }
                            null
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.TTS.displayTitle, ttsSlot.modelId)
        } finally {
            inflightCalls.remove(call)
        }
    }

    fun cancelActiveTurn() {
        turnGenerationId.incrementAndGet()
        slowHintJob?.cancel()
        slowHintJob = null
        onStageHint(null)
        inflightCalls.forEach { runCatching { it.cancel() } }
        inflightCalls.clear()
        sentenceChannel?.close()
        sentenceChannel = null
        ttsQueueJob?.cancel()
        ttsQueueJob = null
        audioEngine?.flushPlayback()
        if (isSpeaking.getAndSet(false) && active.get()) {
            onStateChanged(VoiceSessionState.LISTENING)
        }
    }

    fun setMuted(muted: Boolean) {
        audioEngine?.setMuted(muted)
    }

    fun stop() {
        sessionGenerationId.incrementAndGet()
        turnGenerationId.incrementAndGet()
        active.set(false)
        cancelActiveTurn()
        keepAliveJob?.cancel()
        keepAliveJob = null
        sttSendChannel?.close()
        sttSendChannel = null
        sttSendJob?.cancel()
        sttSendJob = null
        turnInputChannel?.close()
        turnInputChannel = null
        turnProcessorJob?.cancel()
        turnProcessorJob = null
        deepgramClient?.disconnect()
        deepgramClient = null
        activeTurnUtteranceComplete = null
        latestPartialHint = ""
        audioEngine?.stopCapture()
        audioEngine?.releasePlayback()
        audioEngine?.abandonAudioFocus()
        onAudioLevel(0f)
        onUserPartialTranscript("")
    }

    // ---- Stage Helpers Routed Strictly Through Provider Adapters ----

    suspend fun transcribeFileWithSlot(
        slot: ResolvedModelSlot,
        audioFile: File,
        languageTag: String = ""
    ): SlotResult<String> {
        val bytes = runCatching { audioFile.readBytes() }.getOrElse {
            return SlotResult.Failure(VoiceError.AudioHardwareFailure("Could not read recorded audio file.", "STT"))
        }
        return transcribeWavWithSlot(slot, bytes, languageTag)
    }

    suspend fun transcribeWavWithSlot(
        slot: ResolvedModelSlot,
        wavBytes: ByteArray,
        languageTag: String = ""
    ): SlotResult<String> = withContext(Dispatchers.IO) {
        if (wavBytes.size < 44) {
            return@withContext SlotResult.Failure(
                VoiceError.AudioHardwareFailure("Audio recording is too short or empty.", VoiceSlotType.STT.displayTitle)
            )
        }
        if (wavBytes.size > MAX_STT_UPLOAD_BYTES) {
            return@withContext SlotResult.Failure(
                VoiceError.EndpointIncompatible(
                    slotName = VoiceSlotType.STT.displayTitle,
                    modelId = slot.modelId,
                    detail = "Audio upload exceeds 25 MB limit (HTTP 413). Keep voice clip shorter."
                )
            )
        }
        val adapter = VoiceProviderAdapterRegistry.resolve(slot.provider)
        val reqRes = adapter.buildBatchSttRequest(
            baseUrl = slot.provider.baseUrl,
            modelId = slot.modelId,
            apiKey = slot.apiKey,
            wavBytes = wavBytes,
            languageTag = languageTag
        )
        val req = when (reqRes) {
            is SlotResult.Failure -> return@withContext reqRes
            is SlotResult.Success -> reqRes.value
        }

        val call = clientWithSafeTimeout().newCall(req)
        inflightCalls.add(call)
        try {
            call.execute().use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext SlotResult.Failure(
                        VoiceErrorParser.fromHttp(
                            code = r.code,
                            rawBody = raw,
                            providerLabel = adapter.displayName,
                            slotType = VoiceSlotType.STT,
                            modelId = slot.modelId,
                            retryAfterHeader = r.header("Retry-After")
                        )
                    )
                }
                if (raw.trimStart().startsWith("<html", true) || raw.trimStart().startsWith("<!doctype", true)) {
                    return@withContext SlotResult.Failure(
                        VoiceError.ProtocolError(200, "Unexpected HTML response from STT endpoint", VoiceSlotType.STT.displayTitle, slot.modelId)
                    )
                }
                adapter.parseBatchSttResponse(raw, slot.modelId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.STT.displayTitle, slot.modelId))
        } finally {
            inflightCalls.remove(call)
        }
    }

    suspend fun streamAiBrainWithSlot(
        slot: ResolvedModelSlot,
        userText: String,
        systemPrompt: String,
        history: List<Pair<String, String>> = emptyList(),
        onToken: (String) -> Unit
    ): SlotResult<String> = withContext(Dispatchers.IO) {
        val adapter = VoiceProviderAdapterRegistry.resolve(slot.provider)
        val targetSec = effectiveSpeedTargetSec()
        val isLongStory = com.example.core.voice.adapters.isLongStoryOrDetailedQuery(userText)
        val effectivePrompt = if (!isLongStory && targetSec <= 5) {
            val budgetWords = if (targetSec <= 2) 15 else 30
            "$systemPrompt\n[Speed target ${targetSec}s: Reply naturally in <= $budgetWords words unless asked for details.]"
        } else {
            systemPrompt
        }
        val reqRes = adapter.buildChatStreamRequest(
            baseUrl = slot.provider.baseUrl,
            modelId = slot.modelId,
            apiKey = slot.apiKey,
            systemPrompt = effectivePrompt,
            userText = userText,
            history = history,
            maxTokens = if (!isLongStory && targetSec <= 2) 256 else 2048,
            preferLowLatency = true
        )
        val req = when (reqRes) {
            is SlotResult.Failure -> return@withContext reqRes
            is SlotResult.Success -> reqRes.value
        }

        val call = clientWithSafeTimeout(userText).newCall(req)
        inflightCalls.add(call)
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) {
                    val errBody = r.body?.string().orEmpty()
                    return@withContext SlotResult.Failure(
                        VoiceErrorParser.fromHttp(
                            code = r.code,
                            rawBody = errBody,
                            providerLabel = adapter.displayName,
                            slotType = VoiceSlotType.AI_BRAIN,
                            modelId = slot.modelId,
                            retryAfterHeader = r.header("Retry-After")
                        )
                    )
                }
                val bodyStream = r.body?.byteStream()
                    ?: return@withContext SlotResult.Failure(
                        VoiceError.ProtocolError(0, "Empty AI Brain stream", VoiceSlotType.AI_BRAIN.displayTitle, slot.modelId)
                    )
                val full = StringBuilder()
                var embeddedError: VoiceError? = null
                BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.startsWith("<html", true) || trimmed.startsWith("<!doctype", true)) {
                            embeddedError = VoiceError.ProtocolError(200, "Unexpected HTML portal page from AI Brain", VoiceSlotType.AI_BRAIN.displayTitle, slot.modelId)
                            break
                        }
                        if (!trimmed.startsWith("data:")) {
                            if (trimmed.startsWith("{") && trimmed.contains("\"error\"", true)) {
                                embeddedError = VoiceErrorParser.fromHttp(500, trimmed, adapter.displayName, VoiceSlotType.AI_BRAIN, slot.modelId)
                                break
                            }
                            continue
                        }
                        val data = trimmed.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        if (data.startsWith("{") && data.contains("\"error\"", true)) {
                            embeddedError = VoiceErrorParser.fromHttp(500, data, adapter.displayName, VoiceSlotType.AI_BRAIN, slot.modelId)
                            break
                        }
                        val delta = adapter.extractStreamDelta(data)
                        if (delta.isNotEmpty()) {
                            full.append(delta)
                            onToken(delta)
                        }
                    }
                }
                if (embeddedError != null && full.isEmpty()) {
                    return@withContext SlotResult.Failure(embeddedError!!)
                }
                val finalOut = full.toString().trim()
                if (finalOut.isEmpty()) {
                    return@withContext SlotResult.Failure(
                        VoiceError.ProtocolError(200, "AI Brain returned an empty response stream", VoiceSlotType.AI_BRAIN.displayTitle, slot.modelId)
                    )
                }
                SlotResult.Success(finalOut)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.AI_BRAIN.displayTitle, slot.modelId))
        } finally {
            inflightCalls.remove(call)
        }
    }

    suspend fun synthesizeSpeechWithSlot(
        slot: ResolvedModelSlot,
        text: String,
        voiceName: String
    ): SlotResult<SynthesizedAudio> = withContext(Dispatchers.IO) {
        val adapter = VoiceProviderAdapterRegistry.resolve(slot.provider)
        val effectiveVoice = slot.voiceId.ifBlank { voiceName }
        val reqRes = adapter.buildTtsRequest(
            baseUrl = slot.provider.baseUrl,
            modelId = slot.modelId,
            apiKey = slot.apiKey,
            text = text,
            voiceId = effectiveVoice
        )
        val req = when (reqRes) {
            is SlotResult.Failure -> return@withContext reqRes
            is SlotResult.Success -> reqRes.value
        }

        val call = clientWithSafeTimeout(text).newCall(req)
        inflightCalls.add(call)
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) {
                    val errBody = r.body?.string().orEmpty()
                    return@withContext SlotResult.Failure(
                        VoiceErrorParser.fromHttp(
                            code = r.code,
                            rawBody = errBody,
                            providerLabel = adapter.displayName,
                            slotType = VoiceSlotType.TTS,
                            modelId = slot.modelId,
                            retryAfterHeader = r.header("Retry-After")
                        )
                    )
                }
                val bytes = r.body?.bytes() ?: ByteArray(0)
                val contentType = r.header("Content-Type").orEmpty()
                adapter.parseTtsResponse(bytes, contentType, slot.modelId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.TTS.displayTitle, slot.modelId))
        } finally {
            inflightCalls.remove(call)
        }
    }

    companion object {
        const val MAX_TURN_PCM_BYTES = 30 * 16000 * 2 // 30 seconds @ 16kHz mono PCM16
        const val MAX_STT_UPLOAD_BYTES = 24 * 1024 * 1024 // <25 MB safe ceiling for Whisper/STT uploads

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

        fun wrapPcm16AsWav(pcm: ByteArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
            val byteRate = sampleRate * channels * 2
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + pcm.size)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((channels * 2).toShort())
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcm.size)
            }.array()
            return header + pcm
        }
        internal fun createSentenceChunkerForTarget(targetSec: Int): SentenceChunker {
            return if (targetSec.coerceIn(1, 15) <= 3) {
                SentenceChunker(
                    minClauseChars = 12,
                    firstPhraseMinChars = 20,
                    firstPhraseMaxChars = 40,
                    firstFlushTimeoutMs = 250L
                )
            } else {
                SentenceChunker(
                    minClauseChars = 12,
                    firstPhraseMinChars = 25,
                    firstPhraseMaxChars = 40,
                    firstFlushTimeoutMs = 300L
                )
            }
        }
    }
}
