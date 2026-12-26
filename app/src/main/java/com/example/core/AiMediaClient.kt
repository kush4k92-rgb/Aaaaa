package com.example.core

import android.util.Base64
import com.example.data.db.ProviderProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ImageGenerationResult(
    val ok: Boolean,
    val imageBytes: ByteArray? = null,
    val mimeType: String = "image/png",
    val caption: String = "",
    val modelUsed: String = "",
    val error: String = "",
    val blockedByLocalOnly: Boolean = false,
    val httpStatus: Int = 0
)

data class VideoGenerationResult(
    val ok: Boolean,
    val videoFile: File? = null,
    val modelUsed: String = "",
    val error: String = "",
    val blockedByLocalOnly: Boolean = false,
    val httpStatus: Int = 0
)

/**
 * Calls real user-configured image & video generation endpoints.
 * NEVER falls back to text descriptions or SVG placeholders.
 */
class AiMediaClient(
    private val aiClient: AiProviderClient,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun generateImage(
        provider: ProviderProfileEntity,
        apiKey: String?,
        prompt: String,
        aspectRatio: String,
        freeModelsOnly: Boolean,
        localOnly: Boolean
    ): ImageGenerationResult = withContext(Dispatchers.IO) {
        val policyErr = aiClient.validateRoutingPolicy(provider, freeModelsOnly, localOnly)
        if (policyErr != null) {
            return@withContext ImageGenerationResult(
                ok = false,
                error = policyErr,
                blockedByLocalOnly = localOnly
            )
        }
        val base = aiClient.normalizeBaseUrl(provider.baseUrl)
        val model = aiClient.normalizeModelId(provider.modelId, provider.protocol)
        val lowerModel = model.lowercase()

        if (provider.protocol == "anthropic") {
            return@withContext ImageGenerationResult(
                ok = false,
                modelUsed = model,
                error = "Anthropic Claude models are text/vision only and do not generate images. Configure Gemini (imagen-3.0-generate-002 / gemini-2.0-flash-exp-image-generation) or OpenAI (gpt-image-1 / dall-e-3) in Settings → AI Providers."
            )
        }

        runCatching {
            when (provider.protocol) {
                "gemini" -> generateGeminiImage(base, model, lowerModel, apiKey.orEmpty(), prompt, aspectRatio)
                else -> generateOpenAiCompatImage(base, model, lowerModel, apiKey, prompt, aspectRatio)
            }
        }.getOrElse { e ->
            ImageGenerationResult(
                ok = false,
                modelUsed = model,
                error = "Image generation failed: ${e.localizedMessage ?: "unexpected network error"}"
            )
        }
    }

    private fun generateGeminiImage(
        base: String,
        model: String,
        lowerModel: String,
        apiKey: String,
        prompt: String,
        aspectRatio: String
    ): ImageGenerationResult {
        if (lowerModel.contains("imagen")) {
            val url = "$base/models/$model:predict?key=$apiKey"
            val payload = JSONObject()
                .put("instances", JSONArray().put(JSONObject().put("prompt", prompt)))
                .put(
                    "parameters",
                    JSONObject()
                        .put("sampleCount", 1)
                        .put("aspectRatio", aspectRatio)
                )
            val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return ImageGenerationResult(
                        false,
                        modelUsed = model,
                        error = SecretRedactor.redactSecrets("Imagen ($model): ${aiClient.mapMediaHttpError(resp.code, raw)}"),
                        httpStatus = resp.code
                    )
                }
                aiClient.detectHttp200EmbeddedError(raw)?.let { embErr ->
                    return ImageGenerationResult(false, modelUsed = model, error = embErr, httpStatus = 200)
                }
                val root = JSONObject(raw)
                val pred = root.optJSONArray("predictions")?.optJSONObject(0)
                val b64 = pred?.optString("bytesBase64Encoded").orEmpty()
                val mime = pred?.optString("mimeType").orEmpty().ifBlank { "image/png" }
                if (b64.isBlank()) {
                    return ImageGenerationResult(false, modelUsed = model, error = "Imagen returned no image bytes.")
                }
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                return ImageGenerationResult(ok = true, imageBytes = bytes, mimeType = mime, modelUsed = model)
            }
        }

        // Native Gemini image output (e.g., gemini-2.0-flash-exp-image-generation / gemini-2.5-flash-image-preview)
        val url = "$base/models/$model:generateContent?key=$apiKey"
        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "Generate an image ($aspectRatio): $prompt")))
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("IMAGE").put("TEXT"))
            )
        val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return ImageGenerationResult(
                    false,
                    modelUsed = model,
                    error = SecretRedactor.redactSecrets("Gemini Image ($model): ${aiClient.mapMediaHttpError(resp.code, raw)}"),
                    httpStatus = resp.code
                )
            }
            aiClient.detectHttp200EmbeddedError(raw)?.let { embErr ->
                return ImageGenerationResult(false, modelUsed = model, error = embErr, httpStatus = 200)
            }
            val root = JSONObject(raw)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: JSONArray()
            var imageBytes: ByteArray? = null
            var mime = "image/png"
            val caption = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                if (inline != null) {
                    val data = inline.optString("data")
                    if (data.isNotBlank()) {
                        imageBytes = Base64.decode(data, Base64.DEFAULT)
                        mime = inline.optString("mimeType", inline.optString("mime_type", "image/png")).ifBlank { "image/png" }
                    }
                }
                val text = part.optString("text")
                if (text.isNotBlank()) caption.append(text)
            }
            if (imageBytes == null) {
                return ImageGenerationResult(
                    ok = false,
                    modelUsed = model,
                    error = "Model \"$model\" returned text instead of an image. Select an image-capable model (e.g. gemini-2.5-flash-image-preview or imagen-3.0-generate-002) in Settings → AI Providers."
                )
            }
            return ImageGenerationResult(
                ok = true,
                imageBytes = imageBytes,
                mimeType = mime,
                caption = caption.toString().trim(),
                modelUsed = model
            )
        }
    }

    private fun generateOpenAiCompatImage(
        base: String,
        model: String,
        lowerModel: String,
        apiKey: String?,
        prompt: String,
        aspectRatio: String
    ): ImageGenerationResult {
        val size = when (aspectRatio) {
            "16:9" -> "1792x1024"
            "9:16" -> "1024x1792"
            "4:3" -> "1024x1024"
            else -> "1024x1024"
        }
        val imageModel = when {
            lowerModel.contains("gpt-image") || lowerModel.contains("dall-e") ||
                lowerModel.contains("flux") || lowerModel.contains("image") || lowerModel.contains("sdxl") -> model
            base.contains("api.openai.com") -> "gpt-image-1"
            else -> model
        }
        val payload = JSONObject()
            .put("model", imageModel)
            .put("prompt", prompt)
            .put("n", 1)
            .put("size", size)
        if (!imageModel.contains("gpt-image")) {
            payload.put("response_format", "b64_json")
        }
        val req = Request.Builder()
            .url("$base/images/generations")
            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return ImageGenerationResult(
                    ok = false,
                    modelUsed = imageModel,
                    error = SecretRedactor.redactSecrets("Image ($imageModel): ${aiClient.mapMediaHttpError(resp.code, raw)}"),
                    httpStatus = resp.code
                )
            }
            aiClient.detectHttp200EmbeddedError(raw)?.let { embErr ->
                return ImageGenerationResult(false, modelUsed = imageModel, error = embErr, httpStatus = 200)
            }
            val root = JSONObject(raw)
            val first = root.optJSONArray("data")?.optJSONObject(0)
                ?: return ImageGenerationResult(false, modelUsed = imageModel, error = "Provider returned no image data.")
            val b64 = first.optString("b64_json")
            if (b64.isNotBlank()) {
                return ImageGenerationResult(
                    ok = true,
                    imageBytes = Base64.decode(b64, Base64.DEFAULT),
                    mimeType = "image/png",
                    caption = first.optString("revised_prompt"),
                    modelUsed = imageModel
                )
            }
            val url = first.optString("url")
            if (url.isNotBlank()) {
                val dlReq = Request.Builder().url(url).get().build()
                client.newCall(dlReq).execute().use { dlResp ->
                    if (!dlResp.isSuccessful) {
                        return ImageGenerationResult(false, modelUsed = imageModel, error = "Failed to download generated image (HTTP ${dlResp.code}).")
                    }
                    val bytes = dlResp.body?.bytes()
                        ?: return ImageGenerationResult(false, modelUsed = imageModel, error = "Downloaded image was empty.")
                    val mime = dlResp.header("Content-Type")?.substringBefore(";")?.ifBlank { "image/png" } ?: "image/png"
                    return ImageGenerationResult(ok = true, imageBytes = bytes, mimeType = mime, modelUsed = imageModel)
                }
            }
            return ImageGenerationResult(false, modelUsed = imageModel, error = "Image endpoint response contained neither b64_json nor url.")
        }
    }

    suspend fun generateVideo(
        provider: ProviderProfileEntity,
        apiKey: String?,
        prompt: String,
        outputDir: File,
        freeModelsOnly: Boolean,
        localOnly: Boolean,
        onStatus: (String) -> Unit = {}
    ): VideoGenerationResult = withContext(Dispatchers.IO) {
        val policyErr = aiClient.validateRoutingPolicy(provider, freeModelsOnly, localOnly)
        if (policyErr != null) {
            return@withContext VideoGenerationResult(ok = false, error = policyErr, blockedByLocalOnly = localOnly)
        }
        val base = aiClient.normalizeBaseUrl(provider.baseUrl)
        val model = aiClient.normalizeModelId(provider.modelId, provider.protocol)
        val lowerModel = model.lowercase()

        if (provider.protocol == "gemini" && lowerModel.contains("veo")) {
            return@withContext generateGeminiVeoVideo(base, model, apiKey.orEmpty(), prompt, outputDir, onStatus)
        }

        val looksVideoCapable = lowerModel.contains("veo") || lowerModel.contains("sora") ||
            lowerModel.contains("video") || lowerModel.contains("kling") ||
            lowerModel.contains("runway") || lowerModel.contains("luma")
        if (provider.protocol == "openai_compat" && looksVideoCapable) {
            return@withContext generateOpenAiCompatVideo(base, model, apiKey, prompt, outputDir, onStatus)
        }

        VideoGenerationResult(
            ok = false,
            modelUsed = model,
            error = "Selected model \"$model\" (${provider.vendor}) does not support video generation. Configure a video-capable model such as Gemini Veo (e.g. veo-2.0-generate-001) or a custom video generation API endpoint in Settings → AI Providers."
        )
    }

    private suspend fun generateGeminiVeoVideo(
        base: String,
        model: String,
        apiKey: String,
        prompt: String,
        outputDir: File,
        onStatus: (String) -> Unit
    ): VideoGenerationResult = runCatching {
        onStatus("Submitting video job to $model...")
        val url = "$base/models/$model:predictLongRunning?key=$apiKey"
        val payload = JSONObject()
            .put("instances", JSONArray().put(JSONObject().put("prompt", prompt)))
        val req = Request.Builder().url(url).post(payload.toString().toRequestBody(jsonMedia)).build()
        val operationName = client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@runCatching VideoGenerationResult(
                    false,
                    modelUsed = model,
                    error = SecretRedactor.redactSecrets("Veo ($model): ${aiClient.mapMediaHttpError(resp.code, raw)}"),
                    httpStatus = resp.code
                )
            }
            JSONObject(raw).optString("name")
        }
        if (operationName.isBlank()) {
            return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Veo did not return a job operation ID.")
        }

        val pollUrl = "$base/$operationName?key=$apiKey"
        repeat(30) { attempt ->
            onStatus("Rendering video on server... (${(attempt + 1) * 4}s)")
            delay(4000)
            val pollReq = Request.Builder().url(pollUrl).get().build()
            client.newCall(pollReq).execute().use { pollResp ->
                val raw = pollResp.body?.string().orEmpty()
                if (!pollResp.isSuccessful) {
                    return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Video poll HTTP ${pollResp.code}: ${raw.take(200)}")
                }
                val root = JSONObject(raw)
                if (root.optBoolean("done", false)) {
                    val err = root.optJSONObject("error")?.optString("message").orEmpty()
                    if (err.isNotBlank()) {
                        return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Veo render error: $err")
                    }
                    val samples = root.optJSONObject("response")
                        ?.optJSONObject("generateVideoResponse")
                        ?.optJSONArray("generatedSamples")
                    val videoUri = samples?.optJSONObject(0)
                        ?.optJSONObject("video")
                        ?.optString("uri").orEmpty()
                    if (videoUri.isBlank()) {
                        return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Video completed but no downloadable URI was returned.")
                    }
                    val sep = if (videoUri.contains("?")) "&" else "?"
                    val dlReq = Request.Builder().url("$videoUri${sep}key=$apiKey").get().build()
                    client.newCall(dlReq).execute().use { dlResp ->
                        if (!dlResp.isSuccessful) {
                            return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Failed to download video (HTTP ${dlResp.code}).")
                        }
                        val bytes = dlResp.body?.bytes()
                            ?: return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Video download was empty.")
                        outputDir.mkdirs()
                        val outFile = File(outputDir, "jarvis_video_${System.currentTimeMillis()}.mp4")
                        outFile.writeBytes(bytes)
                        return@runCatching VideoGenerationResult(ok = true, videoFile = outFile, modelUsed = model)
                    }
                }
            }
        }
        VideoGenerationResult(false, modelUsed = model, error = "Video generation timed out after 120 seconds.")
    }.getOrElse { e ->
        VideoGenerationResult(false, modelUsed = model, error = "Video generation failed: ${e.localizedMessage ?: "network error"}")
    }

    private suspend fun generateOpenAiCompatVideo(
        base: String,
        model: String,
        apiKey: String?,
        prompt: String,
        outputDir: File,
        onStatus: (String) -> Unit
    ): VideoGenerationResult = runCatching {
        onStatus("Submitting video job to $model...")
        val payload = JSONObject()
            .put("model", model)
            .put("prompt", prompt)
        val req = Request.Builder()
            .url("$base/videos/generations")
            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@runCatching VideoGenerationResult(
                    false,
                    modelUsed = model,
                    error = SecretRedactor.redactSecrets("Video endpoint HTTP ${resp.code}: ${raw.take(220)}"),
                    httpStatus = resp.code
                )
            }
            val root = JSONObject(raw)
            val videoUrl = root.optString("url").ifBlank {
                root.optJSONArray("data")?.optJSONObject(0)?.optString("url").orEmpty()
            }
            if (videoUrl.isBlank()) {
                return@runCatching VideoGenerationResult(
                    false,
                    modelUsed = model,
                    error = "Video job submitted (no direct MP4 URL returned yet). Response: ${raw.take(180)}"
                )
            }
            onStatus("Downloading generated MP4...")
            val dlReq = Request.Builder().url(videoUrl).get().build()
            client.newCall(dlReq).execute().use { dlResp ->
                if (!dlResp.isSuccessful) {
                    return@runCatching VideoGenerationResult(false, modelUsed = model, error = "Failed to download MP4 (HTTP ${dlResp.code}).")
                }
                val bytes = dlResp.body?.bytes()
                    ?: return@runCatching VideoGenerationResult(false, modelUsed = model, error = "MP4 download was empty.")
                outputDir.mkdirs()
                val outFile = File(outputDir, "jarvis_video_${System.currentTimeMillis()}.mp4")
                outFile.writeBytes(bytes)
                VideoGenerationResult(ok = true, videoFile = outFile, modelUsed = model)
            }
        }
    }.getOrElse { e ->
        VideoGenerationResult(false, modelUsed = model, error = "Video generation failed: ${e.localizedMessage ?: "network error"}")
    }
}
