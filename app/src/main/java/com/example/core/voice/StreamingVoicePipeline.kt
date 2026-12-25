package com.example.core.voice

import com.example.core.voice.adapters.DeepgramLiveSttClient
import com.example.core.voice.adapters.VoiceProviderAdapterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Buffers streamed AI Brain text tokens and flushes complete clauses/sentences
 * at `.`, `?`, `!`, `।`, or `\n` so TTS can start speaking sentence 1 while
 * sentence 2 is still being generated.
 */
class SentenceChunker(
    private val minClauseChars: Int = 12
) {
    private val buffer = StringBuilder()

    fun append(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val emitted = mutableListOf<String>()
        while (true) {
            val splitIdx = findSplitIndex(buffer)
            if (splitIdx < 0) break
            val sentence = buffer.substring(0, splitIdx + 1).trim()
            buffer.delete(0, splitIdx + 1)
            if (sentence.isNotEmpty()) {
                emitted += sentence
            }
        }
        return emitted
    }

    fun flush(): List<String> {
        val tail = buffer.toString().trim()
        buffer.clear()
        return if (tail.isNotEmpty()) listOf(tail) else emptyList()
    }

    fun clear() {
        buffer.clear()
    }

    private fun findSplitIndex(text: CharSequence): Int {
        for (i in 0 until text.length) {
            val c = text[i]
            val isBoundary = c == '.' || c == '?' || c == '!' || c == '।' || c == '\n'
            if (!isBoundary) continue
            if (c == '.') {
                val prevIsDigit = i > 0 && text[i - 1].isDigit()
                val nextIsDigit = i + 1 < text.length && text[i + 1].isDigit()
                if (prevIsDigit && nextIsDigit) continue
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
 * Pipeline 2: Modular Streaming STT -> AI Brain -> Streaming TTS using dedicated
 * provider-specific adapters (`VoiceProviderAdapterRegistry`).
 * - STT uses genuine WebSocket streaming for Deepgram (live partials + finals), and honest
 *   VAD-bounded batch WAV transcription for Groq Whisper, OpenAI Whisper REST, Gemini audio,
 *   and ElevenLabs Scribe.
 * - AI Brain streams tokens over SSE from the locked `aiBrainSlot` with multi-turn context.
 * - TTS segments clauses/sentences and plays decoded audio chunks sequentially using the
 *   locked `ttsSlot` + saved `voiceId`.
 * - ZERO automatic model switching, ZERO provider switching, ZERO key rotation.
 */
class StreamingVoicePipeline(
    private val audioEngine: AudioCapturePlaybackEngine? = null,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val onStateChanged: (VoiceSessionState) -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onUserTranscript: (String) -> Unit = {},
    private val onUserPartialTranscript: (String) -> Unit = {},
    private val onAssistantTranscript: (String) -> Unit = {},
    private val onError: (VoiceError) -> Unit = {},
    private val historyProvider: () -> List<Pair<String, String>> = { emptyList() },
    private val brainOverride: (suspend (userText: String, onToken: (String) -> Unit) -> SlotResult<String>)? = null,
    private val ttsDispatcherOverride: (suspend (sentence: String, slot: ResolvedModelSlot) -> SlotResult<SynthesizedAudio>)? = null
) {
    private val active = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)

    private var turnJob: Job? = null
    private var brainJob: Job? = null
    private var ttsQueueJob: Job? = null
    private var sentenceChannel: Channel<String>? = null
    private var deepgramClient: DeepgramLiveSttClient? = null

    private var activeSttSlot: ResolvedModelSlot? = null
    private var activeBrainSlot: ResolvedModelSlot? = null
    private var activeTtsSlot: ResolvedModelSlot? = null
    private var activeVoiceName: String = ""
    private var activeLanguageTag: String = ""
    private var activeSystemPrompt: String = ""
    private var activeScope: CoroutineScope? = null

    val isActive: Boolean get() = active.get()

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

        activeSttSlot = sttSlot
        activeBrainSlot = brainSlot
        activeTtsSlot = ttsSlot
        activeVoiceName = ttsSlot.voiceId.ifBlank { voiceName }
        activeLanguageTag = languageTag
        activeSystemPrompt = systemPrompt
        activeScope = scope
        active.set(true)
        audioEngine?.requestAudioFocus()
        onStateChanged(VoiceSessionState.READY)
        startListeningLoop(scope)
    }

    private fun startListeningLoop(scope: CoroutineScope) {
        if (!active.get()) return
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

        turnJob?.cancel()
        turnJob = scope.launch(Dispatchers.IO) {
            while (active.get()) {
                onStateChanged(VoiceSessionState.LISTENING)
                val transcriptResult: SlotResult<String>? = if (useLiveDeepgram) {
                    captureViaDeepgramStreaming(engine, sttSlot, activeLanguageTag, scope)
                } else {
                    val wavBytes = captureUtteranceWav(engine, scope) ?: continue
                    if (!active.get()) break
                    onStateChanged(VoiceSessionState.TRANSCRIBING)
                    transcribeWavWithSlot(sttSlot, wavBytes, activeLanguageTag)
                }

                if (!active.get()) break
                if (transcriptResult == null) continue

                val userText = when (transcriptResult) {
                    is SlotResult.Success -> transcriptResult.value.trim()
                    is SlotResult.Failure -> {
                        onError(transcriptResult.error)
                        stop()
                        return@launch
                    }
                }
                if (userText.isEmpty()) continue
                onUserPartialTranscript("")
                onUserTranscript(userText)

                onStateChanged(VoiceSessionState.THINKING)
                val turnErr = runStreamingTurn(
                    userText = userText,
                    brainSlot = brainSlot,
                    ttsSlot = ttsSlot,
                    voiceName = activeVoiceName,
                    systemPrompt = activeSystemPrompt,
                    scope = scope
                )
                if (turnErr != null) {
                    onError(turnErr)
                    stop()
                    return@launch
                }
            }
        }
    }

    private suspend fun captureViaDeepgramStreaming(
        engine: AudioCapturePlaybackEngine,
        sttSlot: ResolvedModelSlot,
        languageTag: String,
        scope: CoroutineScope
    ): SlotResult<String>? {
        val adapter = VoiceProviderAdapterRegistry.resolve(sttSlot.provider)
        val wsUrl = adapter.buildStreamingSttUrl(
            baseUrl = sttSlot.provider.baseUrl,
            modelId = sttSlot.modelId,
            sampleRateHz = 16000,
            languageTag = languageTag
        ) ?: return null

        val done = CompletableDeferred<SlotResult<String>?>()
        val finalBuffer = StringBuilder()
        val client = DeepgramLiveSttClient()
        deepgramClient = client

        val connected = client.connect(
            url = wsUrl,
            apiKey = sttSlot.apiKey,
            modelId = sttSlot.modelId,
            onPartial = { partial ->
                onUserPartialTranscript(partial)
            },
            onFinal = { text ->
                synchronized(finalBuffer) {
                    if (finalBuffer.isNotEmpty()) finalBuffer.append(' ')
                    finalBuffer.append(text)
                }
                onUserPartialTranscript(synchronized(finalBuffer) { finalBuffer.toString() })
            },
            onError = { err ->
                if (!done.isCompleted) done.complete(SlotResult.Failure(err))
            }
        )
        if (!connected) {
            deepgramClient = null
            if (done.isCompleted) return done.await()
            return SlotResult.Failure(
                VoiceError.NetworkDisconnected("Could not open Deepgram live STT stream.", "STT Stream", sttSlot.modelId)
            )
        }

        vad.reset()
        var startedSpeech = false
        val err = engine.startCapture(
            scope = scope,
            sampleRateHz = 16000,
            resetMute = true,
            onCaptureError = { micErr ->
                if (!done.isCompleted) done.complete(SlotResult.Failure(micErr))
            }
        ) { chunk, length, rms ->
            onAudioLevel(rms)
            if (chunk.isEmpty()) return@startCapture
            val signals = vad.processFrame(rms, System.currentTimeMillis(), isSpeaking.get())
            if (VadSignal.BargeInDetected in signals) {
                cancelActiveTurn()
                startedSpeech = true
            }
            if (VadSignal.SpeechStart in signals) {
                startedSpeech = true
            }
            client.sendPcm16(chunk, length)
            if (VadSignal.SpeechEnd in signals && startedSpeech) {
                client.finalizeStream()
                val text = synchronized(finalBuffer) { finalBuffer.toString().trim() }
                if (!done.isCompleted) {
                    done.complete(if (text.isNotEmpty()) SlotResult.Success(text) else null)
                }
            }
        }
        if (err != null) {
            client.disconnect()
            deepgramClient = null
            return SlotResult.Failure(err)
        }

        return try {
            done.await()
        } finally {
            engine.stopCapture()
            client.disconnect()
            deepgramClient = null
        }
    }

    private suspend fun captureUtteranceWav(
        engine: AudioCapturePlaybackEngine,
        scope: CoroutineScope
    ): ByteArray? {
        val done = CompletableDeferred<ByteArray?>()
        val pcmStream = ByteArrayOutputStream()
        var startedSpeech = false
        vad.reset()

        val err = engine.startCapture(
            scope = scope,
            sampleRateHz = 16000,
            resetMute = true,
            onCaptureError = { micErr ->
                onError(micErr)
                done.complete(null)
            }
        ) { chunk, length, rms ->
            onAudioLevel(rms)
            if (chunk.isEmpty()) return@startCapture
            val signals = vad.processFrame(
                rmsLevel = rms,
                nowMs = System.currentTimeMillis(),
                isAssistantSpeaking = isSpeaking.get()
            )
            if (VadSignal.BargeInDetected in signals) {
                cancelActiveTurn()
                startedSpeech = true
                pcmStream.reset()
                pcmStream.write(chunk, 0, length)
                return@startCapture
            }
            if (VadSignal.SpeechStart in signals) {
                startedSpeech = true
            }
            if (startedSpeech) {
                // Hard 30s PCM16@16kHz buffer bound (~960 KB) to prevent unbounded memory growth
                if (pcmStream.size() + length <= MAX_TURN_PCM_BYTES) {
                    pcmStream.write(chunk, 0, length)
                } else {
                    val capped = pcmStream.toByteArray()
                    if (!done.isCompleted) done.complete(wrapPcm16AsWav(capped, 16000, 1))
                    return@startCapture
                }
            }
            if (VadSignal.SpeechEnd in signals) {
                val rawPcm = pcmStream.toByteArray()
                if (!done.isCompleted) {
                    if (rawPcm.size > 3200) {
                        done.complete(wrapPcm16AsWav(rawPcm, sampleRate = 16000, channels = 1))
                    } else {
                        done.complete(null)
                    }
                }
            }
        }
        if (err != null) {
            onError(err)
            return null
        }

        return try {
            done.await()
        } finally {
            engine.stopCapture()
        }
    }

    /**
     * Runs AI Brain SSE streaming -> clause/sentence chunking -> ordered FIFO TTS synthesis & playback.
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
        onSentenceDispatched: ((String) -> Unit)? = null
    ): VoiceError? {
        val chunker = SentenceChunker()
        val queue = Channel<String>(Channel.UNLIMITED)
        sentenceChannel = queue
        var fatalError: VoiceError? = null
        val fullAssistant = StringBuilder()
        val effectiveVoice = ttsSlot.voiceId.ifBlank { voiceName }

        val ttsConsumer = scope.launch(Dispatchers.IO) {
            for (sentence in queue) {
                currentCoroutineContext().ensureActive()
                onSentenceDispatched?.invoke(sentence)
                val synth = if (ttsDispatcherOverride != null) {
                    ttsDispatcherOverride.invoke(sentence, ttsSlot)
                } else {
                    synthesizeSpeechWithSlot(ttsSlot, sentence, effectiveVoice)
                }
                when (synth) {
                    is SlotResult.Failure -> {
                        fatalError = synth.error
                        queue.close()
                        break
                    }
                    is SlotResult.Success -> {
                        if (!isSpeaking.getAndSet(true)) {
                            onStateChanged(VoiceSessionState.SPEAKING)
                        }
                        audioEngine?.enqueuePlayback(
                            pcm16 = synth.value.pcm16,
                            sampleRateHz = synth.value.sampleRateHz,
                            scope = scope
                        ) { playing ->
                            if (!playing && queue.isEmpty && isSpeaking.getAndSet(false)) {
                                if (active.get()) onStateChanged(VoiceSessionState.LISTENING)
                            }
                        }
                    }
                }
            }
        }
        ttsQueueJob = ttsConsumer

        try {
            val brainResult = if (brainOverride != null) {
                brainOverride.invoke(userText) { token ->
                    fullAssistant.append(token)
                    chunker.append(token).forEach { sentence ->
                        queue.trySend(sentence)
                    }
                }
            } else {
                streamAiBrainWithSlot(
                    slot = brainSlot,
                    userText = userText,
                    systemPrompt = systemPrompt,
                    history = historyProvider(),
                    onToken = { token ->
                        fullAssistant.append(token)
                        chunker.append(token).forEach { sentence ->
                            queue.trySend(sentence)
                        }
                    }
                )
            }

            when (brainResult) {
                is SlotResult.Failure -> {
                    queue.close()
                    ttsConsumer.cancel()
                    return brainResult.error
                }
                is SlotResult.Success -> {
                    chunker.flush().forEach { sentence ->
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
            queue.close()
            ttsConsumer.cancel()
            throw ce
        }
    }

    fun cancelActiveTurn() {
        brainJob?.cancel()
        brainJob = null
        sentenceChannel?.close()
        sentenceChannel = null
        ttsQueueJob?.cancel()
        ttsQueueJob = null
        deepgramClient?.disconnect()
        deepgramClient = null
        audioEngine?.flushPlayback()
        if (isSpeaking.getAndSet(false) && active.get()) {
            onStateChanged(VoiceSessionState.LISTENING)
        }
    }

    fun setMuted(muted: Boolean) {
        audioEngine?.setMuted(muted)
    }

    fun stop() {
        active.set(false)
        cancelActiveTurn()
        turnJob?.cancel()
        turnJob = null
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

        try {
            httpClient.newCall(req).execute().use { r ->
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
                adapter.parseBatchSttResponse(raw, slot.modelId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.STT.displayTitle, slot.modelId))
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
        val reqRes = adapter.buildChatStreamRequest(
            baseUrl = slot.provider.baseUrl,
            modelId = slot.modelId,
            apiKey = slot.apiKey,
            systemPrompt = systemPrompt,
            userText = userText,
            history = history,
            maxTokens = 2048
        )
        val req = when (reqRes) {
            is SlotResult.Failure -> return@withContext reqRes
            is SlotResult.Success -> reqRes.value
        }

        try {
            httpClient.newCall(req).execute().use { r ->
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
                BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        val delta = adapter.extractStreamDelta(data)
                        if (delta.isNotEmpty()) {
                            full.append(delta)
                            onToken(delta)
                        }
                    }
                }
                SlotResult.Success(full.toString().trim())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, adapter.displayName, VoiceSlotType.AI_BRAIN.displayTitle, slot.modelId))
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

        try {
            httpClient.newCall(req).execute().use { r ->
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
        }
    }

    companion object {
        const val MAX_TURN_PCM_BYTES = 30 * 16000 * 2 // 30 seconds @ 16kHz mono PCM16

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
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
    }
}
