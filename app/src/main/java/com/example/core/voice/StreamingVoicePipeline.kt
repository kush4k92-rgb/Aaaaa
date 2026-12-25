package com.example.core.voice

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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
            // Avoid splitting decimals like "3.14" or very short abbreviations like "Dr."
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
 * Pipeline 2: Modular Streaming STT -> AI Brain -> Streaming TTS.
 * Each stage is STRICTLY bound to its own permanently locked slot:
 * - STT uses ONLY `sttSlot`
 * - AI Brain uses ONLY `aiBrainSlot`
 * - TTS uses ONLY `ttsSlot`
 * ZERO automatic model switching, ZERO provider switching, ZERO key rotation.
 */
class StreamingVoicePipeline(
    private val audioEngine: AudioCapturePlaybackEngine? = null,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val onStateChanged: (VoiceSessionState) -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onUserTranscript: (String) -> Unit = {},
    private val onAssistantTranscript: (String) -> Unit = {},
    private val onError: (VoiceError) -> Unit = {},
    private val brainOverride: (suspend (userText: String, onToken: (String) -> Unit) -> SlotResult<String>)? = null,
    private val ttsDispatcherOverride: (suspend (sentence: String, slot: ResolvedModelSlot) -> SlotResult<SynthesizedAudio>)? = null
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val active = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)

    private var turnJob: Job? = null
    private var brainJob: Job? = null
    private var ttsQueueJob: Job? = null
    private var sentenceChannel: Channel<String>? = null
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
        activeSttSlot = sttSlot
        activeBrainSlot = brainSlot
        activeTtsSlot = ttsSlot
        activeVoiceName = voiceName
        activeLanguageTag = languageTag
        activeSystemPrompt = systemPrompt
        activeScope = scope
        active.set(true)
        audioEngine?.requestAudioFocus()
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

        vad.reset()
        onStateChanged(VoiceSessionState.LISTENING)

        turnJob?.cancel()
        turnJob = scope.launch(Dispatchers.IO) {
            while (active.get()) {
                val wavBytes = captureUtteranceWav(engine, scope) ?: continue
                if (!active.get()) break

                onStateChanged(VoiceSessionState.THINKING)
                val tmpWav = File.createTempFile("jarvis_stt_", ".wav")
                val sttResult = try {
                    tmpWav.writeBytes(wavBytes)
                    transcribeWithSlot(sttSlot, tmpWav, activeLanguageTag)
                } finally {
                    tmpWav.delete()
                }

                when (sttResult) {
                    is SlotResult.Failure -> {
                        onError(sttResult.error)
                        break
                    }
                    is SlotResult.Success -> {
                        val userText = sttResult.value.trim()
                        if (userText.isEmpty()) {
                            onStateChanged(VoiceSessionState.LISTENING)
                            continue
                        }
                        onUserTranscript(userText)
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
                            break
                        }
                        if (active.get()) {
                            onStateChanged(VoiceSessionState.LISTENING)
                        }
                    }
                }
            }
        }
    }

    private suspend fun captureUtteranceWav(
        engine: AudioCapturePlaybackEngine,
        scope: CoroutineScope
    ): ByteArray? {
        val pcmStream = ByteArrayOutputStream()
        val done = CompletableDeferred<ByteArray?>()
        var startedSpeech = false
        vad.reset()

        val err = engine.startCapture(scope = scope) { chunk, _, rms ->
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
                pcmStream.write(chunk)
                return@startCapture
            }
            if (VadSignal.SpeechStart in signals) {
                startedSpeech = true
            }
            if (startedSpeech) {
                pcmStream.write(chunk)
            }
            if (VadSignal.SpeechEnd in signals) {
                val rawPcm = pcmStream.toByteArray()
                if (rawPcm.size > 3200) {
                    done.complete(wrapPcm16AsWav(rawPcm, sampleRate = 16000, channels = 1))
                } else {
                    done.complete(null)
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
     * Runs AI Brain streaming -> clause/sentence chunking -> ordered FIFO TTS synthesis & playback.
     * Directly callable from unit tests without Android audio hardware.
     */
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

        val ttsConsumer = scope.launch(Dispatchers.IO) {
            for (sentence in queue) {
                currentCoroutineContext().ensureActive()
                onSentenceDispatched?.invoke(sentence)
                val synth = if (ttsDispatcherOverride != null) {
                    ttsDispatcherOverride.invoke(sentence, ttsSlot)
                } else {
                    synthesizeSpeechWithSlot(ttsSlot, sentence, voiceName)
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
                    chunker.append(token).forEach { queue.trySend(it) }
                }
            } else {
                streamBrainWithSlot(brainSlot, systemPrompt, userText) { token ->
                    fullAssistant.append(token)
                    chunker.append(token).forEach { queue.trySend(it) }
                }
            }
            when (brainResult) {
                is SlotResult.Failure -> {
                    queue.close()
                    ttsConsumer.cancel()
                    return brainResult.error
                }
                is SlotResult.Success -> {
                    chunker.flush().forEach { queue.trySend(it) }
                    queue.close()
                    val text = fullAssistant.toString().trim().ifBlank { brainResult.value.trim() }
                    if (text.isNotEmpty()) {
                        onAssistantTranscript(text)
                    }
                }
            }
            ttsConsumer.join()
        } catch (ce: CancellationException) {
            queue.close()
            ttsConsumer.cancel()
            throw ce
        } finally {
            isSpeaking.set(false)
            sentenceChannel = null
            ttsQueueJob = null
        }

        return fatalError
    }

    /**
     * Instant barge-in cancellation: stops AI Brain stream, clears pending TTS queue, flushes AudioTrack.
     */
    fun cancelActiveTurn() {
        brainJob?.cancel()
        brainJob = null
        sentenceChannel?.close()
        sentenceChannel = null
        ttsQueueJob?.cancel()
        ttsQueueJob = null
        isSpeaking.set(false)
        audioEngine?.flushPlayback()
        if (active.get()) {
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
    }

    // ---- Single-Slot Provider Endpoints (Zero Fallback / Zero Key Rotation) ----

    suspend fun transcribeWithSlot(
        slot: ResolvedModelSlot,
        audioFile: File,
        languageTag: String = ""
    ): SlotResult<String> = withContext(Dispatchers.IO) {
        val base = slot.provider.baseUrl.trim().trimEnd('/')
        val proto = slot.provider.protocol.lowercase()
        val model = slot.modelId.trim()
        if (model.isBlank()) {
            return@withContext SlotResult.Failure(VoiceError.SlotNotConfigured(VoiceSlotType.STT.displayTitle))
        }
        try {
            val resp = if (proto == "gemini" || base.contains("generativelanguage.googleapis.com")) {
                val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
                val cleanModel = GeminiLiveWebSocketTransport.normalizeGeminiModel(model)
                val bodyJson = JSONObject().put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "text",
                                        "Transcribe this speech accurately in the exact language spoken. Return ONLY the transcript text."
                                    )
                                )
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject()
                                            .put("mime_type", "audio/wav")
                                            .put("data", b64)
                                    )
                                )
                        )
                    )
                )
                val req = Request.Builder()
                    .url("$base/models/$cleanModel:generateContent?key=${slot.apiKey.trim()}")
                    .post(bodyJson.toString().toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute()
            } else {
                val formBuilder = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        audioFile.name.ifBlank { "audio.wav" },
                        audioFile.asRequestBody("audio/wav".toMediaType())
                    )
                    .addFormDataPart("model", model)
                if (languageTag.isNotBlank()) {
                    formBuilder.addFormDataPart("language", languageTag.substringBefore("-"))
                }
                val req = Request.Builder()
                    .url("$base/audio/transcriptions")
                    .addHeader("Authorization", "Bearer ${slot.apiKey.trim()}")
                    .post(formBuilder.build())
                    .build()
                httpClient.newCall(req).execute()
            }

            resp.use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext SlotResult.Failure(
                        VoiceErrorParser.fromHttp(
                            code = r.code,
                            rawBody = raw,
                            providerLabel = slot.provider.name.ifBlank { slot.provider.vendor },
                            slotType = VoiceSlotType.STT,
                            modelId = model,
                            retryAfterHeader = r.header("Retry-After")
                        )
                    )
                }
                val text = if (proto == "gemini" || base.contains("generativelanguage.googleapis.com")) {
                    val root = JSONObject(raw)
                    root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text").orEmpty().trim()
                } else {
                    JSONObject(raw).optString("text").orEmpty().trim()
                }
                SlotResult.Success(text)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, slot.provider.name.ifBlank { slot.provider.vendor }))
        }
    }

    suspend fun streamBrainWithSlot(
        slot: ResolvedModelSlot,
        systemPrompt: String,
        userText: String,
        onToken: (String) -> Unit
    ): SlotResult<String> = withContext(Dispatchers.IO) {
        val base = slot.provider.baseUrl.trim().trimEnd('/')
        val proto = slot.provider.protocol.lowercase()
        val model = slot.modelId.trim()
        if (model.isBlank()) {
            return@withContext SlotResult.Failure(VoiceError.SlotNotConfigured(VoiceSlotType.AI_BRAIN.displayTitle))
        }
        try {
            if (proto == "gemini" || base.contains("generativelanguage.googleapis.com")) {
                val cleanModel = GeminiLiveWebSocketTransport.normalizeGeminiModel(model)
                val body = JSONObject()
                    .put(
                        "system_instruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    )
                    .put(
                        "contents",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", userText)))
                        )
                    )
                    .put("generationConfig", JSONObject().put("maxOutputTokens", 1024).put("temperature", 0.4))
                val req = Request.Builder()
                    .url("$base/models/$cleanModel:streamGenerateContent?alt=sse&key=${slot.apiKey.trim()}")
                    .post(body.toString().toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) {
                        val errBody = r.body?.string().orEmpty()
                        return@withContext SlotResult.Failure(
                            VoiceErrorParser.fromHttp(
                                code = r.code,
                                rawBody = errBody,
                                providerLabel = slot.provider.name.ifBlank { slot.provider.vendor },
                                slotType = VoiceSlotType.AI_BRAIN,
                                modelId = cleanModel,
                                retryAfterHeader = r.header("Retry-After")
                            )
                        )
                    }
                    val acc = StringBuilder()
                    BufferedReader(InputStreamReader(r.body!!.byteStream(), Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val trimmed = line.orEmpty().trim()
                            if (!trimmed.startsWith("data:")) continue
                            val data = trimmed.removePrefix("data:").trim()
                            if (data.isEmpty() || data == "[DONE]") break
                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                            val chunk = obj.optJSONArray("candidates")
                                ?.optJSONObject(0)
                                ?.optJSONObject("content")
                                ?.optJSONArray("parts")
                                ?.optJSONObject(0)
                                ?.optString("text").orEmpty()
                            if (chunk.isNotEmpty()) {
                                acc.append(chunk)
                                onToken(chunk)
                            }
                        }
                    }
                    return@withContext SlotResult.Success(acc.toString())
                }
            } else {
                val messages = JSONArray()
                if (systemPrompt.isNotBlank()) {
                    messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
                }
                messages.put(JSONObject().put("role", "user").put("content", userText))
                val body = JSONObject()
                    .put("model", model)
                    .put("messages", messages)
                    .put("max_tokens", 1024)
                    .put("temperature", 0.4)
                    .put("stream", true)
                val reqBuilder = Request.Builder()
                    .url("$base/chat/completions")
                    .post(body.toString().toRequestBody(jsonMedia))
                if (slot.apiKey.isNotBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer ${slot.apiKey.trim()}")
                }
                if (base.contains("openrouter.ai", ignoreCase = true)) {
                    reqBuilder.addHeader("HTTP-Referer", "https://jarvis-app.local")
                    reqBuilder.addHeader("X-Title", "JARVIS 2.0")
                }
                httpClient.newCall(reqBuilder.build()).execute().use { r ->
                    if (!r.isSuccessful) {
                        val errBody = r.body?.string().orEmpty()
                        return@withContext SlotResult.Failure(
                            VoiceErrorParser.fromHttp(
                                code = r.code,
                                rawBody = errBody,
                                providerLabel = slot.provider.name.ifBlank { slot.provider.vendor },
                                slotType = VoiceSlotType.AI_BRAIN,
                                modelId = model,
                                retryAfterHeader = r.header("Retry-After")
                            )
                        )
                    }
                    val acc = StringBuilder()
                    BufferedReader(InputStreamReader(r.body!!.byteStream(), Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val trimmed = line.orEmpty().trim()
                            if (!trimmed.startsWith("data:")) continue
                            val data = trimmed.removePrefix("data:").trim()
                            if (data.isEmpty() || data == "[DONE]") break
                            val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                            val delta = obj.optJSONArray("choices")
                                ?.optJSONObject(0)
                                ?.optJSONObject("delta")
                                ?.optString("content").orEmpty()
                            if (delta.isNotEmpty()) {
                                acc.append(delta)
                                onToken(delta)
                            }
                        }
                    }
                    return@withContext SlotResult.Success(acc.toString())
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, slot.provider.name.ifBlank { slot.provider.vendor }))
        }
    }

    suspend fun synthesizeSpeechWithSlot(
        slot: ResolvedModelSlot,
        text: String,
        voiceName: String = ""
    ): SlotResult<SynthesizedAudio> = withContext(Dispatchers.IO) {
        val base = slot.provider.baseUrl.trim().trimEnd('/')
        val proto = slot.provider.protocol.lowercase()
        val model = slot.modelId.trim()
        if (model.isBlank()) {
            return@withContext SlotResult.Failure(VoiceError.SlotNotConfigured(VoiceSlotType.TTS.displayTitle))
        }
        val cleanVoice = voiceName.removePrefix("api_").trim()
        try {
            if (proto == "gemini" || base.contains("generativelanguage.googleapis.com")) {
                val cleanModel = GeminiLiveWebSocketTransport.normalizeGeminiModel(model)
                val body = JSONObject()
                    .put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
                        )
                    )
                    .put(
                        "generationConfig",
                        JSONObject()
                            .put("responseModalities", JSONArray().put("AUDIO"))
                            .put(
                                "speechConfig",
                                JSONObject().put(
                                    "voiceConfig",
                                    JSONObject().put(
                                        "prebuiltVoiceConfig",
                                        JSONObject().put("voiceName", cleanVoice.ifBlank { "Kore" })
                                    )
                                )
                            )
                    )
                val req = Request.Builder()
                    .url("$base/models/$cleanModel:generateContent?key=${slot.apiKey.trim()}")
                    .post(body.toString().toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        return@withContext SlotResult.Failure(
                            VoiceErrorParser.fromHttp(
                                code = r.code,
                                rawBody = raw,
                                providerLabel = slot.provider.name.ifBlank { slot.provider.vendor },
                                slotType = VoiceSlotType.TTS,
                                modelId = cleanModel,
                                retryAfterHeader = r.header("Retry-After")
                            )
                        )
                    }
                    val root = JSONObject(raw)
                    val inline = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.let { it.optJSONObject("inlineData") ?: it.optJSONObject("inline_data") }
                    val b64 = inline?.optString("data").orEmpty()
                    if (b64.isBlank()) {
                        return@withContext SlotResult.Failure(
                            VoiceError.EndpointIncompatible(
                                slotName = VoiceSlotType.TTS.displayTitle,
                                modelId = cleanModel,
                                detail = "Response did not include audio bytes"
                            )
                        )
                    }
                    val mime = inline?.optString("mimeType").orEmpty()
                    val rate = GeminiLiveWebSocketTransport.parseSampleRate(mime, 24000)
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    SlotResult.Success(SynthesizedAudio(pcm, rate))
                }
            } else {
                val body = JSONObject()
                    .put("model", model)
                    .put("input", text)
                    .put("voice", cleanVoice.ifBlank { "nova" })
                    .put("response_format", "pcm")
                val req = Request.Builder()
                    .url("$base/audio/speech")
                    .addHeader("Authorization", "Bearer ${slot.apiKey.trim()}")
                    .post(body.toString().toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) {
                        val errBody = r.body?.string().orEmpty()
                        return@withContext SlotResult.Failure(
                            VoiceErrorParser.fromHttp(
                                code = r.code,
                                rawBody = errBody,
                                providerLabel = slot.provider.name.ifBlank { slot.provider.vendor },
                                slotType = VoiceSlotType.TTS,
                                modelId = model,
                                retryAfterHeader = r.header("Retry-After")
                            )
                        )
                    }
                    val bytes = r.body?.bytes() ?: ByteArray(0)
                    SlotResult.Success(SynthesizedAudio(bytes, 24000))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SlotResult.Failure(VoiceErrorParser.fromThrowable(t, slot.provider.name.ifBlank { slot.provider.vendor }))
        }
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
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
