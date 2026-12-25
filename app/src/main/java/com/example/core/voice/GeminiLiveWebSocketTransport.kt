package com.example.core.voice

import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Route A WebSocket transport for Gemini Live (`BidiGenerateContent`).
 * - Locked strictly to `config.modelId` and `config.apiKey` (ZERO model switching or fallback).
 * - Awaits `setupComplete` before streaming any PCM16 microphone audio.
 * - Sends keep-alive WebSocket pings every 20 seconds.
 */
class GeminiLiveWebSocketTransport(
    private val okHttpClient: OkHttpClient = defaultWebSocketClient()
) : AudioTransport {

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 128)
    override val events: Flow<TransportEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var currentConfig: TransportSessionConfig? = null
    @Volatile
    private var setupCompleteDeferred: CompletableDeferred<Boolean>? = null

    private val setupReady = AtomicBoolean(false)
    private val closedByCaller = AtomicBoolean(false)

    private val userTranscriptBuf = StringBuilder()
    private val assistantTranscriptBuf = StringBuilder()

    internal fun isSetupReady(): Boolean = setupReady.get()

    override suspend fun connect(config: TransportSessionConfig) {
        disconnect()
        closedByCaller.set(false)
        setupReady.set(false)
        currentConfig = config
        synchronized(userTranscriptBuf) { userTranscriptBuf.clear() }
        synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.clear() }

        val cleanModel = normalizeGeminiModel(config.modelId)
        if (cleanModel.isBlank()) {
            _events.tryEmit(TransportEvent.Error(VoiceError.SlotNotConfigured(VoiceSlotType.LIVE_VOICE.displayTitle)))
            return
        }
        if (config.apiKey.isBlank()) {
            _events.tryEmit(TransportEvent.Error(VoiceError.AuthenticationFailed(config.providerLabel, 401)))
            return
        }

        val deferred = CompletableDeferred<Boolean>()
        setupCompleteDeferred = deferred

        val url = buildWebSocketUrl(config.baseUrl, config.apiKey)
        val req = Request.Builder().url(url).build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupPayload = buildSetupPayload(config)
                ws.send(setupPayload.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleIncomingJson(text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, reason)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                setupReady.set(false)
                if (!closedByCaller.get()) {
                    val flushU = flushBuffer(userTranscriptBuf)
                    if (flushU.isNotEmpty()) _events.tryEmit(TransportEvent.UserTranscript(flushU, true))
                    val flushA = flushBuffer(assistantTranscriptBuf)
                    if (flushA.isNotEmpty()) _events.tryEmit(TransportEvent.AssistantTranscript(flushA, true))

                    if (code != 1000) {
                        _events.tryEmit(
                            TransportEvent.Error(
                                VoiceErrorParser.fromWebSocketClose(
                                    closeCode = code,
                                    reason = reason,
                                    providerLabel = config.providerLabel,
                                    slotType = VoiceSlotType.LIVE_VOICE,
                                    modelId = cleanModel
                                )
                            )
                        )
                    }
                    _events.tryEmit(TransportEvent.Disconnected(code, reason))
                }
                deferred.complete(false)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                setupReady.set(false)
                if (!closedByCaller.get()) {
                    val err = if (response != null && response.code >= 400) {
                        val bodyText = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                        VoiceErrorParser.fromHttp(
                            code = response.code,
                            rawBody = bodyText,
                            providerLabel = config.providerLabel,
                            slotType = VoiceSlotType.LIVE_VOICE,
                            modelId = cleanModel,
                            retryAfterHeader = response.header("Retry-After")
                        )
                    } else {
                        VoiceErrorParser.fromThrowable(t, config.providerLabel)
                    }
                    _events.tryEmit(TransportEvent.Error(err))
                    _events.tryEmit(TransportEvent.Disconnected(response?.code ?: -1, err.userMessage))
                }
                deferred.complete(false)
            }
        })

        // Await setupComplete before returning so caller streams audio only once server confirms readiness.
        val confirmed = withTimeoutOrNull(SETUP_TIMEOUT_MS) { deferred.await() }
        if (confirmed == null && !closedByCaller.get() && !setupReady.get()) {
            _events.tryEmit(
                TransportEvent.Error(
                    VoiceError.NetworkDisconnected("Gemini Live setup timed out")
                )
            )
            runCatching { webSocket?.cancel() }
            webSocket = null
        }
    }

    private fun handleIncomingJson(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (root.has("error")) {
            val errObj = root.optJSONObject("error")
            val code = errObj?.optInt("code", 0) ?: 0
            val msg = errObj?.optString("message").orEmpty().ifBlank { raw }
            val cfg = currentConfig
            val voiceErr = VoiceErrorParser.fromHttp(
                code = if (code > 0) code else 500,
                rawBody = msg,
                providerLabel = cfg?.providerLabel ?: "Gemini",
                slotType = VoiceSlotType.LIVE_VOICE,
                modelId = cfg?.modelId.orEmpty()
            )
            _events.tryEmit(TransportEvent.Error(voiceErr))
            setupCompleteDeferred?.complete(false)
            return
        }

        if (root.has("setupComplete")) {
            setupReady.set(true)
            setupCompleteDeferred?.complete(true)
            _events.tryEmit(TransportEvent.Connected)
            return
        }

        if (root.has("toolCall")) {
            val calls = root.optJSONObject("toolCall")?.optJSONArray("functionCalls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    val c = calls.optJSONObject(i) ?: continue
                    val callId = c.optString("id").ifBlank { "call_$i" }
                    val name = c.optString("name").trim()
                    val argsObj = c.optJSONObject("args")
                    val argsMap = linkedMapOf<String, String>()
                    if (argsObj != null) {
                        val keys = argsObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            argsMap[k] = argsObj.opt(k)?.toString().orEmpty()
                        }
                    }
                    if (name.isNotBlank()) {
                        _events.tryEmit(TransportEvent.ToolCall(callId, name, argsMap))
                    }
                }
            }
        }

        val serverContent = root.optJSONObject("serverContent") ?: return

        val inputTx = serverContent.optJSONObject("inputTranscription")?.optString("text").orEmpty()
        if (inputTx.isNotBlank()) {
            appendChunk(userTranscriptBuf, inputTx)
            _events.tryEmit(TransportEvent.UserTranscript(inputTx.trim(), isFinal = false))
        }

        val outputTx = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
        if (outputTx.isNotBlank()) {
            appendChunk(assistantTranscriptBuf, outputTx)
            _events.tryEmit(TransportEvent.AssistantTranscript(outputTx.trim(), isFinal = false))
        }

        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val inline = p.optJSONObject("inlineData") ?: p.optJSONObject("inline_data")
                if (inline != null) {
                    val mime = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }
                    val data = inline.optString("data")
                    if (data.isNotBlank() && mime.contains("audio", ignoreCase = true)) {
                        val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val sampleRate = parseSampleRate(mime, defaultRate = 24000)
                            _events.tryEmit(TransportEvent.AudioChunk(bytes, sampleRate))
                        }
                    }
                }
                val txt = p.optString("text").orEmpty()
                if (txt.isNotBlank() && outputTx.isBlank()) {
                    appendChunk(assistantTranscriptBuf, txt)
                }
            }
        }

        if (serverContent.optBoolean("interrupted", false)) {
            val uFinal = flushBuffer(userTranscriptBuf)
            if (uFinal.isNotEmpty()) _events.tryEmit(TransportEvent.UserTranscript(uFinal, isFinal = true))
            val aFinal = flushBuffer(assistantTranscriptBuf)
            if (aFinal.isNotEmpty()) _events.tryEmit(TransportEvent.AssistantTranscript(aFinal, isFinal = true))
            _events.tryEmit(TransportEvent.Interrupted)
        }

        if (serverContent.optBoolean("turnComplete", false)) {
            val uFinal = flushBuffer(userTranscriptBuf)
            if (uFinal.isNotEmpty()) _events.tryEmit(TransportEvent.UserTranscript(uFinal, isFinal = true))
            val aFinal = flushBuffer(assistantTranscriptBuf)
            if (aFinal.isNotEmpty()) _events.tryEmit(TransportEvent.AssistantTranscript(aFinal, isFinal = true))
            _events.tryEmit(TransportEvent.TurnComplete)
        }
    }

    override suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int) {
        if (!setupReady.get() || pcm16.isEmpty()) return
        val ws = webSocket ?: return
        val b64 = Base64.encodeToString(pcm16, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "mediaChunks",
                JSONArray().put(
                    JSONObject()
                        .put("mimeType", "audio/pcm;rate=$sampleRateHz")
                        .put("data", b64)
                )
            )
        )
        runCatching { ws.send(msg.toString()) }
    }

    override suspend fun signalEndOfUserTurn() {
        if (!setupReady.get()) return
        val ws = webSocket ?: return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audioStreamEnd", true)
        )
        runCatching { ws.send(msg.toString()) }
    }

    override suspend fun sendToolResult(callId: String, name: String, resultJson: String) {
        val ws = webSocket ?: return
        val responseObj = runCatching { JSONObject(resultJson) }
            .getOrElse { JSONObject().put("result", resultJson) }
        val payload = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", name)
                        .put("response", responseObj)
                )
            )
        )
        runCatching { ws.send(payload.toString()) }
    }

    override suspend fun cancelCurrentResponse() {
        // Gemini Live handles server-side barge-in via continuous user audio stream;
        // local playback flush occurs inside AudioCapturePlaybackEngine.
    }

    override suspend fun disconnect() {
        closedByCaller.set(true)
        setupReady.set(false)
        setupCompleteDeferred?.complete(false)
        setupCompleteDeferred = null
        synchronized(userTranscriptBuf) { userTranscriptBuf.clear() }
        synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.clear() }
        runCatching { webSocket?.close(1000, "Session ended") }
        webSocket = null
        currentConfig = null
    }

    private fun appendChunk(buf: StringBuilder, chunk: String) {
        val clean = chunk.trim()
        if (clean.isEmpty()) return
        synchronized(buf) {
            if (buf.isNotEmpty() && !buf.endsWith(" ") && !chunk.startsWith(" ")) {
                buf.append(' ')
            }
            buf.append(clean)
        }
    }

    private fun flushBuffer(buf: StringBuilder): String = synchronized(buf) {
        val out = buf.toString().trim()
        buf.clear()
        out
    }

    companion object {
        const val SETUP_TIMEOUT_MS = 12_000L
        const val PING_INTERVAL_SECONDS = 20L

        fun defaultWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .build()

        internal fun normalizeGeminiModel(raw: String): String {
            var clean = raw.trim().trimStart('/')
            while (clean.startsWith("models/", ignoreCase = true)) {
                clean = clean.substringAfter("/").trimStart('/')
            }
            return clean
        }

        internal fun buildWebSocketUrl(baseUrl: String, apiKey: String): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val version = if (cleanBase.contains("/v1alpha", ignoreCase = true)) "v1alpha" else "v1beta"
            return "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.$version.GenerativeService.BidiGenerateContent?key=$apiKey"
        }

        internal fun parseSampleRate(mimeType: String, defaultRate: Int): Int {
            val match = Regex("rate=(\\d+)").find(mimeType)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: defaultRate
        }

        internal fun buildSetupPayload(config: TransportSessionConfig): JSONObject {
            val cleanModel = normalizeGeminiModel(config.modelId)
            val fullModel = "models/$cleanModel"
            val setup = JSONObject()
                .put("model", fullModel)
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
                                    JSONObject().put("voiceName", config.voiceName.ifBlank { "Kore" })
                                )
                            )
                        )
                )
                .put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                            .put("prefixPaddingMs", 300)
                            .put("silenceDurationMs", config.serverVadSilenceMs.coerceIn(1200, 3000))
                    )
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", config.systemInstruction)))
                )

            if (config.tools.isNotEmpty()) {
                val decls = JSONArray()
                for (tool in config.tools) {
                    val params = runCatching { JSONObject(tool.parametersJson) }
                        .getOrElse { JSONObject().put("type", "OBJECT").put("properties", JSONObject()) }
                    decls.put(
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", params)
                    )
                }
                setup.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
            }

            return JSONObject().put("setup", setup)
        }
    }
}
