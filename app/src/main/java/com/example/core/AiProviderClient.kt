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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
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
    val toolCalls: List<ToolCallFragment> = emptyList()
)

data class ModelDiscoveryResult(
    val ok: Boolean,
    val models: List<String>,
    val message: String,
    val cancelledAsStale: Boolean = false
)

/**
 * Direct & Custom API HTTP client using ONLY user-configured API keys from KeystoreVault.
 * - Paginated model discovery with monotonic request-epoch cancellation for stale responses.
 * - Strictly enforces Free Models Only (no silent paid/unknown-cost fallback) and Local Only (zero network uploads).
 * - Supports SSE streaming, tool-call chunk assembly by ID, and preserves partial text on 429/401/403/timeout/disconnect.
 */
class AiProviderClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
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

    /**
     * Policy gate callable from unit tests and runtime router.
     */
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

    private fun isLoopbackBaseUrl(url: String): Boolean {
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

    suspend fun discoverModels(
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        localOnly: Boolean = false
    ): ModelDiscoveryResult = withContext(Dispatchers.IO) {
        if (localOnly && !isLoopbackBaseUrl(baseUrl)) {
            return@withContext ModelDiscoveryResult(false, emptyList(), "Blocked by Local Only mode.")
        }
        val myEpoch = discoveryEpoch.incrementAndGet()
        activeDiscoveryJob = currentCoroutineContext()[Job]

        runCatching {
            val cleanBase = normalizeBaseUrl(baseUrl)
            val collected = linkedSetOf<String>()
            var pageToken: String? = null
            var pages = 0

            do {
                currentCoroutineContext().ensureActive()
                if (discoveryEpoch.get() != myEpoch) {
                    return@withContext ModelDiscoveryResult(false, emptyList(), "Cancelled stale model discovery.", cancelledAsStale = true)
                }

                val request = when (protocol) {
                    "gemini" -> {
                        val qp = buildString {
                            append("key=").append(apiKey.orEmpty())
                            append("&pageSize=50")
                            if (!pageToken.isNullOrBlank()) append("&pageToken=").append(pageToken)
                        }
                        Request.Builder().url("$cleanBase/models?$qp").get().build()
                    }
                    "anthropic" -> {
                        val suffix = if (!pageToken.isNullOrBlank()) "?after_id=$pageToken" else ""
                        Request.Builder()
                            .url("$cleanBase/models$suffix")
                            .addHeader("x-api-key", apiKey.orEmpty())
                            .addHeader("anthropic-version", "2023-06-01")
                            .get()
                            .build()
                    }
                    else -> {
                        Request.Builder()
                            .url("$cleanBase/models")
                            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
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
                    when (protocol) {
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
                models = collected.sorted().take(120),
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

    internal fun normalizeBaseUrl(raw: String): String {
        return raw.trim()
            .trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/messages")
            .removeSuffix("/models")
            .trimEnd('/')
    }

    suspend fun testConnection(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        localOnly: Boolean = false
    ): ApiCallResult {
        val cleanBase = normalizeBaseUrl(baseUrl)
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
            protocol = protocol,
            modelId = modelId,
            apiKey = apiKey,
            systemPrompt = "You are a connectivity test. Reply with OK.",
            history = dummyMsg,
            routerMode = RouterMode.FAST,
            maxTokens = 16,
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
            maxTokens = when (routerMode) {
                RouterMode.FAST -> 512
                RouterMode.DEEP_THINKING -> 2048
                RouterMode.VIP -> 2560
                RouterMode.AUTO -> 1024
            },
            onPartialChunk = onPartialChunk
        )
    }

    private suspend fun generateReply(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        routerMode: RouterMode,
        maxTokens: Int,
        onPartialChunk: ((String) -> Unit)?
    ): ApiCallResult = withContext(Dispatchers.IO) {
        val accumulated = StringBuilder()
        val toolFragments = linkedMapOf<String, StringBuilder>()
        val toolNames = linkedMapOf<String, String>()

        runCatching {
            val cleanBase = normalizeBaseUrl(baseUrl)
            val temperature = when (routerMode) {
                RouterMode.FAST -> 0.4
                RouterMode.DEEP_THINKING -> 0.2
                RouterMode.VIP -> 0.6
                RouterMode.AUTO -> 0.5
            }
            val useStream = onPartialChunk != null && protocol == "openai_compat"

            val request = when (protocol) {
                "gemini" -> buildGeminiRequest(cleanBase, modelId, apiKey.orEmpty(), systemPrompt, history, temperature, maxTokens)
                "anthropic" -> buildAnthropicRequest(cleanBase, modelId, apiKey.orEmpty(), systemPrompt, history, maxTokens)
                else -> buildOpenAiRequest(cleanBase, modelId, apiKey, systemPrompt, history, temperature, maxTokens, stream = useStream)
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
                            val chunk = JSONObject(dataStr)
                            val delta = chunk.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                            val contentDelta = delta?.optString("content").orEmpty()
                            if (contentDelta.isNotEmpty()) {
                                accumulated.append(contentDelta)
                                onPartialChunk.invoke(accumulated.toString())
                            }
                            val tcArr = delta?.optJSONArray("tool_calls")
                            if (tcArr != null) {
                                for (i in 0 until tcArr.length()) {
                                    val tc = tcArr.getJSONObject(i)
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
                    if (finalText.isBlank() && calls.isEmpty()) {
                        ApiCallResult(false, "", accumulated.toString(), modelId, "Provider returned an empty stream.")
                    } else {
                        ApiCallResult(true, finalText, finalText, modelId, toolCalls = calls)
                    }
                } else {
                    val raw = resp.body?.string().orEmpty()
                    val parsed = when (protocol) {
                        "gemini" -> parseGemini(raw)
                        "anthropic" -> parseAnthropic(raw)
                        else -> parseOpenAi(raw)
                    }
                    if (parsed.isBlank()) {
                        ApiCallResult(false, "", "", modelId, "Provider returned an empty response.")
                    } else {
                        ApiCallResult(true, parsed.trim(), parsed.trim(), modelId)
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

    private fun formatHttpError(code: Int, body: String): String {
        val hint = when (code) {
            401 -> "Unauthorized (check API key)"
            403 -> "Forbidden (key permissions or region)"
            429 -> "Rate limited (429 — try again shortly)"
            else -> "HTTP $code"
        }
        return "$hint: ${body.take(200)}"
    }

    private fun buildGeminiRequest(
        base: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        temperature: Double,
        maxTokens: Int
    ): Request {
        val contents = JSONArray()
        history.takeLast(14).forEach { m ->
            val role = if (m.role == "assistant") "model" else "user"
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", m.content)))
            )
        }
        val bodyJson = JSONObject()
            .put("contents", contents)
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", temperature)
                    .put("maxOutputTokens", maxTokens)
            )
        val url = "$base/models/$model:generateContent?key=$apiKey"
        return Request.Builder().url(url).post(bodyJson.toString().toRequestBody(jsonMedia)).build()
    }

    private fun buildOpenAiRequest(
        base: String,
        model: String,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        temperature: Double,
        maxTokens: Int,
        stream: Boolean
    ): Request {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        history.takeLast(14).forEach { m ->
            messages.put(
                JSONObject()
                    .put("role", if (m.role == "assistant") "assistant" else "user")
                    .put("content", m.content)
            )
        }
        val bodyJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", temperature)
            .put("max_tokens", maxTokens)
            .put("stream", stream)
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
        maxTokens: Int
    ): Request {
        val messages = JSONArray()
        history.takeLast(14).forEach { m ->
            messages.put(
                JSONObject()
                    .put("role", if (m.role == "assistant") "assistant" else "user")
                    .put("content", m.content)
            )
        }
        val bodyJson = JSONObject()
            .put("model", model)
            .put("system", systemPrompt)
            .put("max_tokens", maxTokens)
            .put("messages", messages)
        return Request.Builder()
            .url("$base/messages")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()
    }

    private fun parseGemini(raw: String): String {
        val root = JSONObject(raw)
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return ""
        return buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
    }

    private fun parseOpenAi(raw: String): String {
        val root = JSONObject(raw)
        return root.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            .orEmpty()
    }

    private fun parseAnthropic(raw: String): String {
        val root = JSONObject(raw)
        val content = root.optJSONArray("content") ?: return ""
        return buildString {
            for (i in 0 until content.length()) {
                append(content.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
    }
}
