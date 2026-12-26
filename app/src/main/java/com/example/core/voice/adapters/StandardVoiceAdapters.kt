package com.example.core.voice.adapters

import android.util.Base64
import com.example.core.voice.AudioCapturePlaybackEngine
import com.example.core.voice.GeminiLiveWebSocketTransport
import com.example.core.voice.SlotHealthState
import com.example.core.voice.SlotResult
import com.example.core.voice.SynthesizedAudio
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceSanitizer
import com.example.core.voice.VoiceSlotType
import com.example.data.db.ProviderProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
private val WAV_MEDIA = "audio/wav".toMediaType()

internal fun sanitizeBase(raw: String, fallback: String): String =
    raw.trim().trimEnd('/').ifBlank { fallback }

internal fun isLongStoryOrDetailedQuery(userText: String): Boolean {
    val l = userText.trim().lowercase()
    if (l.isEmpty()) return false
    val markers = listOf(
        "kahani sunao", "kahani", "story", "detail mein", "detail me",
        "pura batao", "poora batao", "step by step", "step-by-step",
        "deep analysis", "analyze deeply", "detailed explanation",
        "write complete code", "full architecture", "prove that",
        "mathematical proof", "compare in detail", "vistaar se", "poora code"
    )
    return l.length > 260 || markers.any { l.contains(it) }
}

internal fun isComplexReasoningQuery(userText: String): Boolean =
    isLongStoryOrDetailedQuery(userText)

internal fun openAiChatBody(
    modelId: String,
    systemPrompt: String,
    userText: String,
    history: List<Pair<String, String>>,
    maxTokens: Int,
    preferLowLatency: Boolean = true
): JSONObject {
    val msgs = JSONArray()
    if (systemPrompt.isNotBlank()) {
        msgs.put(JSONObject().put("role", "system").put("content", systemPrompt))
    }
    for ((role, text) in history.takeLast(12)) {
        msgs.put(JSONObject().put("role", if (role == "user") "user" else "assistant").put("content", text))
    }
    msgs.put(JSONObject().put("role", "user").put("content", userText))
    val cleanModel = modelId.trim()
    val body = JSONObject()
        .put("model", cleanModel)
        .put("stream", true)
        .put("max_tokens", maxTokens.coerceIn(64, 4096))
        .put("messages", msgs)
    val lower = cleanModel.lowercase()
    val isReasoningModel = lower.startsWith("o1") || lower.startsWith("o3") ||
        lower.startsWith("o4") || lower.startsWith("gpt-5")
    if (preferLowLatency && isReasoningModel && !isComplexReasoningQuery(userText)) {
        body.put("reasoning_effort", "low")
    }
    return body
}

internal fun parseOpenAiSseDelta(data: String): String {
    if (data.isBlank() || data == "[DONE]") return ""
    return runCatching {
        JSONObject(data)
            .optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("delta")
            ?.optString("content")
            .orEmpty()
    }.getOrDefault("")
}

internal fun parseOpenAiSttJson(rawBody: String, modelId: String): SlotResult<String> {
    val text = runCatching { JSONObject(rawBody).optString("text").trim() }.getOrDefault("")
    return if (text.isNotBlank()) {
        SlotResult.Success(text)
    } else {
        SlotResult.Failure(
            VoiceError.EndpointIncompatible(
                slotName = VoiceSlotType.STT.displayTitle,
                modelId = modelId,
                detail = "Transcription returned empty text"
            )
        )
    }
}

