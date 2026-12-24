package com.example.core

import com.example.data.db.ChatMessageEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.RouterMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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

data class ApiCallResult(
    val ok: Boolean,
    val text: String,
    val modelUsed: String = "",
    val error: String = ""
)

data class ModelDiscoveryResult(
    val ok: Boolean,
    val models: List<String>,
    val message: String
)

/**
 * Direct & Custom API HTTP client using ONLY user-configured API keys from KeystoreVault.
 * Never embeds developer keys and strictly respects the Free Models Only policy.
 */
class AiProviderClient {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun discoverModels(baseUrl: String, protocol: String, apiKey: String?): ModelDiscoveryResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanBase = baseUrl.trimEnd('/')
                val request = when (protocol) {
                    "gemini" -> {
                        val url = "$cleanBase/models?key=${apiKey.orEmpty()}"
                        Request.Builder().url(url).get().build()
                    }
                    "anthropic" -> {
                        Request.Builder()
                            .url("$cleanBase/models")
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
                    if (!resp.isSuccessful) {
                        return@withContext ModelDiscoveryResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(180)}")
                    }
                    val root = JSONObject(body)
                    val list = mutableListOf<String>()
                    when (protocol) {
                        "gemini" -> {
                            val arr = root.optJSONArray("models") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val name = arr.getJSONObject(i).optString("name").removePrefix("models/")
                                if (name.isNotBlank()) list.add(name)
                            }
                        }
                        else -> {
                            val arr = root.optJSONArray("data") ?: JSONArray()
                            for (i in 0 until arr.length()) {
                                val id = arr.getJSONObject(i).optString("id")
                                if (id.isNotBlank()) list.add(id)
                            }
                        }
                    }
                    ModelDiscoveryResult(
                        ok = list.isNotEmpty(),
                        models = list.sorted().take(80),
                        message = if (list.isNotEmpty()) "Discovered ${list.size} models." else "Connected, no model list returned."
                    )
                }
            }.getOrElse { e ->
                ModelDiscoveryResult(false, emptyList(), e.localizedMessage ?: "Network error during discovery.")
            }
        }

    suspend fun testConnection(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): ApiCallResult {
        val dummyMsg = listOf(
            ChatMessageEntity(
                id = "ping",
                threadId = "ping",
                role = "user",
                content = "Reply with OK only."
            )
        )
        return generateReply(
            baseUrl = baseUrl,
            protocol = protocol,
            modelId = modelId,
            apiKey = apiKey,
            systemPrompt = "You are a connectivity test. Reply with OK.",
            history = dummyMsg,
            routerMode = RouterMode.FAST,
            maxTokens = 16
        )
    }

    suspend fun chat(
        provider: ProviderProfileEntity,
        apiKey: String?,
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        routerMode: RouterMode,
        freeModelsOnly: Boolean
    ): ApiCallResult {
        if (freeModelsOnly && !provider.isFreeModel && !provider.modelId.contains(":free", ignoreCase = true)) {
            return ApiCallResult(
                ok = false,
                text = "",
                error = "Blocked by Free Models Only policy: \"${provider.modelId}\" is not marked as a free model. Enable a free model profile or disable Free Models Only in Settings > AI Providers."
            )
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
            }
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
        maxTokens: Int
    ): ApiCallResult = withContext(Dispatchers.IO) {
        runCatching {
            val cleanBase = baseUrl.trimEnd('/')
            val temperature = when (routerMode) {
                RouterMode.FAST -> 0.4
                RouterMode.DEEP_THINKING -> 0.2
                RouterMode.VIP -> 0.6
                RouterMode.AUTO -> 0.5
            }

            val request = when (protocol) {
                "gemini" -> buildGeminiRequest(cleanBase, modelId, apiKey.orEmpty(), systemPrompt, history, temperature, maxTokens)
                "anthropic" -> buildAnthropicRequest(cleanBase, modelId, apiKey.orEmpty(), systemPrompt, history, maxTokens)
                else -> buildOpenAiRequest(cleanBase, modelId, apiKey, systemPrompt, history, temperature, maxTokens)
            }

            client.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ApiCallResult(
                        ok = false,
                        text = "",
                        modelUsed = modelId,
                        error = "HTTP ${resp.code}: ${raw.take(240)}"
                    )
                }
                val parsed = when (protocol) {
                    "gemini" -> parseGemini(raw)
                    "anthropic" -> parseAnthropic(raw)
                    else -> parseOpenAi(raw)
                }
                if (parsed.isBlank()) {
                    ApiCallResult(false, "", modelId, "Provider returned an empty response.")
                } else {
                    ApiCallResult(true, parsed.trim(), modelId)
                }
            }
        }.getOrElse { e ->
            ApiCallResult(false, "", modelId, e.localizedMessage ?: "Network request failed.")
        }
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
        maxTokens: Int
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
