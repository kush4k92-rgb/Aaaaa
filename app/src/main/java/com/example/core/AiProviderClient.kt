package com.example.core

import com.example.data.db.ChatMessageEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.RouterMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class VendorPreset(
    val vendor: String,
    val baseUrl: String,
    val protocol: String, // "gemini", "openai_compat", "anthropic"
    val defaultModel: String,
    val keyHint: String
)

object ProviderPresets {
    val directVendors = listOf(
        VendorPreset("Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini", "gemini-2.5-flash", "Google AI Studio Key"),
        VendorPreset("OpenAI", "https://api.openai.com/v1", "openai_compat", "gpt-4o-mini", "sk-..."),
        VendorPreset("Claude", "https://api.anthropic.com/v1", "anthropic", "claude-3-5-sonnet-latest", "sk-ant-..."),
        VendorPreset("Grok", "https://api.x.ai/v1", "openai_compat", "grok-2-latest", "xai-..."),
        VendorPreset("DeepSeek", "https://api.deepseek.com/v1", "openai_compat", "deepseek-chat", "sk-..."),
        VendorPreset("OpenRouter", "https://openrouter.ai/api/v1", "openai_compat", "meta-llama/llama-3.3-70b-instruct:free", "sk-or-...")
    )

    fun byVendor(name: String): VendorPreset = directVendors.firstOrNull { it.vendor.equals(name, ignoreCase = true) } ?: directVendors.first()
}

data class ToolCallFragment(
    val id: String,
    val name: String,
    val argumentsJson: String
)

data class ApiCallResult(
    val ok: Boolean,
    val text: String,
    val partialText: String = "",
    val modelUsed: String = "",
    val error: String = "",
    val toolCalls: List<ToolCallFragment> = emptyList(),
    val finishReason: String = "",
    val wasTruncated: Boolean = false
)

data class ModelDiscoveryResult(
    val ok: Boolean,
    val models: List<String>,
    val message: String,
    val cancelledAsStale: Boolean = false
)

data class VerifiedSlotResult(
    val modelId: String,
    val verified: Boolean,
    val isFree: Boolean,
    val detail: String
)

data class ModelSlotClassification(
    val chatCandidates: List<String>,
    val voiceCandidates: List<String>,
    val imageCandidates: List<String>,
    val videoCandidates: List<String>
)

data class AutoVerifyReport(
    val ok: Boolean,
    val message: String,
    val discoveredModels: List<String>,
    val chat: VerifiedSlotResult,
    val voice: VerifiedSlotResult,
    val image: VerifiedSlotResult,
    val video: VerifiedSlotResult
)

/**
 * Direct & Custom API HTTP client using ONLY user-configured API keys from KeystoreVault.
 * - Paginated model discovery with monotonic request-epoch cancellation for stale responses.
 * - Strictly enforces Free Models Only and Local Only policies.
 * - Supports SSE streaming, tool-call chunk assembly, uncapped output tokens by default (except provider-required limits), finishReason truncation detection,
 *   and real multimodal base64 image payloads for Gemini, OpenAI-compatible, and Anthropic APIs.
 */
class AiProviderClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val discoveryEpoch = AtomicLong(0L)
    @Volatile
    private var activeDiscoveryJob: Job? = null

    fun cancelStaleDiscovery() {
        discoveryEpoch.incrementAndGet()
        activeDiscoveryJob?.cancel()
    }

    fun validateRoutingPolicy(
        provider: ProviderProfileEntity,
        freeModelsOnly: Boolean,
        localOnly: Boolean
    ): String? {
        if (localOnly && !isLoopbackBaseUrl(provider.baseUrl)) {
            return "Blocked by Local Only mode: external endpoint \"${provider.baseUrl}\" is disallowed. Only local loopback or offline tools may run."
        }
        if (freeModelsOnly && !isKnownFreeModel(provider)) {
            return "Blocked by Free Models Only policy: \"${provider.modelId}\" is paid or unknown-cost. No silent paid fallback is permitted."
        }
        return null
    }

    internal fun isLoopbackBaseUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http://127.0.0.1") ||
            lower.startsWith("http://localhost") ||
            lower.startsWith("http://10.0.2.2")
    }

    private fun isKnownFreeModel(provider: ProviderProfileEntity): Boolean {
        val id = provider.modelId.lowercase()
        return provider.isFreeModel ||
            id.contains(":free") ||
            isLoopbackBaseUrl(provider.baseUrl)
    }

    internal fun resolveProtocolForBaseUrl(baseUrl: String, requestedProtocol: String): String {
        val lower = baseUrl.trim().lowercase()
        return when {
            lower.contains("generativelanguage.googleapis.com") -> "gemini"
            lower.contains("api.anthropic.com") -> "anthropic"
            lower.contains("api.openai.com") ||
                lower.contains("api.x.ai") ||
                lower.contains("api.deepseek.com") ||
                lower.contains("openrouter.ai") ||
                lower.contains("api.groq.com") -> "openai_compat"
            else -> requestedProtocol.ifBlank { "openai_compat" }
        }
    }

    internal fun normalizeBaseUrlForProtocol(raw: String, protocol: String): String {
        var clean = normalizeBaseUrl(raw)
        if (protocol == "gemini" &&
            clean.lowercase().contains("generativelanguage.googleapis.com") &&
            !clean.lowercase().endsWith("/v1beta") &&
            !clean.lowercase().endsWith("/v1")
        ) {
            clean = "$clean/v1beta"
        }
        return clean
    }

    suspend fun discoverModels(
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        localOnly: Boolean = false
    ): ModelDiscoveryResult = withContext(Dispatchers.IO) {
        val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
        val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanKey = apiKey.orEmpty().trim()
        if (localOnly && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext ModelDiscoveryResult(false, emptyList(), "Blocked by Local Only mode.")
        }
        if (cleanKey.isBlank() && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext ModelDiscoveryResult(false, emptyList(), "Enter an API key to fetch models.")
        }
        val myEpoch = discoveryEpoch.incrementAndGet()
        activeDiscoveryJob = currentCoroutineContext()[Job]

        runCatching {
            val collected = linkedSetOf<String>()
            var pageToken: String? = null
            var pages = 0

            do {
                currentCoroutineContext().ensureActive()
                if (discoveryEpoch.get() != myEpoch) {
                    return@withContext ModelDiscoveryResult(false, emptyList(), "Cancelled stale model discovery.", cancelledAsStale = true)
                }

                val request = when (effectiveProtocol) {
                    "gemini" -> {
                        val qp = buildString {
                            append("key=").append(cleanKey)
                            append("&pageSize=100")
                            if (!pageToken.isNullOrBlank()) append("&pageToken=").append(pageToken)
                        }
                        Request.Builder().url("$cleanBase/models?$qp").get().build()
                    }
                    "anthropic" -> {
                        val suffix = if (!pageToken.isNullOrBlank()) "?after_id=$pageToken" else ""
                        Request.Builder()
                            .url("$cleanBase/models$suffix")
                            .addHeader("x-api-key", cleanKey)
                            .addHeader("anthropic-version", "2023-06-01")
                            .get()
                            .build()
                    }
                    else -> {
                        Request.Builder()
                            .url("$cleanBase/models")
                            .apply { if (cleanKey.isNotBlank()) addHeader("Authorization", "Bearer $cleanKey") }
                            .get()
                            .build()
                    }
                }

                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (discoveryEpoch.get() != myEpoch) {
                        return@withContext ModelDiscoveryResult(false, emptyList(), "Discarded stale discovery response.", cancelledAsStale = true)
                    }
                    if (!resp.isSuccessful) {
                        return@withContext ModelDiscoveryResult(false, emptyList(), formatHttpError(resp.code, body))
                    }
                    val root = JSONObject(body)
                    when (effectiveProtocol) {
                        "gemini" -> {
                            val arr = root.optJSONArray("models") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val name = arr.getJSONObject(i).optString("name").removePrefix("models/")
                                if (name.isNotBlank()) collected.add(name)
                            }
                            pageToken = root.optString("nextPageToken").ifBlank { null }
                        }
                        "anthropic" -> {
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.getJSONObject(i).optString("id")
                                if (id.isNotBlank()) collected.add(id)
                            }
                            val hasMore = root.optBoolean("has_more", false)
                            pageToken = if (hasMore) root.optString("last_id").ifBlank { null } else null
                        }
                        else -> {
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.getJSONObject(i).optString("id")
                                if (id.isNotBlank()) collected.add(id)
                            }
                            pageToken = null
                        }
                    }
                }
                pages++
            } while (!pageToken.isNullOrBlank() && pages < 4)

            if (discoveryEpoch.get() != myEpoch) {
                return@withContext ModelDiscoveryResult(false, emptyList(), "Discarded stale discovery response.", cancelledAsStale = true)
            }
            ModelDiscoveryResult(
                ok = collected.isNotEmpty(),
                models = collected.sorted().take(150),
                message = if (collected.isNotEmpty()) "Discovered ${collected.size} models." else "Connected, no model list returned."
            )
        }.getOrElse { e ->
            if (e is CancellationException) {
                ModelDiscoveryResult(false, emptyList(), "Model discovery cancelled.", cancelledAsStale = true)
            } else {
                ModelDiscoveryResult(false, emptyList(), e.localizedMessage ?: "Network error during discovery.")
            }
        }
    }

    internal fun isFreeCandidate(modelId: String, baseUrl: String = ""): Boolean {
        val id = modelId.lowercase()
        return id.contains(":free") ||
            id.contains("gemini-2.5-flash") ||
            id.contains("gemini-2.0-flash") ||
            id.contains("gemini-1.5-flash") ||
            id.contains("flash-lite") ||
            id.contains("free") ||
            isLoopbackBaseUrl(baseUrl)
    }

    internal fun isLiveVoiceCandidate(modelId: String): Boolean {
        val l = modelId.lowercase()
        if (l.contains("tts") || l.contains("whisper") || l.contains("embed")) return false
        return l.contains("native-audio") || l.contains("live") || l.contains("realtime")
    }

    internal fun isTtsCandidate(modelId: String): Boolean {
        val l = modelId.lowercase()
        return l.contains("tts") || l.contains("speech")
    }

    internal fun isVoiceCandidate(modelId: String): Boolean =
        isLiveVoiceCandidate(modelId) || isTtsCandidate(modelId)

    internal fun isImageCandidate(modelId: String): Boolean {
        val l = modelId.lowercase()
        if (l.contains("flash-lite") || l.contains("embed") || l.contains("aqa") ||
            l.contains("tts") || l.contains("audio") || l.contains("veo") || l.contains("video")
        ) return false
        return l.contains("imagen") || l.contains("image-generation") || l.contains("gpt-image") ||
            (l.contains("image") && !l.contains("vision")) || l.contains("flux") || l.contains("dall-e") ||
            l.contains("sdxl") || l.contains("stable-diffusion")
    }

    internal fun isVideoCandidate(modelId: String): Boolean {
        val l = modelId.lowercase()
        if (l.contains("flash-lite") || l.contains("flash") && !l.contains("video") ||
            l.contains("embed") || l.contains("tts") || l.contains("audio") ||
            l.contains("imagen") || l.contains("text-")
        ) return false
        return l.contains("veo") || l.contains("video") || l.contains("sora") ||
            l.contains("runway") || l.contains("kling") || l.contains("wan")
    }

    internal fun isChatCandidate(modelId: String): Boolean {
        val l = modelId.lowercase()
        val excludedTokens = listOf(
            "native-audio", "live", "audio", "tts", "realtime", "speech", "whisper",
            "imagen", "image-generation", "gpt-image", "flux", "dall-e", "sdxl", "stable-diffusion",
            "veo", "video", "sora", "runway", "kling", "wan",
            "embedding", "embed", "aqa", "moderation", "robotics", "computer-use"
        )
        if (excludedTokens.any { l.contains(it) }) return false
        if (l.contains("image") && !l.contains("vision")) return false
        return l.isNotBlank()
    }

    internal fun classifyModels(
        models: List<String>,
        protocol: String,
        baseUrl: String = ""
    ): ModelSlotClassification {
        val normalized = models.map { normalizeModelId(it, protocol) }.filter { it.isNotBlank() }.distinct()

        fun chatPreferenceScore(id: String): Int {
            val l = id.lowercase()
            return when {
                l == "gemini-2.5-flash" -> 100
                l == "gemini-2.0-flash" -> 95
                l.startsWith("gemini-2.5-flash") -> 90
                l.startsWith("gemini-2.0-flash") -> 85
                l.startsWith("gemini-3") && l.contains("flash") -> 82
                l.contains("flash-lite") -> 80
                l.contains("flash") -> 75
                l.contains("gpt-4o-mini") -> 75
                l.contains("llama-3.3") -> 70
                l.contains(":free") -> 65
                l.contains("pro") || l.contains("sonnet") || l.contains("gpt-4o") -> 50
                else -> 20
            }
        }

        fun voicePreferenceScore(id: String): Int {
            val l = id.lowercase()
            return when {
                l.contains("gemini-2.5-flash-native-audio-latest") -> 100
                l.contains("native-audio") -> 95
                l.contains("gemini-2.0-flash-live") -> 92
                l.contains("live") -> 90
                l.contains("realtime") -> 88
                l.contains("tts") -> 80
                l.contains("audio") -> 65
                else -> 30
            }
        }

        val chat = normalized
            .filter { isChatCandidate(it) }
            .sortedWith(
                compareByDescending<String> { isFreeCandidate(it, baseUrl) }
                    .thenByDescending { chatPreferenceScore(it) }
                    .thenBy { it }
            )

        val liveVoice = normalized
            .filter { isLiveVoiceCandidate(it) }
            .sortedWith(
                compareByDescending<String> { isFreeCandidate(it, baseUrl) }
                    .thenByDescending { voicePreferenceScore(it) }
                    .thenBy { it }
            )

        val image = normalized
            .filter { isImageCandidate(it) }
            .sortedWith(
                compareByDescending<String> { isFreeCandidate(it, baseUrl) }
                    .thenByDescending { it.lowercase().contains("imagen") || it.lowercase().contains("image-generation") }
                    .thenBy { it }
            )

        val video = normalized
            .filter { isVideoCandidate(it) }
            .sortedWith(
                compareByDescending<String> { isFreeCandidate(it, baseUrl) }
                    .thenByDescending { it.lowercase().contains("veo") }
                    .thenBy { it }
            )

        return ModelSlotClassification(
            chatCandidates = chat,
            // Strictly Live Audio bidirectional models (never assign TTS-only models to Live Voice slot)
            voiceCandidates = liveVoice.ifEmpty {
                when (protocol) {
                    "gemini" -> listOf("gemini-2.5-flash-native-audio-latest", "gemini-2.0-flash-live-001")
                    "openai_compat" -> listOf("gpt-4o-realtime-preview")
                    else -> emptyList()
                }
            },
            imageCandidates = image,
            videoCandidates = video
        )
    }

    /**
     * Automatically discovers models on API key save, ranks FREE models first per capability slot,
     * and runs lightweight live HTTP probes on top candidates so only verified working models are auto-selected.
     */
    suspend fun autoDiscoverAndVerifyModels(
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        fallbackChatModel: String,
        localOnly: Boolean = false,
        onProgress: ((String) -> Unit)? = null
    ): AutoVerifyReport = withContext(Dispatchers.IO) {
        val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
        val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanKey = apiKey.orEmpty().trim()
        if (localOnly && !isLoopbackBaseUrl(cleanBase)) {
            val blocked = VerifiedSlotResult("", false, false, "Blocked by Local Only mode")
            return@withContext AutoVerifyReport(false, "Blocked by Local Only mode.", emptyList(), blocked, blocked, blocked, blocked)
        }
        if (cleanKey.isBlank() && !isLoopbackBaseUrl(cleanBase)) {
            val missing = VerifiedSlotResult("", false, false, "API key required")
            return@withContext AutoVerifyReport(false, "API key required to fetch and verify models.", emptyList(), missing, missing, missing, missing)
        }
        onProgress?.invoke("Discovering live models...")
        val disc = discoverModels(cleanBase, effectiveProtocol, cleanKey, localOnly)
        if (!disc.ok && disc.models.isEmpty() && cleanKey.isNotBlank()) {
            val err = disc.message.ifBlank { "Model discovery failed." }
            val failSlot = VerifiedSlotResult("", false, false, err)
            return@withContext AutoVerifyReport(false, err, emptyList(), failSlot, failSlot, failSlot, failSlot)
        }
        val discovered = if (disc.ok) disc.models else listOfNotNull(fallbackChatModel.takeIf { it.isNotBlank() })
        val classified = classifyModels(discovered, effectiveProtocol, cleanBase)

        val probeClient = client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        // 1. Verify Chat slot (strictly text/chat candidates; send ping maxOutputTokens=5 requiring HTTP 200)
        onProgress?.invoke("Verifying Chat / Vision model...")
        val safeFallbackChat = fallbackChatModel.takeIf { it.isNotBlank() && isChatCandidate(it) }
        val defaultGeminiChat = if (effectiveProtocol == "gemini") listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash") else emptyList()
        val chatCandidates = (listOfNotNull(safeFallbackChat) + classified.chatCandidates + defaultGeminiChat)
            .map { normalizeModelId(it, effectiveProtocol) }
            .filter { isChatCandidate(it) }
            .distinct()
            .take(6)
        var chatResult = VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "No supported model on this API key"
        )
        for (cand in chatCandidates) {
            if (probeChatModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey)) {
                val free = isFreeCandidate(cand, cleanBase)
                chatResult = VerifiedSlotResult(cand, true, free, if (free) "Verified Free" else "Verified")
                break
            }
        }

        // 2. Verify Live Voice slot (strictly bidirectional Live Audio models via real WS/API handshake; NEVER TTS-only)
        onProgress?.invoke("Verifying bidirectional Live Voice model...")
        val voiceCandidates = classified.voiceCandidates
            .filter { isLiveVoiceCandidate(it) }
            .distinct()
            .take(5)
        var voiceResult = VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "No Live Voice model verified"
        )
        for (cand in voiceCandidates) {
            if (probeVoiceModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey)) {
                val free = isFreeCandidate(cand, cleanBase)
                voiceResult = VerifiedSlotResult(cand, true, free, if (free) "Verified Live Free" else "Verified Live")
                break
            }
        }

        // 3. Verify Image slot (real HTTP 200 capability probe; never save unverified IDs)
        onProgress?.invoke("Verifying Image model...")
        val imageCandidates = classified.imageCandidates
            .filter { isImageCandidate(it) }
            .distinct()
            .take(4)
        var imageResult = VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "No supported model on this API key"
        )
        for (cand in imageCandidates) {
            if (probeImageModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey)) {
                val free = isFreeCandidate(cand, cleanBase)
                imageResult = VerifiedSlotResult(cand, true, free, if (free) "Verified Free" else "Verified")
                break
            }
        }

        // 4. Verify Video slot (real HTTP 200 capability probe; never save unverified IDs)
        onProgress?.invoke("Verifying Video model...")
        val videoCandidates = classified.videoCandidates
            .filter { isVideoCandidate(it) }
            .distinct()
            .take(4)
        var videoResult = VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "No supported model on this API key"
        )
        for (cand in videoCandidates) {
            if (probeVideoModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey)) {
                val free = isFreeCandidate(cand, cleanBase)
                videoResult = VerifiedSlotResult(cand, true, free, if (free) "Verified Free" else "Verified")
                break
            }
        }

        val summary = buildString {
            append("Chat: ${chatResult.modelId.ifBlank { "none" }} (${chatResult.detail})")
            append(" • Voice: ${voiceResult.modelId.ifBlank { "none" }} (${voiceResult.detail})")
            append(" • Image: ${if (imageResult.verified) "Verified" else "Unavailable"}")
            append(" • Video: ${if (videoResult.verified) "Verified" else "Unavailable"}")
            if (disc.ok) append(" • ${disc.models.size} models")
        }
        onProgress?.invoke(summary)
        AutoVerifyReport(
            ok = chatResult.verified || voiceResult.verified || imageResult.verified || videoResult.verified,
            message = summary,
            discoveredModels = discovered,
            chat = chatResult,
            voice = voiceResult,
            image = imageResult,
            video = videoResult
        )
    }

    private fun probeImageModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): Boolean {
        if (!isImageCandidate(modelId)) return false
        return if (protocol == "gemini") {
            probeModelAccessMetadata(
                http = http,
                base = base,
                protocol = protocol,
                modelId = modelId,
                apiKey = apiKey,
                requireNotEmbedOnly = true,
                requiredAnyGeminiMethod = setOf("predict", "generateimage")
            )
        } else {
            probeModelAccessMetadata(http, base, protocol, modelId, apiKey, requireNotEmbedOnly = true)
        }
    }

    private fun probeVideoModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): Boolean {
        if (!isVideoCandidate(modelId)) return false
        return if (protocol == "gemini") {
            probeModelAccessMetadata(
                http = http,
                base = base,
                protocol = protocol,
                modelId = modelId,
                apiKey = apiKey,
                requireNotEmbedOnly = true,
                requiredAnyGeminiMethod = setOf("predictlongrunning", "generatevideo")
            )
        } else {
            probeModelAccessMetadata(http, base, protocol, modelId, apiKey, requireNotEmbedOnly = true)
        }
    }

    private fun probeModelAccessMetadata(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        requireNotEmbedOnly: Boolean = false,
        requiredAnyGeminiMethod: Set<String>? = null
    ): Boolean = runCatching {
        val cleanModel = normalizeModelId(modelId, protocol)
        val cleanKey = apiKey.orEmpty().trim()
        val req = when (protocol) {
            "gemini" -> Request.Builder()
                .url("$base/models/$cleanModel?key=$cleanKey")
                .get()
                .build()
            "anthropic" -> Request.Builder()
                .url("$base/models/$cleanModel")
                .addHeader("x-api-key", cleanKey)
                .addHeader("anthropic-version", "2023-06-01")
                .get()
                .build()
            else -> Request.Builder()
                .url("$base/models/$cleanModel")
                .apply { if (cleanKey.isNotBlank()) addHeader("Authorization", "Bearer $cleanKey") }
                .get()
                .build()
        }
        http.newCall(req).execute().use { resp ->
            if (resp.code != 200) return@use false
            if (protocol == "gemini" && (requireNotEmbedOnly || requiredAnyGeminiMethod != null)) {
                val body = resp.body?.string().orEmpty()
                if (body.isNotBlank()) {
                    val methods = runCatching {
                        val arr = JSONObject(body).optJSONArray("supportedGenerationMethods")
                        buildSet {
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    add(arr.optString(i).lowercase())
                                }
                            }
                        }
                    }.getOrDefault(emptySet())
                    if (requireNotEmbedOnly && methods.isNotEmpty() && methods.all { it.contains("embed") }) {
                        return@use false
                    }
                    if (requiredAnyGeminiMethod != null && methods.isNotEmpty() &&
                        methods.none { m -> requiredAnyGeminiMethod.any { m.contains(it) } }
                    ) {
                        return@use false
                    }
                }
            }
            true
        }
    }.getOrDefault(false)

    private fun probeChatModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): Boolean = runCatching {
        val cleanModel = normalizeModelId(modelId, protocol)
        val req = when (protocol) {
            "gemini" -> {
                val body = JSONObject()
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "ping")))))
                    .put("generationConfig", JSONObject().put("maxOutputTokens", 5))
                Request.Builder().url("$base/models/$cleanModel:generateContent?key=${apiKey.orEmpty()}")
                    .post(body.toString().toRequestBody(jsonMedia)).build()
            }
            "anthropic" -> {
                val body = JSONObject()
                    .put("model", cleanModel)
                    .put("max_tokens", 5)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
                Request.Builder().url("$base/messages")
                    .addHeader("x-api-key", apiKey.orEmpty())
                    .addHeader("anthropic-version", "2023-06-01")
                    .post(body.toString().toRequestBody(jsonMedia)).build()
            }
            else -> {
                val body = JSONObject()
                    .put("model", cleanModel)
                    .put("max_tokens", 5)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
                Request.Builder().url("$base/chat/completions")
                    .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
                    .post(body.toString().toRequestBody(jsonMedia)).build()
            }
        }
        http.newCall(req).execute().use { it.code == 200 }
    }.getOrDefault(false)

    private fun probeVoiceModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): Boolean = runCatching {
        val cleanModel = normalizeModelId(modelId, protocol)
        if (!isLiveVoiceCandidate(cleanModel)) return@runCatching false
        when (protocol) {
            "gemini" -> probeGeminiLiveWebSocketHandshake(http, cleanModel, apiKey.orEmpty())
            "openai_compat" -> probeModelAccessMetadata(http, base, protocol, cleanModel, apiKey)
            else -> false
        }
    }.getOrDefault(false)

    /**
     * Real bidirectional Gemini Live WebSocket handshake probe.
     * Returns true ONLY if the server replies with `setupComplete` within 6 seconds.
     */
    private fun probeGeminiLiveWebSocketHandshake(
        http: OkHttpClient,
        modelId: String,
        apiKey: String
    ): Boolean {
        if (apiKey.isBlank()) return false
        val fullModel = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val latch = CountDownLatch(1)
        val verified = AtomicBoolean(false)
        val wsClient = http.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder().url(url).build()
        val ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", fullModel)
                        .put(
                            "generationConfig",
                            JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                        )
                )
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root != null && root.has("setupComplete")) {
                    verified.set(true)
                    latch.countDown()
                    webSocket.close(1000, "Probe complete")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }
        })
        return try {
            latch.await(6, TimeUnit.SECONDS)
            verified.get()
        } finally {
            runCatching { ws.close(1000, "Probe done") }
        }
    }

    internal fun normalizeBaseUrl(raw: String): String {
        return raw.trim()
            .trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/messages")
            .removeSuffix("/models")
            .removeSuffix("/images/generations")
            .removeSuffix("/audio/speech")
            .removeSuffix("/audio/transcriptions")
            .trimEnd('/')
    }

    /**
     * Strips duplicate leading "models/" prefixes so Gemini endpoints never hit /models/models/... 404.
     */
    internal fun normalizeModelId(raw: String, protocol: String = "gemini"): String {
        var clean = raw.trim().trimStart('/')
        if (protocol.equals("gemini", ignoreCase = true)) {
            while (clean.startsWith("models/", ignoreCase = true)) {
                clean = clean.substringAfter("/").trimStart('/')
            }
        }
        return clean
    }

    suspend fun testConnection(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        localOnly: Boolean = false
    ): ApiCallResult {
        val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
        val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        if (localOnly && !isLoopbackBaseUrl(cleanBase)) {
            return ApiCallResult(
                ok = false,
                text = "",
                modelUsed = modelId,
                error = "Blocked by Local Only mode: external endpoint \"$cleanBase\" is disallowed."
            )
        }
        val dummyMsg = listOf(
            ChatMessageEntity(id = "ping", threadId = "ping", role = "user", content = "Reply with OK only.")
        )
        return generateReply(
            baseUrl = cleanBase,
            protocol = effectiveProtocol,
            modelId = modelId,
            apiKey = apiKey?.trim(),
            systemPrompt = "You are a connectivity test. Reply with OK.",
            history = dummyMsg,
            routerMode = RouterMode.FAST,
            maxTokens = 16,
            imageBase64 = null,
            imageMimeType = "image/jpeg",
            onPartialChunk = null
        )
    }

    suspend fun chat(
        provider: ProviderProfileEntity,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        routerMode: RouterMode,
        freeModelsOnly: Boolean,
        localOnly: Boolean = false,
        maxTokensOverride: Int? = null,
        temperatureOverride: Double? = null,
        includeFormatInstruction: Boolean = true,
        imageBase64: String? = null,
        imageMimeType: String = "image/jpeg",
        onPartialChunk: ((String) -> Unit)? = null
    ): ApiCallResult {
        val policyError = validateRoutingPolicy(provider, freeModelsOnly, localOnly)
        if (policyError != null) {
            return ApiCallResult(ok = false, text = "", modelUsed = provider.modelId, error = policyError)
        }
        return generateReply(
            baseUrl = provider.baseUrl,
            protocol = provider.protocol,
            modelId = provider.modelId,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            history = history,
            routerMode = routerMode,
            maxTokens = maxTokensOverride,
            temperatureOverride = temperatureOverride,
            includeFormatInstruction = includeFormatInstruction,
            imageBase64 = imageBase64,
            imageMimeType = imageMimeType,
            onPartialChunk = onPartialChunk
        )
    }

    /**
     * Fast human-like multilingual AI Intent Classifier (temperature 0.1) for Hindi, Devanagari,
     * Hinglish, Bhojpuri, English, pronouns ("uski", "wahan", "ye wala"), and typos ("torn on", "wathapp").
     */
    suspend fun extractIntentJson(
        provider: ProviderProfileEntity,
        apiKey: String?,
        userInput: String,
        accessibilityEnabled: Boolean,
        freeModelsOnly: Boolean,
        localOnly: Boolean,
        installedAppsSummary: String = "",
        availableToolsSummary: String = ""
    ): JSONObject? {
        val sys = """
You are a seasoned 25-year experienced multilingual human AI assistant classifying user commands for an Android agent.
Understand Hindi, Devanagari, Hinglish, Bhojpuri, English, mixed grammar, pronouns ("uski", "wahan", "ye wala", "usko"), and speech typos ("torn on" -> "turn on", "wathapp" -> "WhatsApp", "downlod" -> "download", "per jao" -> "go to").
Strip filler particles (ko, se, pe, par, per, mein, karke, kar do, karo, bhejo, bhej do, wala, uski, uske, wahan, जरा, को, करके).
Return ONLY one compact JSON object with NO markdown fences and NO extra text:
1) Sending a message in an app:
   {"intent":"app_automation","app":"WhatsApp","goal":"send_message","contact":"Vinay","message":"hello"}
2) ANY in-app navigation, tapping, scrolling, profile, settings, account, like, comment, download, install, upload, copy, or multi-step UI goal:
   {"intent":"app_automation","app":"YouTube","goal":"open profile"}
   (NEVER classify "YouTube open karke uski profile per jao" as youtube_search or open_app!)
3) Explicit YouTube video/song search or playback ONLY when the user wants to watch/play/search content:
   {"intent":"youtube_search","query":"lo-fi study music"}
4) Explicit web search:
   {"intent":"web_search","query":"weather in Delhi"}
5) Calling someone:
   {"intent":"call_contact","contact":"Vinay"}
6) Simple app launch ONLY with no further action:
   {"intent":"open_app","app":"YouTube"}
7) Pure question, explanation, advice, or casual conversation:
   {"intent":"chat"}
Live device state:
- accessibilityEnabled=$accessibilityEnabled
${if (installedAppsSummary.isNotBlank()) "- installedApps=[$installedAppsSummary]\n" else ""}${if (availableToolsSummary.isNotBlank()) "- availableTools=[$availableToolsSummary]\n" else ""}
""".trimIndent()
        val res = chat(
            provider = provider,
            apiKey = apiKey,
            systemPrompt = sys,
            history = listOf(ChatMessageEntity("intent", "intent", "user", userInput)),
            routerMode = RouterMode.FAST,
            freeModelsOnly = freeModelsOnly,
            localOnly = localOnly,
            maxTokensOverride = 512,
            temperatureOverride = 0.1,
            includeFormatInstruction = false
        )
        if (!res.ok) return null
        return parseFirstJsonObject(res.text)
    }

    internal fun parseFirstJsonObject(raw: String): JSONObject? {
        val trimmed = raw.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrNull()
    }

    private suspend fun generateReply(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        routerMode: RouterMode,
        maxTokens: Int?,
        temperatureOverride: Double? = null,
        includeFormatInstruction: Boolean = true,
        imageBase64: String?,
        imageMimeType: String,
        onPartialChunk: ((String) -> Unit)?
    ): ApiCallResult = withContext(Dispatchers.IO) {
        val accumulated = StringBuilder()
        val toolFragments = linkedMapOf<String, StringBuilder>()
        val toolNames = linkedMapOf<String, String>()
        var finishReason = ""

        runCatching {
            val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
            val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
            val cleanModel = normalizeModelId(modelId, effectiveProtocol)
            val cleanKey = apiKey?.trim()
            val effectiveSystem = buildString {
                if (systemPrompt.isNotBlank()) {
                    append(systemPrompt.trim())
                    if (includeFormatInstruction) append("\n\n")
                }
                if (includeFormatInstruction) {
                    append(ADAPTIVE_FORMAT_INSTRUCTION)
                }
            }
            val temperature = temperatureOverride ?: when (routerMode) {
                RouterMode.FAST -> 0.4
                RouterMode.DEEP_THINKING -> 0.25
                RouterMode.VIP -> 0.55
                RouterMode.AUTO -> 0.45
            }
            val useStream = onPartialChunk != null && effectiveProtocol == "openai_compat"

            val request = when (effectiveProtocol) {
                "gemini" -> buildGeminiRequest(
                    cleanBase, cleanModel, cleanKey.orEmpty(), effectiveSystem, history, temperature, maxTokens, imageBase64, imageMimeType
                )
                "anthropic" -> buildAnthropicRequest(
                    cleanBase, cleanModel, cleanKey.orEmpty(), effectiveSystem, history, maxTokens, imageBase64, imageMimeType
                )
                else -> buildOpenAiRequest(
                    cleanBase, cleanModel, cleanKey, effectiveSystem, history, temperature, maxTokens, stream = useStream, imageBase64, imageMimeType
                )
            }

            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    return@withContext ApiCallResult(
                        ok = false,
                        text = "",
                        partialText = accumulated.toString(),
                        modelUsed = modelId,
                        error = formatHttpError(resp.code, errBody)
                    )
                }

                if (useStream) {
                    val stream = resp.body?.byteStream()
                        ?: return@withContext ApiCallResult(false, "", "", modelId, "Empty stream body.")
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val trimmed = line.orEmpty().trim()
                            if (!trimmed.startsWith("data:")) continue
                            val dataStr = trimmed.removePrefix("data:").trim()
                            if (dataStr == "[DONE]" || dataStr.isEmpty()) break
                            val chunk = runCatching { JSONObject(dataStr) }.getOrNull() ?: continue
                            val choice = chunk.optJSONArray("choices")?.optJSONObject(0)
                            val fr = choice?.optString("finish_reason").orEmpty()
                            if (fr.isNotBlank() && fr != "null") finishReason = fr

                            val delta = choice?.optJSONObject("delta")
                            val contentDelta = delta?.optString("content").orEmpty()
                            if (contentDelta.isNotEmpty()) {
                                accumulated.append(contentDelta)
                                onPartialChunk.invoke(accumulated.toString())
                            }
                            val tcArr = delta?.optJSONArray("tool_calls")
                            if (tcArr != null) {
                                for (i in 0 until tcArr.length()) {
                                    val tc = tcArr.optJSONObject(i) ?: continue
                                    val id = tc.optString("id").ifBlank { "idx_${tc.optInt("index", i)}" }
                                    val fn = tc.optJSONObject("function")
                                    val name = fn?.optString("name").orEmpty()
                                    val argsPart = fn?.optString("arguments").orEmpty()
                                    if (name.isNotBlank()) toolNames[id] = name
                                    val sb = toolFragments.getOrPut(id) { StringBuilder() }
                                    sb.append(argsPart)
                                }
                            }
                        }
                    }
                    val calls = toolFragments.map { (id, args) ->
                        ToolCallFragment(id, toolNames[id].orEmpty(), args.toString())
                    }
                    val finalText = accumulated.toString().trim()
                    val truncated = isTruncatedFinishReason(finishReason)
                    if (finalText.isBlank() && calls.isEmpty()) {
                        ApiCallResult(false, "", accumulated.toString(), modelId, "Provider returned an empty stream.")
                    } else {
                        ApiCallResult(
                            ok = true,
                            text = finalText,
                            partialText = finalText,
                            modelUsed = modelId,
                            toolCalls = calls,
                            finishReason = finishReason,
                            wasTruncated = truncated
                        )
                    }
                } else {
                    val raw = resp.body?.string().orEmpty()
                    val (parsed, fr) = when (protocol) {
                        "gemini" -> parseGemini(raw)
                        "anthropic" -> parseAnthropic(raw)
                        else -> parseOpenAi(raw)
                    }
                    if (parsed.isBlank()) {
                        ApiCallResult(false, "", "", modelId, "Provider returned an empty response.")
                    } else {
                        val cleaned = parsed.trim()
                        ApiCallResult(
                            ok = true,
                            text = cleaned,
                            partialText = cleaned,
                            modelUsed = modelId,
                            finishReason = fr,
                            wasTruncated = isTruncatedFinishReason(fr)
                        )
                    }
                }
            }
        }.getOrElse { e ->
            val partial = accumulated.toString().trim()
            val errMsg = when (e) {
                is SocketTimeoutException -> "Request timed out.${if (partial.isNotEmpty()) " Partial output preserved." else ""}"
                is CancellationException -> "Generation cancelled.${if (partial.isNotEmpty()) " Partial output preserved." else ""}"
                else -> "${e.localizedMessage ?: "Network disconnect"}${if (partial.isNotEmpty()) " (partial output preserved)" else ""}"
            }
            ApiCallResult(false, partial, partial, modelId, errMsg)
        }
    }

    internal fun isTruncatedFinishReason(reason: String): Boolean {
        val norm = reason.trim().uppercase()
        return norm == "MAX_TOKENS" || norm == "LENGTH"
    }

    private fun formatHttpError(code: Int, body: String): String {
        val hint = when (code) {
            401 -> "Unauthorized (check API key)"
            403 -> "Forbidden (key permissions or region)"
            404 -> "Model or endpoint not found (404)"
            429 -> "Rate limited (429 — try again shortly)"
            else -> "HTTP $code"
        }
        return "$hint: ${body.take(240)}"
    }

    internal fun buildGeminiRequest(
        base: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        temperature: Double,
        maxTokens: Int?,
        imageBase64: String?,
        imageMimeType: String
    ): Request {
        val trimmedHistory = history.takeLast(14)
        val contents = JSONArray()
        trimmedHistory.forEachIndexed { idx, m ->
            val role = if (m.role == "assistant") "model" else "user"
            val parts = JSONArray().put(JSONObject().put("text", m.content))
            if (!imageBase64.isNullOrBlank() && idx == trimmedHistory.lastIndex && role == "user") {
                parts.put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", imageMimeType)
                            .put("data", imageBase64)
                    )
                )
            }
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", parts)
            )
        }
        val genConfig = JSONObject().put("temperature", temperature)
        if (maxTokens != null) {
            genConfig.put("maxOutputTokens", maxTokens)
        }
        val bodyJson = JSONObject()
            .put("contents", contents)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            .put("generationConfig", genConfig)
        val url = "$base/models/$model:generateContent?key=$apiKey"
        return Request.Builder().url(url).post(bodyJson.toString().toRequestBody(jsonMedia)).build()
    }

    internal fun buildOpenAiRequest(
        base: String,
        model: String,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        temperature: Double,
        maxTokens: Int?,
        stream: Boolean,
        imageBase64: String?,
        imageMimeType: String
    ): Request {
        val trimmedHistory = history.takeLast(14)
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        trimmedHistory.forEachIndexed { idx, m ->
            val role = if (m.role == "assistant") "assistant" else "user"
            if (!imageBase64.isNullOrBlank() && idx == trimmedHistory.lastIndex && role == "user") {
                val contentArr = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", m.content))
                    .put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:$imageMimeType;base64,$imageBase64"))
                    )
                messages.put(JSONObject().put("role", role).put("content", contentArr))
            } else {
                messages.put(JSONObject().put("role", role).put("content", m.content))
            }
        }
        val bodyJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", temperature)
            .put("stream", stream)
        if (maxTokens != null) {
            bodyJson.put("max_tokens", maxTokens)
        }
        return Request.Builder()
            .url("$base/chat/completions")
            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()
    }

    private fun buildAnthropicRequest(
        base: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        maxTokens: Int?,
        imageBase64: String?,
        imageMimeType: String
    ): Request {
        val trimmedHistory = history.takeLast(14)
        val messages = JSONArray()
        trimmedHistory.forEachIndexed { idx, m ->
            val role = if (m.role == "assistant") "assistant" else "user"
            if (!imageBase64.isNullOrBlank() && idx == trimmedHistory.lastIndex && role == "user") {
                val contentArr = JSONArray()
                    .put(
                        JSONObject()
                            .put("type", "image")
                            .put(
                                "source",
                                JSONObject()
                                    .put("type", "base64")
                                    .put("media_type", imageMimeType)
                                    .put("data", imageBase64)
                            )
                    )
                    .put(JSONObject().put("type", "text").put("text", m.content))
                messages.put(JSONObject().put("role", role).put("content", contentArr))
            } else {
                messages.put(JSONObject().put("role", role).put("content", m.content))
            }
        }
        val bodyJson = JSONObject()
            .put("model", model)
            .put("system", systemPrompt)
            .put("max_tokens", maxTokens ?: ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS)
            .put("messages", messages)
        return Request.Builder()
            .url("$base/messages")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()
    }

    internal fun parseGemini(raw: String): Pair<String, String> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return "" to ""
        val candidate = root.optJSONArray("candidates")?.optJSONObject(0) ?: return "" to ""
        val finishReason = candidate.optString("finishReason").orEmpty()
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return "" to finishReason
        val text = buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        return text to finishReason
    }

    internal fun parseOpenAi(raw: String): Pair<String, String> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return "" to ""
        val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return "" to ""
        val finishReason = choice.optString("finish_reason").orEmpty()
        val text = choice.optJSONObject("message")?.optString("content").orEmpty()
        return text to finishReason
    }

    internal fun parseAnthropic(raw: String): Pair<String, String> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return "" to ""
        val stopReason = root.optString("stop_reason").orEmpty()
        val content = root.optJSONArray("content") ?: return "" to stopReason
        val text = buildString {
            for (i in 0 until content.length()) {
                append(content.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        return text to stopReason
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 16384
        const val ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS = 16384

        const val ADAPTIVE_FORMAT_INSTRUCTION = """
Formatting rules (adapt cleanly to the user's question):
- Simple factual questions: answer directly in 2-3 crisp lines.
- Step-by-step / how-to: numbered steps with **bold lead-ins**.
- Comparisons: compact Markdown table.
- Math / Science: clean step-by-step calculations using readable Unicode symbols (×, ÷, √, ², ³, π, →) and plain matrix rows instead of raw LaTeX like \mathbf or \begin{vmatrix}.
- Code: fenced code blocks with language tags.
- Always complete your answer fully without stopping mid-sentence.
"""

        fun normalizeModelIdStatic(raw: String, protocol: String = "gemini"): String {
            var clean = raw.trim().trimStart('/')
            if (protocol.equals("gemini", ignoreCase = true)) {
                while (clean.startsWith("models/", ignoreCase = true)) {
                    clean = clean.substringAfter("/").trimStart('/')
                }
            }
            return clean
        }
    }
}