internal suspend fun runHttpVerifyProbe(
    adapter: VoiceProviderAdapter,
    slotType: VoiceSlotType,
    provider: ProviderProfileEntity,
    modelId: String,
    apiKey: String,
    voiceId: String,
    httpClient: OkHttpClient
): SlotHealthState = withContext(Dispatchers.IO) {
    if (modelId.isBlank()) return@withContext failHealth("Model ID is empty")
    if (apiKey.isBlank()) return@withContext failHealth("API key missing")
    if (!VoiceProviderAdapterRegistry.isSlotSupported(adapter, slotType)) {
        return@withContext failHealth(VoiceProviderAdapterRegistry.unsupportedReason(adapter, slotType))
    }
    val reqResult: SlotResult<Request> = when (slotType) {
        VoiceSlotType.AI_BRAIN -> adapter.buildChatStreamRequest(
            baseUrl = provider.baseUrl,
            modelId = modelId,
            apiKey = apiKey,
            systemPrompt = "Reply with OK.",
            userText = "ping",
            maxTokens = 16
        )
        VoiceSlotType.TTS -> adapter.buildTtsRequest(
            baseUrl = provider.baseUrl,
            modelId = modelId,
            apiKey = apiKey,
            text = "Hello",
            voiceId = voiceId
        )
        VoiceSlotType.STT -> {
            // 0.3s silent WAV probe validates endpoint + auth + model compatibility without faking success
            val silentWav = com.example.core.voice.StreamingVoicePipeline.wrapPcm16AsWav(ByteArray(9600), 16000, 1)
            adapter.buildBatchSttRequest(
                baseUrl = provider.baseUrl,
                modelId = modelId,
                apiKey = apiKey,
                wavBytes = silentWav,
                languageTag = "en"
            )
        }
        VoiceSlotType.LIVE_VOICE -> return@withContext SlotHealthState(
            status = com.example.core.voice.SlotVerificationStatus.CONFIGURED,
            detail = "Live WS verified on Connect (tap Reactor to test real-time setupComplete).",
            lastCheckedAtMs = System.currentTimeMillis()
        )
    }

    val req = when (reqResult) {
        is SlotResult.Failure -> return@withContext failHealth(reqResult.error.actionableReason)
        is SlotResult.Success -> reqResult.value
    }

    try {
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                val err = VoiceErrorParser.fromHttp(
                    code = resp.code,
                    rawBody = errBody,
                    providerLabel = adapter.displayName,
                    slotType = slotType,
                    modelId = modelId,
                    retryAfterHeader = resp.header("Retry-After")
                )
                return@withContext failHealth(err.actionableReason)
            }
            if (slotType == VoiceSlotType.TTS) {
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val ct = resp.header("Content-Type").orEmpty()
                return@withContext when (val parsed = adapter.parseTtsResponse(bytes, ct, modelId)) {
                    is SlotResult.Success -> {
                        if (parsed.value.pcm16.isNotEmpty()) {
                            verifiedHealth("TTS audio returned (${parsed.value.pcm16.size} bytes @ ${parsed.value.sampleRateHz}Hz)")
                        } else {
                            failHealth("TTS endpoint returned empty audio bytes.")
                        }
                    }
                    is SlotResult.Failure -> failHealth(parsed.error.actionableReason)
                }
            }
            val bodyText = resp.body?.string().orEmpty().trim()
            if (bodyText.isBlank()) {
                return@withContext failHealth("Provider returned HTTP ${resp.code} with an empty body.")
            }
            if (bodyText.startsWith("<!DOCTYPE", true) || bodyText.startsWith("<html", true)) {
                return@withContext failHealth("Unexpected HTML portal page returned instead of API JSON.")
            }
            val embeddedErr = runCatching {
                if (bodyText.startsWith("{")) {
                    val obj = JSONObject(bodyText)
                    val err = obj.optJSONObject("error")?.optString("message").orEmpty()
                        .ifBlank { obj.optString("error").takeIf { it.isNotBlank() && it != "null" && it != "false" }.orEmpty() }
                    err
                } else ""
            }.getOrDefault("")
            if (embeddedErr.isNotBlank()) {
                return@withContext failHealth(com.example.core.SecretRedactor.redactSecrets(embeddedErr))
            }
            if (slotType == VoiceSlotType.AI_BRAIN) {
                val hasDeltaOrContent = bodyText.lines().any { line ->
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]" || data.isBlank()) false
                    else adapter.extractStreamDelta(data).isNotEmpty()
                } || bodyText.contains("\"text\"") || bodyText.contains("\"content\"")
                if (!hasDeltaOrContent) {
                    return@withContext failHealth("HTTP ${resp.code} returned no AI completion text.")
                }
            } else if (slotType == VoiceSlotType.STT) {
                val hasTranscriptKey = bodyText.contains("text", true) || bodyText.contains("transcript", true) || bodyText.contains("candidates", true)
                if (!hasTranscriptKey) {
                    return@withContext failHealth("HTTP ${resp.code} returned unrecognized STT response.")
                }
            }
            verifiedHealth("${slotType.displayTitle} verified (HTTP ${resp.code})")
        }
    } catch (t: Throwable) {
        failHealth(VoiceErrorParser.fromThrowable(t, adapter.displayName, slotType.displayTitle, modelId).actionableReason)
    }
}

