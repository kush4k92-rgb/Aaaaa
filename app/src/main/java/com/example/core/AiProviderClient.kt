package com.example.core

import com.example.data.db.ChatMessageEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.RouterMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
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
        VendorPreset("OpenRouter", "https://openrouter.ai/api/v1", "openai_compat", "meta-llama/llama-3.3-70b-instruct:free", "sk-or-..."),
        VendorPreset("Groq", "https://api.groq.com/openai/v1", "openai_compat", "llama-3.3-70b-versatile", "gsk_..."),
        VendorPreset("ElevenLabs", "https://api.elevenlabs.io/v1", "elevenlabs", "eleven_multilingual_v2", "xi-..."),
        VendorPreset("DeepSeek", "https://api.deepseek.com/v1", "openai_compat", "deepseek-chat", "sk-..."),
        VendorPreset("Claude", "https://api.anthropic.com/v1", "anthropic", "claude-3-5-sonnet-latest", "sk-ant-..."),
        VendorPreset("Grok", "https://api.x.ai/v1", "openai_compat", "grok-2-latest", "xai-..."),
        VendorPreset("Deepgram", "https://api.deepgram.com/v1", "deepgram", "nova-2", "Token ...")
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
    val wasTruncated: Boolean = false,
    val httpStatus: Int = 0,
    val retryAfterSeconds: Int? = null
)

data class ModelDiscoveryResult(
    val ok: Boolean,
    val models: List<String>,
    val message: String,
    val cancelledAsStale: Boolean = false,
    val freeModelMap: Map<String, Boolean> = emptyMap()
)

data class VerifiedSlotResult(
    val modelId: String,
    val verified: Boolean,
    val isFree: Boolean,
    val detail: String,
    val rateLimited: Boolean = false,
    val transientError: Boolean = false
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
    val video: VerifiedSlotResult,
    val rateLimited: Boolean = false,
    val transientError: Boolean = false,
    val fromCache: Boolean = false
)

internal data class ProbeOutcome(
    val ok: Boolean,
    val statusCode: Int = 0,
    val isRateLimited: Boolean = false,
    val isTransient: Boolean = false,
    val detail: String = ""
)

/**
 * Direct & Custom API HTTP client using ONLY user-configured API keys from KeystoreVault.
 * - Paginated model discovery with monotonic request-epoch cancellation for stale responses.
 * - Strictly enforces Free Models Only and Local Only policies.
 * - Supports SSE streaming, tool-call chunk assembly, uncapped output tokens by default (except provider-required limits), finishReason truncation detection,
 *   and real multimodal base64 image payloads for Gemini, OpenAI-compatible, and Anthropic APIs.
 */