// -----------------------------------------------------------------------------
// 1. Gemini (Google Generative Language API)
// -----------------------------------------------------------------------------
class GeminiVoiceAdapter : VoiceProviderAdapter {
    override val providerKey = "gemini"
    override val displayName = "Gemini"
    override val capabilities = ProviderCapabilities(
        supportsNativeLive = true,
        supportsStreamingStt = false, // Batch audio generateContent (Live WS is Speech-to-Speech)
        supportsBatchStt = true,
        supportsAiBrain = true,
        supportsTts = true,
        sttSampleRateHz = 16000,
        ttsSampleRateHz = 24000,
        defaultVoices = listOf(
            // Male (6)
            ProviderVoicePreset("Charon", "Charon • Deep & Calm", "MALE"),
            ProviderVoicePreset("Fenrir", "Fenrir • Bold & Energetic", "MALE"),
            ProviderVoicePreset("Puck", "Puck • Crisp & Youthful", "MALE"),
            ProviderVoicePreset("Orus", "Orus • Firm & Clear", "MALE"),
            ProviderVoicePreset("Algenib", "Algenib • Mature & Deep", "MALE"),
            ProviderVoicePreset("Enceladus", "Enceladus • Soft & Calm", "MALE"),
            // Female (6)
            ProviderVoicePreset("Kore", "Kore • Warm & Clear", "FEMALE"),
            ProviderVoicePreset("Aoede", "Aoede • Breezy & Melodic", "FEMALE"),
            ProviderVoicePreset("Leda", "Leda • Bright & Youthful", "FEMALE"),
            ProviderVoicePreset("Zephyr", "Zephyr • Smooth & Gentle", "FEMALE"),
            ProviderVoicePreset("Autonoe", "Autonoe • Friendly & Natural", "FEMALE"),
            ProviderVoicePreset("Callirrhoe", "Callirrhoe • Calm & Soft", "FEMALE")
        )
    )

    override fun normalizedBaseUrl(rawBaseUrl: String): String =
        sanitizeBase(rawBaseUrl, "https://generativelanguage.googleapis.com/v1beta")

    override fun authHeaders(apiKey: String): Map<String, String> =
        mapOf("x-goog-api-key" to apiKey.trim())

    override fun buildChatStreamRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userText: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        preferLowLatency: Boolean
    ): SlotResult<Request> {
        val model = GeminiLiveWebSocketTransport.normalizeGeminiModel(modelId)
        val contents = JSONArray()
        for ((role, text) in history.takeLast(12)) {
            contents.put(
                JSONObject()
                    .put("role", if (role == "user") "user" else "model")
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userText)))
        )
        val genConfig = JSONObject().put("maxOutputTokens", maxTokens.coerceIn(64, 4096))
        if (preferLowLatency && model.contains("2.5", ignoreCase = true) && !isComplexReasoningQuery(userText)) {
            genConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val body = JSONObject().put("contents", contents)
            .put("generationConfig", genConfig)
        if (systemPrompt.isNotBlank()) {
            body.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
        }
        val url = "${normalizedBaseUrl(baseUrl)}/models/$model:streamGenerateContent?alt=sse&key=${apiKey.trim()}"
        return SlotResult.Success(
            Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey.trim())
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun extractStreamDelta(sseData: String): String = runCatching {
        val parts = JSONObject(sseData)
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return@runCatching ""
        buildString {
            for (i in 0 until parts.length()) {
                val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (t.isNotEmpty()) append(t)
            }
        }
    }.getOrDefault("")

    override fun buildTtsRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        text: String,
        voiceId: String
    ): SlotResult<Request> {
        val model = GeminiLiveWebSocketTransport.normalizeGeminiModel(modelId)
        val cleanVoice = VoiceSanitizer.sanitizeGeminiVoice(voiceId)
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text))))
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
                                JSONObject().put("voiceName", cleanVoice)
                            )
                        )
                    )
            )
        val url = "${normalizedBaseUrl(baseUrl)}/models/$model:generateContent?key=${apiKey.trim()}"
        return SlotResult.Success(
            Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey.trim())
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun parseTtsResponse(
        rawBytes: ByteArray,
        contentType: String,
        modelId: String
    ): SlotResult<SynthesizedAudio> {
        val raw = rawBytes.toString(Charsets.UTF_8)
        val inline = runCatching {
            JSONObject(raw)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.let { it.optJSONObject("inlineData") ?: it.optJSONObject("inline_data") }
        }.getOrNull()
        val b64 = inline?.optString("data").orEmpty()
        if (b64.isBlank()) {
            return SlotResult.Failure(
                VoiceError.EndpointIncompatible(
                    slotName = VoiceSlotType.TTS.displayTitle,
                    modelId = modelId,
                    detail = "Gemini TTS response did not include inline audio bytes"
                )
            )
        }
        val mime = inline?.optString("mimeType").orEmpty()
        val rate = GeminiLiveWebSocketTransport.parseSampleRate(mime, 24000)
        val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: ByteArray(0)
        if (pcm.isEmpty()) {
            return SlotResult.Failure(
                VoiceError.ProtocolError(0, "Decoded Gemini TTS audio was empty", VoiceSlotType.TTS.displayTitle, modelId)
            )
        }
        return SlotResult.Success(SynthesizedAudio(pcm, rate))
    }

    override fun buildBatchSttRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String
    ): SlotResult<Request> {
        val model = GeminiLiveWebSocketTransport.normalizeGeminiModel(modelId)
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt = buildString {
            append("Transcribe the spoken audio verbatim with no extra commentary or markdown.")
            if (languageTag.isNotBlank()) append(" Language hint: $languageTag.")
        }
        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put(
                    "parts",
                    JSONArray()
                        .put(JSONObject().put("text", prompt))
                        .put(
                            JSONObject().put(
                                "inline_data",
                                JSONObject().put("mime_type", "audio/wav").put("data", b64)
                            )
                        )
                )
            )
        )
        val url = "${normalizedBaseUrl(baseUrl)}/models/$model:generateContent?key=${apiKey.trim()}"
        return SlotResult.Success(
            Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey.trim())
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String> {
        val text = runCatching {
            JSONObject(rawBody)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                .orEmpty()
        }.getOrDefault("")
        return if (text.isNotBlank()) {
            SlotResult.Success(text)
        } else {
            SlotResult.Failure(
                VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, modelId, "Empty transcription response")
            )
        }
    }

    override suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState = runHttpVerifyProbe(this, slotType, provider, modelId, apiKey, voiceId, httpClient)
}