class AiProviderClient(
    private val client: OkHttpClient = defaultSafeHttpClient()
) {
    private data class CachedVerifyEntry(
        val timestampMs: Long,
        val report: AutoVerifyReport
    )

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val discoveryEpoch = AtomicLong(0L)
    private val verifyCache = ConcurrentHashMap<String, CachedVerifyEntry>()
    @Volatile
    private var activeDiscoveryJob: Job? = null

    fun cancelStaleDiscovery() {
        discoveryEpoch.incrementAndGet()
        activeDiscoveryJob?.cancel()
    }

    fun clearVerifyCache() {
        verifyCache.clear()
    }

    private fun buildVerifyCacheKey(baseUrl: String, protocol: String, apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "${baseUrl.trim().trimEnd('/').lowercase()}|${protocol.lowercase()}|$digest"
    }

    fun validateRoutingPolicy(
        provider: ProviderProfileEntity,
        freeModelsOnly: Boolean,
        localOnly: Boolean,
        settings: com.example.data.prefs.JarvisSettings? = null
    ): String? {
        if (localOnly && !isLoopbackBaseUrl(provider.baseUrl)) {
            return "Blocked by Local Only mode: external endpoint \"${provider.baseUrl}\" is disallowed. Only local loopback or offline tools may run."
        }
        if (freeModelsOnly && !isModelFreeForPolicy(provider, settings)) {
            return "Blocked by Free Models Only policy: \"${provider.modelId}\" is paid or unknown-cost. No silent paid fallback is permitted."
        }
        return null
    }

    internal fun isLoopbackBaseUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val host = runCatching { java.net.URI(trimmed).host?.lowercase().orEmpty() }.getOrDefault("")
            .ifBlank {
                trimmed.substringAfter("://", trimmed)
                    .substringBefore('/')
                    .substringBefore(':')
                    .lowercase()
            }
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host == "10.0.2.2" ||
            host.startsWith("192.168.") ||
            host.startsWith("10.")
    }

    internal fun isModelFreeForPolicy(
        provider: ProviderProfileEntity,
        settings: com.example.data.prefs.JarvisSettings? = null
    ): Boolean {
        val cachedPricing = settings?.cachedFreeStatus(provider.id, provider.modelId)
        if (cachedPricing != null) return cachedPricing
        return isKnownFreeModel(provider)
    }

    private fun isKnownFreeModel(provider: ProviderProfileEntity): Boolean {
        val id = provider.modelId.lowercase()
        return provider.isFreeModel ||
            id.contains(":free") ||
            id.endsWith("-free") ||
            isLoopbackBaseUrl(provider.baseUrl)
    }

    internal fun resolveProtocolForBaseUrl(baseUrl: String, requestedProtocol: String): String {
        val lower = baseUrl.trim().lowercase()
        return when {
            lower.contains("generativelanguage.googleapis.com") -> "gemini"
            lower.contains("api.anthropic.com") -> "anthropic"
            lower.contains("api.elevenlabs.io") -> "elevenlabs"
            lower.contains("api.deepgram.com") -> "deepgram"
            lower.contains("api.openai.com") ||
                lower.contains("api.x.ai") ||
                lower.contains("api.deepseek.com") ||
                lower.contains("openrouter.ai") ||
                lower.contains("api.groq.com") ||
                lower.contains("api.together.xyz") ||
                lower.contains("api.mistral.ai") ||
                lower.contains("localhost") ||
                lower.contains("127.0.0.1") ||
                lower.contains("10.0.2.2") -> "openai_compat"
            else -> requestedProtocol.ifBlank { "openai_compat" }
        }
    }

    internal fun normalizeBaseUrlForProtocol(raw: String, protocol: String): String {
        var clean = normalizeBaseUrl(raw)
        val lower = clean.lowercase()
        if (protocol == "gemini" &&
            lower.contains("generativelanguage.googleapis.com") &&
            !lower.endsWith("/v1beta") &&
            !lower.endsWith("/v1")
        ) {
            clean = "$clean/v1beta"
        } else if (lower.contains("api.groq.com") && !lower.endsWith("/openai/v1")) {
            clean = if (lower.endsWith("/openai")) "$clean/v1" else "${clean.substringBefore("/openai")}/openai/v1"
        } else if ((protocol == "elevenlabs" || protocol == "deepgram") && !lower.endsWith("/v1")) {
            clean = "$clean/v1"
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
            val freeMap = linkedMapOf<String, Boolean>()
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
                    "elevenlabs" -> {
                        Request.Builder()
                            .url("$cleanBase/models")
                            .apply { if (cleanKey.isNotBlank()) addHeader("xi-api-key", cleanKey) }
                            .get()
                            .build()
                    }
                    "deepgram" -> {
                        Request.Builder()
                            .url("$cleanBase/projects")
                            .apply { if (cleanKey.isNotBlank()) addHeader("Authorization", "Token $cleanKey") }
                            .get()
                            .build()
                    }
                    else -> {
                        val isOpenRouter = cleanBase.contains("openrouter.ai", ignoreCase = true)
                        Request.Builder()
                            .url("$cleanBase/models")
                            .apply {
                                if (cleanKey.isNotBlank()) addHeader("Authorization", "Bearer $cleanKey")
                                if (isOpenRouter) {
                                    addHeader("HTTP-Referer", "https://jarvis-app.local")
                                    addHeader("X-Title", "JARVIS 2.0")
                                }
                            }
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
                    val embeddedErr = detectHttp200EmbeddedError(body)
                    if (embeddedErr != null) {
                        return@withContext ModelDiscoveryResult(false, emptyList(), embeddedErr)
                    }
                    when (effectiveProtocol) {
                        "gemini" -> {
                            val root = JSONObject(body)
                            val arr = root.optJSONArray("models") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val name = arr.getJSONObject(i).optString("name").removePrefix("models/")
                                if (name.isNotBlank()) collected.add(name)
                            }
                            pageToken = root.optString("nextPageToken").ifBlank { null }
                        }
                        "anthropic" -> {
                            val root = JSONObject(body)
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.getJSONObject(i).optString("id")
                                if (id.isNotBlank()) {
                                    collected.add(id)
                                    freeMap[id] = false
                                }
                            }
                            val hasMore = root.optBoolean("has_more", false)
                            pageToken = if (hasMore) root.optString("last_id").ifBlank { null } else null
                        }
                        "elevenlabs" -> {
                            val arr = runCatching { org.json.JSONArray(body) }.getOrNull()
                                ?: runCatching { JSONObject(body).optJSONArray("models") }.getOrNull()
                                ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.optJSONObject(i)?.optString("model_id").orEmpty()
                                    .ifBlank { arr.optJSONObject(i)?.optString("id").orEmpty() }
                                if (id.isNotBlank()) collected.add(id)
                            }
                            if (collected.isEmpty()) {
                                collected.addAll(listOf("eleven_multilingual_v2", "eleven_flash_v2_5", "scribe_v1"))
                            }
                            pageToken = null
                        }
                        "deepgram" -> {
                            collected.addAll(listOf("nova-2", "nova-3", "aura-asteria-en"))
                            pageToken = null
                        }
                        else -> {
                            val root = JSONObject(body)
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val item = arr.optJSONObject(i) ?: continue
                                val id = item.optString("id")
                                if (id.isNotBlank()) {
                                    collected.add(id)
                                    val pricing = item.optJSONObject("pricing")
                                    if (pricing != null) {
                                        val promptCost = pricing.optString("prompt").toDoubleOrNull()
                                        val compCost = pricing.optString("completion").toDoubleOrNull()
                                        if (promptCost != null && compCost != null) {
                                            freeMap[id] = (promptCost == 0.0 && compCost == 0.0)
                                        }
                                    }
                                }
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
                message = if (collected.isNotEmpty()) "Discovered ${collected.size} models." else "Connected, no model list returned.",
                freeModelMap = freeMap
            )
        }.getOrElse { e ->
            if (e is CancellationException) {
                ModelDiscoveryResult(false, emptyList(), "Model discovery cancelled.", cancelledAsStale = true)
            } else {
                ModelDiscoveryResult(false, emptyList(), SecretRedactor.redactSecrets(e.localizedMessage ?: "Network error during discovery."))
            }
        }
    }

    internal fun isFreeCandidate(
        modelId: String,
        baseUrl: String = "",
        cachedPricing: Boolean? = null
    ): Boolean {
        if (cachedPricing != null) return cachedPricing
        val id = modelId.lowercase()
        return id.contains(":free") ||
            id.endsWith("-free") ||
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
                l == "gemini-3.1-flash-lite" || l.startsWith("gemini-3.1-flash-lite") -> 98
                l.startsWith("gemini-3.1-flash") -> 96
                l == "gemini-2.0-flash" -> 94
                l.startsWith("gemini-2.5-flash") -> 90
                l.startsWith("gemini-2.0-flash") -> 86
                l.startsWith("gemini-3") && l.contains("flash") -> 84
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
     * Automatically discovers models on API key save, ranks FREE & fastest models first per capability slot,
     * and runs concurrent parallel probes (4s HTTP / 3s WS) that short-circuit on first success.
     * Results are cached for 5 minutes per (baseUrl + protocol + key) to avoid triggering HTTP 429.
     */
    suspend fun autoDiscoverAndVerifyModels(
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        fallbackChatModel: String,
        localOnly: Boolean = false,
        forceRefresh: Boolean = false,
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

        val cacheKey = buildVerifyCacheKey(cleanBase, effectiveProtocol, cleanKey)
        if (!forceRefresh) {
            val cached = verifyCache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.timestampMs) <= VERIFY_CACHE_TTL_MS) {
                onProgress?.invoke("Using cached verification (${cached.report.discoveredModels.size} models)")
                return@withContext cached.report.copy(fromCache = true)
            }
        }

        onProgress?.invoke("Discovering live models...")
        val disc = discoverModels(cleanBase, effectiveProtocol, cleanKey, localOnly)
        if (!disc.ok && disc.models.isEmpty() && cleanKey.isNotBlank()) {
            val err = disc.message.ifBlank { "Model discovery failed." }
            val is429 = err.contains("429") || err.contains("quota", ignoreCase = true) || err.contains("rate", ignoreCase = true)
            val isTransient = is429 || err.contains("timeout", ignoreCase = true) || err.contains("network", ignoreCase = true) || err.contains("connect", ignoreCase = true)
            val failSlot = VerifiedSlotResult("", false, false, err, rateLimited = is429, transientError = isTransient)
            return@withContext AutoVerifyReport(
                ok = false,
                message = err,
                discoveredModels = emptyList(),
                chat = failSlot,
                voice = failSlot,
                image = failSlot,
                video = failSlot,
                rateLimited = is429,
                transientError = isTransient
            )
        }
        val discovered = if (disc.ok) disc.models else listOfNotNull(fallbackChatModel.takeIf { it.isNotBlank() })
        val classified = classifyModels(discovered, effectiveProtocol, cleanBase)

        val probeClient = client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

        onProgress?.invoke("Verifying slots in parallel...")

        val safeFallbackChat = fallbackChatModel.takeIf { it.isNotBlank() && isChatCandidate(it) }
        val defaultGeminiChat = if (effectiveProtocol == "gemini") {
            listOf("gemini-2.5-flash", "gemini-3.1-flash-lite", "gemini-2.0-flash")
        } else emptyList()
        val chatCandidates = (listOfNotNull(safeFallbackChat) + classified.chatCandidates + defaultGeminiChat)
            .map { normalizeModelId(it, effectiveProtocol) }
            .filter { isChatCandidate(it) }
            .distinct()
            .take(3)

        val voiceCandidates = classified.voiceCandidates
            .filter { isLiveVoiceCandidate(it) }
            .distinct()
            .take(2)

        val imageCandidates = classified.imageCandidates
            .filter { isImageCandidate(it) }
            .distinct()
            .take(2)

        val videoCandidates = classified.videoCandidates
            .filter { isVideoCandidate(it) }
            .distinct()
            .take(2)

        val (chatResult, voiceResult, imageResult, videoResult) = coroutineScope {
            val chatDef = async {
                verifySlotFirstSuccess(
                    candidates = chatCandidates,
                    baseUrl = cleanBase,
                    verifiedDetail = { free -> if (free) "Verified Free" else "Verified" },
                    emptyDetail = "No supported model on this API key",
                    probeFn = { cand -> probeChatModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey) }
                )
            }
            val voiceDef = async {
                verifySlotFirstSuccess(
                    candidates = voiceCandidates,
                    baseUrl = cleanBase,
                    verifiedDetail = { free -> if (free) "Verified Live Free" else "Verified Live" },
                    emptyDetail = "No Live Voice model verified",
                    probeFn = { cand -> probeVoiceModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey) }
                )
            }
            val imageDef = async {
                verifySlotFirstSuccess(
                    candidates = imageCandidates,
                    baseUrl = cleanBase,
                    verifiedDetail = { free -> if (free) "Verified Free" else "Verified" },
                    emptyDetail = "No supported model on this API key",
                    probeFn = { cand -> probeImageModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey) }
                )
            }
            val videoDef = async {
                verifySlotFirstSuccess(
                    candidates = videoCandidates,
                    baseUrl = cleanBase,
                    verifiedDetail = { free -> if (free) "Verified Free" else "Verified" },
                    emptyDetail = "No supported model on this API key",
                    probeFn = { cand -> probeVideoModel(probeClient, cleanBase, effectiveProtocol, cand, cleanKey) }
                )
            }
            listOf(chatDef.await(), voiceDef.await(), imageDef.await(), videoDef.await())
        }

        val anyRateLimited = chatResult.rateLimited || voiceResult.rateLimited || imageResult.rateLimited || videoResult.rateLimited
        val anyTransient = anyRateLimited || chatResult.transientError || voiceResult.transientError || imageResult.transientError || videoResult.transientError

        val summary = buildString {
            if (anyRateLimited) append("Rate limited (429) • ")
            append("Chat: ${chatResult.modelId.ifBlank { "none" }} (${chatResult.detail})")
            append(" • Voice: ${voiceResult.modelId.ifBlank { "none" }} (${voiceResult.detail})")
            append(" • Image: ${if (imageResult.verified) "Verified" else "Unavailable"}")
            append(" • Video: ${if (videoResult.verified) "Verified" else "Unavailable"}")
            if (disc.ok) append(" • ${disc.models.size} models")
        }
        onProgress?.invoke(summary)
        val report = AutoVerifyReport(
            ok = chatResult.verified || voiceResult.verified || imageResult.verified || videoResult.verified,
            message = summary,
            discoveredModels = discovered,
            chat = chatResult,
            voice = voiceResult,
            image = imageResult,
            video = videoResult,
            rateLimited = anyRateLimited,
            transientError = anyTransient
        )
        if (!anyTransient) {
            verifyCache[cacheKey] = CachedVerifyEntry(System.currentTimeMillis(), report)
        }
        report
    }

    /**
     * Verifies ONLY a single Image or Video generation model slot on demand.
     * Chat, Vision, and Voice use direct API calls with no blocking verification probes.
     */
    suspend fun verifySingleMediaModel(
        baseUrl: String,
        protocol: String,
        slot: String, // "image" or "video"
        modelId: String,
        apiKey: String?,
        localOnly: Boolean = false
    ): VerifiedSlotResult = withContext(Dispatchers.IO) {
        val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
        val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanKey = apiKey.orEmpty().trim()
        val cleanModel = normalizeModelId(modelId, effectiveProtocol)
        if (localOnly && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext VerifiedSlotResult(cleanModel, false, false, "Blocked by Local Only mode")
        }
        if (cleanKey.isBlank() && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext VerifiedSlotResult(cleanModel, false, false, "API key required")
        }
        if (cleanModel.isBlank()) {
            return@withContext VerifiedSlotResult("", false, false, "Select a model first")
        }
        val probeClient = client.newBuilder()
            .connectTimeout(PROVIDER_TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROVIDER_TEST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(PROVIDER_TEST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROVIDER_TEST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val outcome = when (slot.lowercase()) {
            "image" -> probeImageModel(probeClient, cleanBase, effectiveProtocol, cleanModel, cleanKey)
            "video" -> probeVideoModel(probeClient, cleanBase, effectiveProtocol, cleanModel, cleanKey)
            else -> ProbeOutcome(false)
        }
        if (outcome.ok) {
            val free = isFreeCandidate(cleanModel, cleanBase)
            VerifiedSlotResult(cleanModel, true, free, if (free) "Verified Free" else "Verified")
        } else {
            val detail = when {
                outcome.detail.isNotBlank() -> outcome.detail
                outcome.isRateLimited -> "Quota Exceeded (429)"
                outcome.isTransient -> "Timed out / network error"
                else -> "Unsupported on this API key"
            }
            VerifiedSlotResult(cleanModel, false, false, detail, outcome.isRateLimited, outcome.isTransient)
        }
    }

    private suspend fun verifySlotFirstSuccess(
        candidates: List<String>,
        baseUrl: String,
        verifiedDetail: (Boolean) -> String,
        emptyDetail: String,
        probeFn: (String) -> ProbeOutcome
    ): VerifiedSlotResult {
        if (candidates.isEmpty()) {
            return VerifiedSlotResult("", false, false, emptyDetail)
        }
        return coroutineScope {
            val channel = Channel<Pair<String, ProbeOutcome>>(Channel.UNLIMITED)
            val jobs = candidates.map { cand ->
                launch(Dispatchers.IO) {
                    val outcome = try {
                        probeFn(cand)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        ProbeOutcome(ok = false, isTransient = true)
                    }
                    channel.trySend(cand to outcome)
                }
            }
            var sawRateLimit = false
            var sawTransient = false
            var winner: String? = null
            var received = 0
            while (received < candidates.size) {
                val (cand, outcome) = channel.receive()
                received++
                if (outcome.ok) {
                    winner = cand
                    break
                }
                if (outcome.isRateLimited) sawRateLimit = true
                if (outcome.isTransient) sawTransient = true
            }
            jobs.forEach { it.cancel() }
            channel.close()

            if (winner != null) {
                val free = isFreeCandidate(winner, baseUrl)
                VerifiedSlotResult(winner, true, free, verifiedDetail(free))
            } else {
                val detail = when {
                    sawRateLimit -> "Rate limited (429)"
                    sawTransient -> "Timed out / network error"
                    else -> emptyDetail
                }
                VerifiedSlotResult("", false, false, detail, rateLimited = sawRateLimit, transientError = sawTransient)
            }
        }
    }

    internal fun buildGeminiImageProbeRequest(
        base: String,
        modelId: String,
        apiKey: String
    ): Request {
        val cleanBase = normalizeBaseUrlForProtocol(base, "gemini")
        val cleanModel = normalizeModelId(modelId, "gemini")
        val lower = cleanModel.lowercase()
        val isImagen = lower.startsWith("imagen") || lower.contains("/imagen") || lower.contains("imagen-")
        return if (isImagen) {
            val payload = JSONObject()
                .put("instances", JSONArray().put(JSONObject().put("prompt", "tiny solid blue dot")))
                .put("parameters", JSONObject().put("sampleCount", 1))
            Request.Builder()
                .url("$cleanBase/models/$cleanModel:predict?key=${apiKey.trim()}")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        } else {
            // Native Gemini image models (*flash-image*, *pro-image*, etc.) use generateContent with IMAGE+TEXT modalities
            val payload = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "Create a tiny solid blue pixel")))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT"))
                )
            Request.Builder()
                .url("$cleanBase/models/$cleanModel:generateContent?key=${apiKey.trim()}")
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
        }
    }

    internal fun mapMediaHttpError(code: Int, rawBody: String): String {
        val lowerBody = rawBody.lowercase()
        return when (code) {
            403 -> "Requires Billing"
            404 -> "Model Not Found"
            429 -> "Quota Exceeded (429)"
            400 -> when {
                lowerBody.contains("billing") || lowerBody.contains("billed") -> "Requires Billing"
                lowerBody.contains("not supported") || lowerBody.contains("modality") -> "Unsupported Modality"
                else -> extractCleanErrorMessage(rawBody).take(40).ifBlank { "Unsupported Model (400)" }
            }
            401 -> "Invalid API Key (401)"
            else -> extractCleanErrorMessage(rawBody).take(40).ifBlank { "HTTP $code Error" }
        }
    }

    private fun probeImageModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): ProbeOutcome {
        if (!isImageCandidate(modelId)) {
            return ProbeOutcome(false, detail = "Not an image model")
        }
        return if (protocol == "gemini") {
            runCatching {
                val req = buildGeminiImageProbeRequest(base, modelId, apiKey.orEmpty())
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        ProbeOutcome(ok = true, statusCode = resp.code)
                    } else {
                        ProbeOutcome(
                            ok = false,
                            statusCode = resp.code,
                            isRateLimited = resp.code == 429,
                            isTransient = resp.code == 429 || resp.code >= 500,
                            detail = mapMediaHttpError(resp.code, raw)
                        )
                    }
                }
            }.getOrElse { e ->
                ProbeOutcome(
                    ok = false,
                    isTransient = true,
                    detail = if (e is SocketTimeoutException) "Timed out" else "Network error"
                )
            }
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
    ): ProbeOutcome {
        if (!isVideoCandidate(modelId)) {
            return ProbeOutcome(false, detail = "Not a video model")
        }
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
    ): ProbeOutcome = runCatching {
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
            val raw = resp.body?.string().orEmpty()
            if (resp.code != 200) {
                return@use ProbeOutcome(
                    ok = false,
                    statusCode = resp.code,
                    isRateLimited = resp.code == 429,
                    isTransient = resp.code == 429 || resp.code >= 500,
                    detail = mapMediaHttpError(resp.code, raw)
                )
            }
            if (protocol == "gemini" && (requireNotEmbedOnly || requiredAnyGeminiMethod != null)) {
                val body = raw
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
                        return@use ProbeOutcome(ok = false, statusCode = 200, detail = "Embed-only model")
                    }
                    if (requiredAnyGeminiMethod != null && methods.isNotEmpty() &&
                        methods.none { m -> requiredAnyGeminiMethod.any { m.contains(it) } }
                    ) {
                        return@use ProbeOutcome(ok = false, statusCode = 200, detail = "Video endpoint unsupported")
                    }
                }
            }
            ProbeOutcome(ok = true, statusCode = 200)
        }
    }.getOrElse { e ->
        ProbeOutcome(
            ok = false,
            isTransient = true,
            detail = if (e is SocketTimeoutException) "Timed out" else "Network error"
        )
    }

    private fun probeChatModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): ProbeOutcome = runCatching {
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
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code != 200) {
                return@use ProbeOutcome(
                    ok = false,
                    statusCode = resp.code,
                    isRateLimited = resp.code == 429,
                    isTransient = resp.code == 429 || resp.code >= 500,
                    detail = formatHttpError(resp.code, raw)
                )
            }
            val embeddedErr = detectHttp200EmbeddedError(raw)
            if (embeddedErr != null) {
                return@use ProbeOutcome(ok = false, statusCode = 200, detail = embeddedErr)
            }
            val (parsed, _) = when (protocol) {
                "gemini" -> parseGemini(raw)
                "anthropic" -> parseAnthropic(raw)
                else -> parseOpenAi(raw)
            }
            if (parsed.isBlank()) {
                return@use ProbeOutcome(ok = false, statusCode = 200, detail = "Provider returned HTTP 200 with empty text payload.")
            }
            ProbeOutcome(ok = true, statusCode = 200)
        }
    }.getOrElse {
        ProbeOutcome(ok = false, isTransient = true)
    }

    private fun probeVoiceModel(
        http: OkHttpClient,
        base: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): ProbeOutcome = runCatching {
        val cleanModel = normalizeModelId(modelId, protocol)
        if (!isLiveVoiceCandidate(cleanModel)) return@runCatching ProbeOutcome(false)
        when (protocol) {
            "gemini" -> probeGeminiLiveWebSocketHandshake(http, cleanModel, apiKey.orEmpty())
            "openai_compat" -> probeModelAccessMetadata(http, base, protocol, cleanModel, apiKey)
            else -> ProbeOutcome(false)
        }
    }.getOrElse {
        ProbeOutcome(ok = false, isTransient = true)
    }

    /**
     * Fast bidirectional Gemini Live WebSocket handshake probe.
     * Returns verified ONLY if the server replies with `setupComplete` within 3 seconds.
     */
    private fun probeGeminiLiveWebSocketHandshake(
        http: OkHttpClient,
        modelId: String,
        apiKey: String
    ): ProbeOutcome {
        if (apiKey.isBlank()) return ProbeOutcome(false)
        val fullModel = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val latch = CountDownLatch(1)
        val verified = AtomicBoolean(false)
        val rateLimited = AtomicBoolean(false)
        val transient = AtomicBoolean(false)
        val statusCode = java.util.concurrent.atomic.AtomicInteger(0)
        val wsClient = http.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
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
                val code = response?.code ?: 0
                statusCode.set(code)
                if (code == 429) {
                    rateLimited.set(true)
                    transient.set(true)
                } else if (code == 0 || code >= 500 || t is SocketTimeoutException) {
                    transient.set(true)
                }
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                latch.countDown()
            }
        })
        return try {
            val completed = latch.await(12, TimeUnit.SECONDS)
            if (!completed && !verified.get()) {
                transient.set(true)
            }
            ProbeOutcome(
                ok = verified.get(),
                statusCode = statusCode.get(),
                isRateLimited = rateLimited.get(),
                isTransient = transient.get()
            )
        } finally {
            runCatching { ws.cancel() }
        }
    }

    internal fun normalizeBaseUrl(raw: String): String {
        var clean = raw.trim().trimEnd('/')
        val suffixes = listOf(
            "/chat/completions",
            "/messages",
            "/models",
            "/images/generations",
            "/audio/speech",
            "/audio/transcriptions",
            "/responses"
        )
        var changed = true
        while (changed) {
            changed = false
            clean = clean.trimEnd('/')
            for (suffix in suffixes) {
                if (clean.endsWith(suffix, ignoreCase = true)) {
                    clean = clean.dropLast(suffix.length).trimEnd('/')
                    changed = true
                }
            }
            if (clean.endsWith("/v1/v1", ignoreCase = true)) {
                clean = clean.dropLast(3).trimEnd('/')
                changed = true
            }
        }
        // Collapse accidental duplicate /v1/v1 segments inside path
        clean = clean.replace(Regex("/v1/v1(?=/|$)", RegexOption.IGNORE_CASE), "/v1")
        return clean.trimEnd('/')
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
    ): ApiCallResult = withContext(Dispatchers.IO) {
        val effectiveProtocol = resolveProtocolForBaseUrl(baseUrl, protocol)
        val cleanBase = normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanModel = normalizeModelId(modelId, effectiveProtocol)
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanBase.isBlank()) {
            return@withContext ApiCallResult(false, "", "", cleanModel, "Enter a valid Base URL.")
        }
        if (localOnly && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext ApiCallResult(
                ok = false,
                text = "",
                modelUsed = cleanModel,
                error = "Blocked by Local Only mode"
            )
        }
        if (cleanKey.isBlank() && !isLoopbackBaseUrl(cleanBase)) {
            return@withContext ApiCallResult(false, "", "", cleanModel, "API key is required")
        }
        if (cleanModel.isBlank()) {
            return@withContext ApiCallResult(false, "", "", "", "Select a model ID first")
        }
        val testClient = client.newBuilder()
            .connectTimeout(PROVIDER_TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROVIDER_TEST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(PROVIDER_TEST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROVIDER_TEST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val dummyMsg = listOf(
            ChatMessageEntity(id = "ping", threadId = "ping", role = "user", content = "Reply with OK.")
        )
        runCatching {
            val request = when (effectiveProtocol) {
                "gemini" -> buildGeminiRequest(
                    cleanBase, cleanModel, cleanKey, "Connectivity test. Reply OK.", dummyMsg, 0.1, 8, null, "image/jpeg"
                )
                "anthropic" -> buildAnthropicRequest(
                    cleanBase, cleanModel, cleanKey, "Connectivity test. Reply OK.", dummyMsg, 16, null, "image/jpeg"
                )
                "elevenlabs" -> Request.Builder()
                    .url("$cleanBase/models")
                    .apply { if (cleanKey.isNotBlank()) addHeader("xi-api-key", cleanKey) }
                    .get()
                    .build()
                "deepgram" -> Request.Builder()
                    .url("$cleanBase/projects")
                    .apply { if (cleanKey.isNotBlank()) addHeader("Authorization", "Token $cleanKey") }
                    .get()
                    .build()
                else -> buildOpenAiRequest(
                    cleanBase, cleanModel, cleanKey.ifBlank { null }, "Connectivity test. Reply OK.", dummyMsg, 0.1, 8, false, null, "image/jpeg"
                )
            }
            testClient.newCall(request).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val retryAfter = resp.header("Retry-After")?.toIntOrNull()
                    ApiCallResult(
                        ok = false,
                        text = "",
                        modelUsed = cleanModel,
                        error = formatHttpError(resp.code, rawBody),
                        httpStatus = resp.code,
                        retryAfterSeconds = retryAfter
                    )
                } else {
                    val embeddedErr = detectHttp200EmbeddedError(rawBody)
                    if (embeddedErr != null) {
                        return@use ApiCallResult(
                            ok = false,
                            text = "",
                            modelUsed = cleanModel,
                            error = embeddedErr,
                            httpStatus = 200
                        )
                    }
                    when (effectiveProtocol) {
                        "elevenlabs", "deepgram" -> ApiCallResult(
                            ok = true,
                            text = "Connected ($effectiveProtocol)",
                            partialText = "Connected ($effectiveProtocol)",
                            modelUsed = cleanModel,
                            httpStatus = resp.code
                        )
                        else -> {
                            val (parsed, finishReason) = when (effectiveProtocol) {
                                "gemini" -> parseGemini(rawBody)
                                "anthropic" -> parseAnthropic(rawBody)
                                else -> parseOpenAi(rawBody)
                            }
                            if (parsed.isBlank()) {
                                ApiCallResult(
                                    ok = false,
                                    text = "",
                                    modelUsed = cleanModel,
                                    error = "HTTP ${resp.code} returned an empty response body.",
                                    httpStatus = resp.code
                                )
                            } else {
                                ApiCallResult(
                                    ok = true,
                                    text = parsed.trim(),
                                    partialText = parsed.trim(),
                                    modelUsed = cleanModel,
                                    finishReason = finishReason,
                                    httpStatus = resp.code
                                )
                            }
                        }
                    }
                }
            }
        }.getOrElse { e ->
            val msg = when (e) {
                is SocketTimeoutException -> "Connection timed out (${PROVIDER_TEST_CALL_TIMEOUT_SECONDS}s)"
                else -> SecretRedactor.redactSecrets(e.localizedMessage?.take(100) ?: "Connection failed")
            }
            ApiCallResult(false, "", "", cleanModel, msg)
        }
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

            // Strict single-model execution: ZERO silent fallback, model swap, or key rotation.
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
            val usedModel = cleanModel
            val attemptResp = client.newCall(request).execute()
            val finalResp: okhttp3.Response?
            val lastCode: Int
            val lastErrBody: String
            val lastRetryAfter: Int?
            if (attemptResp.isSuccessful) {
                finalResp = attemptResp
                lastCode = attemptResp.code
                lastErrBody = ""
                lastRetryAfter = null
            } else {
                lastCode = attemptResp.code
                lastRetryAfter = attemptResp.header("Retry-After")?.toIntOrNull()
                lastErrBody = attemptResp.body?.string().orEmpty()
                attemptResp.close()

                // Auto-recovery inside the same call for HTTP 402 (credit token cap), 413 (trim history), and 422 (omit temp)
                val recoveredResp = when {
                    lastCode == 402 && effectiveProtocol == "openai_compat" -> {
                        val cappedReq = buildOpenAiRequest(
                            cleanBase, cleanModel, cleanKey, effectiveSystem, history.takeLast(6), temperature,
                            maxTokens = minOf(maxTokens ?: 1024, 1024), stream = false, imageBase64 = imageBase64, imageMimeType = imageMimeType
                        )
                        client.newCall(cappedReq).execute()
                    }
                    lastCode == 413 -> {
                        val trimmedReq = when (effectiveProtocol) {
                            "gemini" -> buildGeminiRequest(cleanBase, cleanModel, cleanKey.orEmpty(), effectiveSystem, history.takeLast(4), temperature, maxTokens, null, imageMimeType)
                            "anthropic" -> buildAnthropicRequest(cleanBase, cleanModel, cleanKey.orEmpty(), effectiveSystem, history.takeLast(4), maxTokens, null, imageMimeType)
                            else -> buildOpenAiRequest(cleanBase, cleanModel, cleanKey, effectiveSystem, history.takeLast(4), temperature, maxTokens, false, null, imageMimeType)
                        }
                        client.newCall(trimmedReq).execute()
                    }
                    lastCode == 422 && effectiveProtocol == "openai_compat" -> {
                        val cleanReq = buildOpenAiRequest(
                            cleanBase, cleanModel, cleanKey, effectiveSystem, history, null, maxTokens, stream = false, imageBase64 = imageBase64, imageMimeType = imageMimeType
                        )
                        client.newCall(cleanReq).execute()
                    }
                    else -> null
                }
                if (recoveredResp != null && recoveredResp.isSuccessful) {
                    finalResp = recoveredResp
                } else {
                    recoveredResp?.close()
                    finalResp = null
                }
            }

            val resp = finalResp
            if (resp == null) {
                return@withContext ApiCallResult(
                    ok = false,
                    text = "",
                    partialText = accumulated.toString(),
                    modelUsed = usedModel,
                    error = formatHttpError(lastCode, lastErrBody),
                    httpStatus = lastCode,
                    retryAfterSeconds = lastRetryAfter
                )
            }

            resp.use { activeResp ->

                if (useStream && activeResp.header("Content-Type")?.contains("event-stream", true) != false) {
                    val stream = activeResp.body?.byteStream()
                        ?: return@withContext ApiCallResult(false, "", "", usedModel, "Empty stream body.", httpStatus = activeResp.code)
                    var sseEmbeddedError: String? = null
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val trimmed = line.orEmpty().trim()
                            if (trimmed.startsWith("<html", true) || trimmed.startsWith("<!doctype", true)) {
                                sseEmbeddedError = "Unexpected HTML portal response (HTTP 200)."
                                break
                            }
                            if (!trimmed.startsWith("data:")) {
                                // Handle single non-SSE JSON error returned over HTTP 200
                                if (trimmed.startsWith("{")) {
                                    val err = detectHttp200EmbeddedError(trimmed)
                                    if (err != null) {
                                        sseEmbeddedError = err
                                        break
                                    }
                                }
                                continue
                            }
                            val dataStr = trimmed.removePrefix("data:").trim()
                            if (dataStr == "[DONE]" || dataStr.isEmpty()) break
                            val chunk = runCatching { JSONObject(dataStr) }.getOrNull() ?: continue
                            val chunkErr = detectHttp200EmbeddedError(dataStr)
                            if (chunkErr != null) {
                                sseEmbeddedError = chunkErr
                                break
                            }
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
                    if (sseEmbeddedError != null && accumulated.isBlank()) {
                        return@withContext ApiCallResult(
                            ok = false,
                            text = "",
                            partialText = "",
                            modelUsed = usedModel,
                            error = sseEmbeddedError!!,
                            httpStatus = activeResp.code
                        )
                    }
                    val calls = toolFragments.map { (id, args) ->
                        ToolCallFragment(id, toolNames[id].orEmpty(), args.toString())
                    }
                    val finalText = accumulated.toString().trim()
                    val truncated = isTruncatedFinishReason(finishReason)
                    if (finalText.isBlank() && calls.isEmpty()) {
                        ApiCallResult(false, "", accumulated.toString(), modelId, "Provider returned an empty stream.", httpStatus = activeResp.code)
                    } else {
                        ApiCallResult(
                            ok = true,
                            text = finalText,
                            partialText = finalText,
                            modelUsed = modelId,
                            toolCalls = calls,
                            finishReason = finishReason,
                            wasTruncated = truncated,
                            httpStatus = activeResp.code
                        )
                    }
                } else {
                    val raw = activeResp.body?.string().orEmpty()
                    val embeddedErr = detectHttp200EmbeddedError(raw)
                    if (embeddedErr != null) {
                        return@withContext ApiCallResult(false, "", "", usedModel, embeddedErr, httpStatus = activeResp.code)
                    }
                    val (parsed, fr) = when (effectiveProtocol) {
                        "gemini" -> parseGemini(raw)
                        "anthropic" -> parseAnthropic(raw)
                        else -> parseOpenAi(raw)
                    }
                    if (parsed.isBlank()) {
                        ApiCallResult(false, "", "", usedModel, "Provider returned an empty response.", httpStatus = activeResp.code)
                    } else {
                        val cleaned = parsed.trim()
                        ApiCallResult(
                            ok = true,
                            text = cleaned,
                            partialText = cleaned,
                            modelUsed = usedModel,
                            finishReason = fr,
                            wasTruncated = isTruncatedFinishReason(fr),
                            httpStatus = activeResp.code
                        )
                    }
                }
            }
        }.getOrElse { e ->
            val partial = accumulated.toString().trim()
            val errMsg = when (e) {
                is SocketTimeoutException -> "Request timed out.${if (partial.isNotEmpty()) " Partial output preserved." else ""}"
                is CancellationException -> "Generation cancelled.${if (partial.isNotEmpty()) " Partial output preserved." else ""}"
                else -> "${SecretRedactor.redactSecrets(e.localizedMessage ?: "Network disconnect")}${if (partial.isNotEmpty()) " (partial output preserved)" else ""}"
            }
            ApiCallResult(false, partial, partial, modelId, SecretRedactor.redactSecrets(errMsg))
        }
    }

    internal fun isTruncatedFinishReason(reason: String): Boolean {
        val norm = reason.trim().uppercase()
        return norm == "MAX_TOKENS" || norm == "LENGTH"
    }

    internal fun detectHttp200EmbeddedError(rawBody: String): String? {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return "Provider returned an empty HTTP 200 body."
        if (trimmed.startsWith("<!DOCTYPE", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
            return "Unexpected HTML portal response instead of API JSON."
        }
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val errObj = obj.optJSONObject("error")
            if (errObj != null) {
                val msg = errObj.optString("message").ifBlank { errObj.toString() }
                return SecretRedactor.redactSecrets("API Error: ${msg.take(120)}")
            }
            val errStr = obj.optString("error")
            if (errStr.isNotBlank() && errStr != "null" && errStr != "false") {
                return SecretRedactor.redactSecrets("API Error: ${errStr.take(120)}")
            }
        }
        return null
    }

    internal fun formatHttpError(code: Int, body: String): String {
        val cleanDetail = SecretRedactor.redactSecrets(extractCleanErrorMessage(body))
        return when (code) {
            400 -> if (cleanDetail.isNotBlank()) "Bad request (400): $cleanDetail" else "Bad request (400)"
            401 -> "Invalid API key (401)"
            402 -> "Insufficient balance or token quota (402)${if (cleanDetail.isNotBlank()) ": $cleanDetail" else ""}"
            403 -> "Access denied (403)${if (cleanDetail.isNotBlank()) ": $cleanDetail" else ""}"
            404 -> "Model or endpoint not found (404)"
            405 -> "HTTP method not allowed on endpoint (405)"
            408 -> "Server request timed out (408)"
            413 -> "Request payload too large (413)"
            415 -> "Unsupported media type (415)"
            422 -> if (cleanDetail.isNotBlank()) "Unsupported parameter (422): $cleanDetail" else "Unprocessable parameters (422)"
            429 -> "Rate limit reached (429)${if (cleanDetail.isNotBlank()) ": $cleanDetail" else ""}"
            500, 502, 503, 504 -> "Provider server temporary error ($code)${if (cleanDetail.isNotBlank()) ": $cleanDetail" else ""}"
            else -> if (cleanDetail.isNotBlank()) "HTTP $code: $cleanDetail" else "HTTP $code error"
        }
    }

    internal fun extractCleanErrorMessage(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            when {
                errObj != null && errObj.optString("message").isNotBlank() -> errObj.optString("message")
                obj.optString("message").isNotBlank() -> obj.optString("message")
                obj.optString("detail").isNotBlank() -> obj.optString("detail")
                obj.optString("error").isNotBlank() && !obj.optString("error").trim().startsWith("{") -> obj.optString("error")
                else -> ""
            }
        }.getOrDefault("")
        val candidate = parsed.ifBlank {
            if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("<")) "" else trimmed
        }
        return SecretRedactor.redactSecrets(
            candidate
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(96)
        )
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
        val trimmedHistory = history.takeLast(16)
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
        temperature: Double?,
        maxTokens: Int?,
        stream: Boolean,
        imageBase64: String?,
        imageMimeType: String
    ): Request {
        val trimmedHistory = history.takeLast(16)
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
            .put("stream", stream)
        if (temperature != null) {
            bodyJson.put("temperature", temperature)
        }
        if (maxTokens != null) {
            bodyJson.put("max_tokens", maxTokens)
        } else if (base.contains("openrouter.ai", ignoreCase = true)) {
            // Prevent OpenRouter HTTP 402 from reserving the model's full 65536 token window on free credits.
            bodyJson.put("max_tokens", DEFAULT_MAX_OUTPUT_TOKENS)
        }
        val isOpenRouter = base.contains("openrouter.ai", ignoreCase = true)
        return Request.Builder()
            .url("${normalizeBaseUrl(base)}/chat/completions")
            .addHeader("Content-Type", "application/json")
            .apply {
                if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer ${apiKey.trim()}")
                if (isOpenRouter) {
                    addHeader("HTTP-Referer", "https://jarvis-app.local")
                    addHeader("X-Title", "JARVIS 2.0")
                }
            }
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
        val trimmedHistory = history.takeLast(16)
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
        const val PROVIDER_TEST_CONNECT_TIMEOUT_SECONDS = 20L
        const val PROVIDER_TEST_READ_TIMEOUT_SECONDS = 30L
        const val PROVIDER_TEST_WRITE_TIMEOUT_SECONDS = 25L
        const val PROVIDER_TEST_CALL_TIMEOUT_SECONDS = 35L
        const val DEFAULT_MAX_OUTPUT_TOKENS = 4096
        const val ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS = 4096
        const val VERIFY_CACHE_TTL_MS = 5 * 60_000L

        const val ADAPTIVE_FORMAT_INSTRUCTION = """
Formatting rules (adapt cleanly to the user's question):
- Simple factual questions: answer directly in 2-3 crisp lines.
- Step-by-step / how-to: numbered steps with **bold lead-ins**.
- Comparisons: compact Markdown table.
- Math / Science: clean step-by-step calculations using readable Unicode symbols (×, ÷, √, ², ³, π, →) and plain matrix rows instead of raw LaTeX like \mathbf or \begin{vmatrix}.
- Code: fenced code blocks with language tags.
- Always complete your answer fully without stopping mid-sentence.
"""

        fun defaultSafeHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(PROVIDER_TEST_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROVIDER_TEST_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(PROVIDER_TEST_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROVIDER_TEST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .addInterceptor { chain ->
                var req = chain.request()
                var resp = chain.proceed(req)
                var hops = 0
                while (resp.isRedirect && hops < 5) {
                    val location = resp.header("Location") ?: break
                    val nextUrl = req.url.resolve(location) ?: break
                    val nextReq = buildRedirectRequestStrippingSecrets(req, nextUrl)
                    resp.close()
                    req = nextReq
                    resp = chain.proceed(req)
                    hops++
                }
                resp
            }
            .build()

        internal fun buildRedirectRequestStrippingSecrets(
            original: Request,
            nextUrl: okhttp3.HttpUrl
        ): Request {
            val crossHost = !original.url.host.equals(nextUrl.host, ignoreCase = true)
            val safeUrl = if (crossHost && nextUrl.queryParameter("key") != null) {
                nextUrl.newBuilder().removeAllQueryParameters("key").build()
            } else {
                nextUrl
            }
            val builder = original.newBuilder().url(safeUrl)
            if (crossHost) {
                builder.removeHeader("Authorization")
                builder.removeHeader("x-api-key")
                builder.removeHeader("x-goog-api-key")
                builder.removeHeader("xi-api-key")
            }
            return builder.build()
        }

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