// -----------------------------------------------------------------------------
// 2. OpenAI (Realtime WS, /audio/transcriptions, /chat/completions, /audio/speech)
// -----------------------------------------------------------------------------
open class OpenAiVoiceAdapter(
    override val providerKey: String = "openai",
    override val displayName: String = "OpenAI",
    private val defaultBase: String = "https://api.openai.com/v1",
    override val capabilities: ProviderCapabilities = ProviderCapabilities(
        supportsNativeLive = true,
        supportsStreamingStt = true,
        supportsBatchStt = true,
        supportsAiBrain = true,
        supportsTts = true,
        supportsIncrementalTtsStream = true,
        sttSampleRateHz = 16000,
        ttsSampleRateHz = 24000,
        defaultVoices = listOf(
            // Male (4)
            ProviderVoicePreset("onyx", "Onyx • Deep & Authoritative", "MALE"),
            ProviderVoicePreset("echo", "Echo • Clear & Crisp", "MALE"),
            ProviderVoicePreset("ash", "Ash • Bold & Direct", "MALE"),
            ProviderVoicePreset("verse", "Verse • Dynamic & Expressive", "MALE"),
            // Female (5)
            ProviderVoicePreset("nova", "Nova • Warm & Balanced", "FEMALE"),
            ProviderVoicePreset("alloy", "Alloy • Neutral & Clear", "FEMALE"),
            ProviderVoicePreset("shimmer", "Shimmer • Soft & Gentle", "FEMALE"),
            ProviderVoicePreset("coral", "Coral • Bright & Friendly", "FEMALE"),
            ProviderVoicePreset("sage", "Sage • Calm & Thoughtful", "FEMALE")
        )
    ),
    private val extraHeaders: Map<String, String> = emptyMap()
) : VoiceProviderAdapter {

    override fun normalizedBaseUrl(rawBaseUrl: String): String = sanitizeBase(rawBaseUrl, defaultBase)

    override fun authHeaders(apiKey: String): Map<String, String> =
        buildMap {
            put("Authorization", "Bearer ${apiKey.trim()}")
            putAll(extraHeaders)
        }

    override fun buildChatStreamRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userText: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        preferLowLatency: Boolean
    ): SlotResult<Request> {
        val body = openAiChatBody(modelId, systemPrompt, userText, history, maxTokens, preferLowLatency)
        val b = Request.Builder()
            .url("${normalizedBaseUrl(baseUrl)}/chat/completions")
            .post(body.toString().toRequestBody(JSON_MEDIA))
        authHeaders(apiKey).forEach { (k, v) -> b.addHeader(k, v) }
        return SlotResult.Success(b.build())
    }

    override fun extractStreamDelta(sseData: String): String = parseOpenAiSseDelta(sseData)

    override fun buildTtsRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        text: String,
        voiceId: String
    ): SlotResult<Request> {
        if (!capabilities.supportsTts) {
            return SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.TTS.displayTitle, modelId, "$displayName does not support TTS"))
        }
        val body = JSONObject()
            .put("model", modelId.trim())
            .put("input", text)
            .put("voice", VoiceSanitizer.sanitizeOpenAiVoice(voiceId, realtimeOnly = false))
            .put("response_format", "pcm")
        val b = Request.Builder()
            .url("${normalizedBaseUrl(baseUrl)}/audio/speech")
            .post(body.toString().toRequestBody(JSON_MEDIA))
        authHeaders(apiKey).forEach { (k, v) -> b.addHeader(k, v) }
        return SlotResult.Success(b.build())
    }

    override fun parseTtsResponse(
        rawBytes: ByteArray,
        contentType: String,
        modelId: String
    ): SlotResult<SynthesizedAudio> {
        if (rawBytes.isEmpty()) {
            return SlotResult.Failure(VoiceError.ProtocolError(0, "$displayName returned empty TTS audio", VoiceSlotType.TTS.displayTitle, modelId))
        }
        val (clean, rate) = AudioCapturePlaybackEngine.normalizeAudioChunk(rawBytes, 24000)
        return SlotResult.Success(SynthesizedAudio(clean, rate))
    }

    override fun buildBatchSttRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String
    ): SlotResult<Request> {
        if (!capabilities.supportsBatchStt) {
            return SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, modelId, "$displayName does not support STT"))
        }
        val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wavBytes.toRequestBody(WAV_MEDIA))
            .addFormDataPart("model", modelId.trim())
        if (languageTag.isNotBlank()) mp.addFormDataPart("language", languageTag)
        val b = Request.Builder()
            .url("${normalizedBaseUrl(baseUrl)}/audio/transcriptions")
            .post(mp.build())
        authHeaders(apiKey).forEach { (k, v) -> b.addHeader(k, v) }
        return SlotResult.Success(b.build())
    }

    override fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String> =
        parseOpenAiSttJson(rawBody, modelId)

    override suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState = runHttpVerifyProbe(this, slotType, provider, modelId, apiKey, voiceId, httpClient)
}

// -----------------------------------------------------------------------------
// 3. Claude (Anthropic) — AI Brain only (explicitly non-STT / non-TTS)
// -----------------------------------------------------------------------------
class ClaudeVoiceAdapter : VoiceProviderAdapter {
    override val providerKey = "anthropic"
    override val displayName = "Claude (Anthropic)"
    override val capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = false,
        supportsBatchStt = false,
        supportsAiBrain = true,
        supportsTts = false
    )

    override fun normalizedBaseUrl(rawBaseUrl: String): String = sanitizeBase(rawBaseUrl, "https://api.anthropic.com")

    override fun authHeaders(apiKey: String): Map<String, String> = mapOf(
        "x-api-key" to apiKey.trim(),
        "anthropic-version" to "2023-06-01"
    )

    override fun buildChatStreamRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userText: String,
        history: List<Pair<String, String>>,
        maxTokens: Int,
        preferLowLatency: Boolean
    ): SlotResult<Request> {
        val msgs = JSONArray()
        for ((role, text) in history.takeLast(12)) {
            msgs.put(JSONObject().put("role", if (role == "user") "user" else "assistant").put("content", text))
        }
        msgs.put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject()
            .put("model", modelId.trim())
            .put("stream", true)
            .put("max_tokens", maxTokens.coerceIn(64, 4096))
            .put("messages", msgs)
        if (systemPrompt.isNotBlank()) body.put("system", systemPrompt)
        val url = normalizedBaseUrl(baseUrl).let {
            if (it.endsWith("/v1")) "$it/messages" else "$it/v1/messages"
        }
        return SlotResult.Success(
            Request.Builder()
                .url(url)
                .addHeader("x-api-key", apiKey.trim())
                .addHeader("anthropic-version", "2023-06-01")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun extractStreamDelta(sseData: String): String = runCatching {
        val obj = JSONObject(sseData)
        if (obj.optString("type") == "content_block_delta") {
            obj.optJSONObject("delta")?.optString("text").orEmpty()
        } else ""
    }.getOrDefault("")

    override fun buildTtsRequest(baseUrl: String, modelId: String, apiKey: String, text: String, voiceId: String): SlotResult<Request> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.TTS.displayTitle, modelId, "Claude is an AI Brain model only and does not support TTS."))

    override fun parseTtsResponse(rawBytes: ByteArray, contentType: String, modelId: String): SlotResult<SynthesizedAudio> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.TTS.displayTitle, modelId, "Claude does not support TTS."))

    override fun buildBatchSttRequest(baseUrl: String, modelId: String, apiKey: String, wavBytes: ByteArray, languageTag: String): SlotResult<Request> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, modelId, "Claude is an AI Brain model only and does not support STT."))

    override fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, modelId, "Claude does not support STT."))

    override suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState = runHttpVerifyProbe(this, slotType, provider, modelId, apiKey, voiceId, httpClient)
}

// -----------------------------------------------------------------------------
// 4. DeepSeek — AI Brain only
// -----------------------------------------------------------------------------
class DeepSeekVoiceAdapter : OpenAiVoiceAdapter(
    providerKey = "deepseek",
    displayName = "DeepSeek",
    defaultBase = "https://api.deepseek.com",
    capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = false,
        supportsBatchStt = false,
        supportsAiBrain = true,
        supportsTts = false
    )
)

// -----------------------------------------------------------------------------
// 5. OpenRouter — AI Brain with HTTP-Referer + X-Title + max_tokens <= 4096
// -----------------------------------------------------------------------------
class OpenRouterVoiceAdapter : OpenAiVoiceAdapter(
    providerKey = "openrouter",
    displayName = "OpenRouter",
    defaultBase = "https://openrouter.ai/api/v1",
    capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = false,
        supportsBatchStt = false,
        supportsAiBrain = true,
        supportsTts = false
    ),
    extraHeaders = mapOf(
        "HTTP-Referer" to "https://jarvis.local",
        "X-Title" to "JARVIS 2.0"
    )
)

// -----------------------------------------------------------------------------
// 6. Groq — Batch Whisper STT + Streaming AI Brain
// -----------------------------------------------------------------------------
class GroqVoiceAdapter : OpenAiVoiceAdapter(
    providerKey = "groq",
    displayName = "Groq",
    defaultBase = "https://api.groq.com/openai/v1",
    capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = false, // Honest: Groq Whisper is Batch STT over WAV
        supportsBatchStt = true,
        supportsAiBrain = true,
        supportsTts = false,
        sttSampleRateHz = 16000
    )
)

// -----------------------------------------------------------------------------
// 7. ElevenLabs — xi-api-key, /v1/text-to-speech/{voice_id}/stream + /v1/speech-to-text
// -----------------------------------------------------------------------------
class ElevenLabsVoiceAdapter : VoiceProviderAdapter {
    override val providerKey = "elevenlabs"
    override val displayName = "ElevenLabs"
    override val capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = false,
        supportsBatchStt = true,
        supportsAiBrain = false,
        supportsTts = true,
        supportsIncrementalTtsStream = true,
        sttSampleRateHz = 16000,
        ttsSampleRateHz = 24000,
        defaultVoices = listOf(
            ProviderVoicePreset("EXAVITQu4vr4xnSDxMaL", "Sarah (Natural)", "FEMALE"),
            ProviderVoicePreset("21m00Tcm4TlvDq8ikWAM", "Rachel (Clear)", "FEMALE"),
            ProviderVoicePreset("pNInz6obpgDQGcFmaJgB", "Adam (Deep)", "MALE"),
            ProviderVoicePreset("ErXwobaYiN019PkySvjV", "Antoni (Warm)", "MALE")
        )
    )

    override fun normalizedBaseUrl(rawBaseUrl: String): String = sanitizeBase(rawBaseUrl, "https://api.elevenlabs.io")

    override fun authHeaders(apiKey: String): Map<String, String> = mapOf("xi-api-key" to apiKey.trim())

    override fun buildChatStreamRequest(baseUrl: String, modelId: String, apiKey: String, systemPrompt: String, userText: String, history: List<Pair<String, String>>, maxTokens: Int, preferLowLatency: Boolean): SlotResult<Request> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.AI_BRAIN.displayTitle, modelId, "ElevenLabs does not provide a chat AI Brain."))

    override fun extractStreamDelta(sseData: String): String = ""

    override fun buildTtsRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        text: String,
        voiceId: String
    ): SlotResult<Request> {
        val cleanVoice = VoiceSanitizer.sanitizeElevenLabsVoice(voiceId)
        val base = normalizedBaseUrl(baseUrl).removeSuffix("/v1")
        val url = "$base/v1/text-to-speech/$cleanVoice/stream?output_format=pcm_24000"
        val body = JSONObject()
            .put("text", text)
            .put("model_id", modelId.trim().ifBlank { "eleven_multilingual_v2" })
        return SlotResult.Success(
            Request.Builder()
                .url(url)
                .addHeader("xi-api-key", apiKey.trim())
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun parseTtsResponse(rawBytes: ByteArray, contentType: String, modelId: String): SlotResult<SynthesizedAudio> {
        if (rawBytes.isEmpty()) {
            return SlotResult.Failure(VoiceError.ProtocolError(0, "ElevenLabs returned empty audio", VoiceSlotType.TTS.displayTitle, modelId))
        }
        return SlotResult.Success(SynthesizedAudio(rawBytes, 24000))
    }

    override fun buildBatchSttRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String
    ): SlotResult<Request> {
        val base = normalizedBaseUrl(baseUrl).removeSuffix("/v1")
        val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wavBytes.toRequestBody(WAV_MEDIA))
            .addFormDataPart("model_id", modelId.trim().ifBlank { "scribe_v1" })
        if (languageTag.isNotBlank()) mp.addFormDataPart("language_code", languageTag)
        return SlotResult.Success(
            Request.Builder()
                .url("$base/v1/speech-to-text")
                .addHeader("xi-api-key", apiKey.trim())
                .post(mp.build())
                .build()
        )
    }

    override fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String> =
        parseOpenAiSttJson(rawBody, modelId)

    override suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState = runHttpVerifyProbe(this, slotType, provider, modelId, apiKey, voiceId, httpClient)
}

// -----------------------------------------------------------------------------
// 8. Deepgram — Authorization: Token <key>, wss://api.deepgram.com/v1/listen + /v1/speak
// -----------------------------------------------------------------------------
class DeepgramVoiceAdapter : VoiceProviderAdapter {
    override val providerKey = "deepgram"
    override val displayName = "Deepgram"
    override val capabilities = ProviderCapabilities(
        supportsNativeLive = false,
        supportsStreamingStt = true, // Genuine WebSocket streaming STT!
        supportsBatchStt = true,
        supportsAiBrain = false,
        supportsTts = true,
        supportsIncrementalTtsStream = true,
        sttSampleRateHz = 16000,
        ttsSampleRateHz = 24000,
        defaultVoices = listOf(
            ProviderVoicePreset("aura-asteria-en", "Aura Asteria", "FEMALE"),
            ProviderVoicePreset("aura-luna-en", "Aura Luna", "FEMALE"),
            ProviderVoicePreset("aura-orion-en", "Aura Orion", "MALE"),
            ProviderVoicePreset("aura-arcas-en", "Aura Arcas", "MALE")
        )
    )

    override fun normalizedBaseUrl(rawBaseUrl: String): String = sanitizeBase(rawBaseUrl, "https://api.deepgram.com")

    override fun authHeaders(apiKey: String): Map<String, String> =
        mapOf("Authorization" to "Token ${apiKey.trim()}")

    override fun buildStreamingSttUrl(
        baseUrl: String,
        modelId: String,
        sampleRateHz: Int,
        languageTag: String
    ): String {
        val cleanBase = normalizedBaseUrl(baseUrl)
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
            .removeSuffix("/v1")
        val model = URLEncoder.encode(modelId.trim().ifBlank { "nova-2" }, "UTF-8")
        val langPart = if (languageTag.isNotBlank()) "&language=${URLEncoder.encode(languageTag, "UTF-8")}" else "&detect_language=true"
        return "$cleanBase/v1/listen?model=$model&encoding=linear16&sample_rate=$sampleRateHz&channels=1&interim_results=true&punctuate=true&endpointing=800&utterance_end_ms=1000$langPart"
    }

    override fun buildChatStreamRequest(baseUrl: String, modelId: String, apiKey: String, systemPrompt: String, userText: String, history: List<Pair<String, String>>, maxTokens: Int, preferLowLatency: Boolean): SlotResult<Request> =
        SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.AI_BRAIN.displayTitle, modelId, "Deepgram does not provide a chat AI Brain."))

    override fun extractStreamDelta(sseData: String): String = ""

    override fun buildTtsRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        text: String,
        voiceId: String
    ): SlotResult<Request> {
        val base = normalizedBaseUrl(baseUrl).removeSuffix("/v1")
        val selectedVoice = VoiceSanitizer.sanitizeDeepgramVoice(voiceId, modelId)
        val enc = URLEncoder.encode(selectedVoice, "UTF-8")
        val body = JSONObject().put("text", text)
        return SlotResult.Success(
            Request.Builder()
                .url("$base/v1/speak?model=$enc&encoding=linear16&sample_rate=24000&container=none")
                .addHeader("Authorization", "Token ${apiKey.trim()}")
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        )
    }

    override fun parseTtsResponse(rawBytes: ByteArray, contentType: String, modelId: String): SlotResult<SynthesizedAudio> {
        if (rawBytes.isEmpty()) {
            return SlotResult.Failure(VoiceError.ProtocolError(0, "Deepgram returned empty audio", VoiceSlotType.TTS.displayTitle, modelId))
        }
        val (clean, rate) = AudioCapturePlaybackEngine.normalizeAudioChunk(rawBytes, 24000)
        return SlotResult.Success(SynthesizedAudio(clean, rate))
    }

    override fun buildBatchSttRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String
    ): SlotResult<Request> {
        val base = normalizedBaseUrl(baseUrl).removeSuffix("/v1")
        val model = URLEncoder.encode(modelId.trim().ifBlank { "nova-2" }, "UTF-8")
        val langPart = if (languageTag.isNotBlank()) "&language=${URLEncoder.encode(languageTag, "UTF-8")}" else "&detect_language=true"
        return SlotResult.Success(
            Request.Builder()
                .url("$base/v1/listen?model=$model&smart_format=true$langPart")
                .addHeader("Authorization", "Token ${apiKey.trim()}")
                .post(wavBytes.toRequestBody(WAV_MEDIA))
                .build()
        )
    }

    override fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String> {
        val text = runCatching {
            JSONObject(rawBody)
                .optJSONObject("results")
                ?.optJSONArray("channels")
                ?.optJSONObject(0)
                ?.optJSONArray("alternatives")
                ?.optJSONObject(0)
                ?.optString("transcript")
                ?.trim()
                .orEmpty()
        }.getOrDefault("")
        return if (text.isNotBlank()) {
            SlotResult.Success(text)
        } else {
            SlotResult.Failure(VoiceError.EndpointIncompatible(VoiceSlotType.STT.displayTitle, modelId, "Deepgram returned empty transcript"))
        }
    }

    override suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState = runHttpVerifyProbe(this, slotType, provider, modelId, apiKey, voiceId, httpClient)
}

// -----------------------------------------------------------------------------
// 9. Compatible Custom API
// -----------------------------------------------------------------------------
class CustomOpenAiCompatAdapter(
    customName: String
) : OpenAiVoiceAdapter(
    providerKey = "custom_openai_compat",
    displayName = customName,
    defaultBase = "",
    capabilities = ProviderCapabilities(
        supportsNativeLive = true,
        supportsStreamingStt = false,
        supportsBatchStt = true,
        supportsAiBrain = true,
        supportsTts = true,
        supportsIncrementalTtsStream = true
    )
)
