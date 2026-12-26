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
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Route A WebSocket transport for OpenAI Realtime API (and compatible realtime endpoints).
 * - Decodes BOTH Text AND Binary (`ByteString` UTF-8) WebSocket frames.
 * - Locked strictly to `config.modelId`, `config.voiceName`, `config.baseUrl`, and `config.apiKey`.
 * - Sends `Authorization: Bearer` + `OpenAI-Beta: realtime=v1` and waits for `session.updated`
 *   (also observing `session.created`).
 * - Resamples 16kHz -> 24kHz PCM16 automatically if capture rate differs.
 * - Supports typed text input via `conversation.item.create` + `response.create`.
 */
class OpenAiRealtimeWebSocketTransport(
    private val okHttpClient: OkHttpClient = defaultWebSocketClient()
) : AudioTransport {

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 128)
    override val events: Flow<TransportEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var currentConfig: TransportSessionConfig? = null
    @Volatile
    private var sessionUpdatedDeferred: CompletableDeferred<Boolean>? = null

    private val sessionReady = AtomicBoolean(false)
    private val closedByCaller = AtomicBoolean(false)
    private val assistantTranscriptBuf = StringBuilder()

    internal fun isSessionReady(): Boolean = sessionReady.get()

    override suspend fun connect(config: TransportSessionConfig) {
        disconnect()
        closedByCaller.set(false)
        sessionReady.set(false)
        currentConfig = config
        synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.clear() }

        val cleanModel = config.modelId.trim()
        if (cleanModel.isBlank()) {
            _events.tryEmit(TransportEvent.Error(VoiceError.SlotNotConfigured(VoiceSlotType.LIVE_VOICE.displayTitle)))
            return
        }
        if (config.apiKey.isBlank()) {
            _events.tryEmit(
                TransportEvent.Error(
                    VoiceError.AuthenticationFailed(
                        provider = config.providerLabel,
                        code = 401,
                        failedStage = "Live WebSocket",
                        lockedModelId = cleanModel
                    )
                )
            )
            return
        }

        val deferred = CompletableDeferred<Boolean>()
        sessionUpdatedDeferred = deferred

        val url = buildRealtimeUrl(config.baseUrl, cleanModel)
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
            .addHeader("OpenAI-Beta", "realtime=v1")
            .build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val update = buildSessionUpdatePayload(config)
                webSocket.send(update.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleIncomingJson(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                sessionReady.set(false)
                if (!closedByCaller.get()) {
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

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                sessionReady.set(false)
                if (!closedByCaller.get()) {
                    val err = if (response != null && response.code >= 400) {
                        val body = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                        VoiceErrorParser.fromHttp(
                            code = response.code,
                            rawBody = body,
                            providerLabel = config.providerLabel,
                            slotType = VoiceSlotType.LIVE_VOICE,
                            modelId = cleanModel,
                            retryAfterHeader = response.header("Retry-After")
                        )
                    } else {
                        VoiceErrorParser.fromThrowable(
                            t = t,
                            providerLabel = config.providerLabel,
                            failedStage = "Live WebSocket",
                            lockedModelId = cleanModel
                        )
                    }
                    _events.tryEmit(TransportEvent.Error(err))
                    _events.tryEmit(TransportEvent.Disconnected(response?.code ?: -1, err.userMessage))
                }
                deferred.complete(false)
            }
        })

        val confirmed = withTimeoutOrNull(SESSION_TIMEOUT_MS) { deferred.await() }
        if (confirmed == null && !closedByCaller.get() && !sessionReady.get()) {
            _events.tryEmit(
                TransportEvent.Error(
                    VoiceError.RequestTimeout(
                        provider = config.providerLabel,
                        failedStage = "Live WebSocket",
                        lockedModelId = cleanModel,
                        detail = "OpenAI Realtime session.updated timed out after ${SESSION_TIMEOUT_MS / 1000}s"
                    )
                )
            )
            runCatching { webSocket?.cancel() }
            webSocket = null
        }
    }

    internal fun handleIncomingJson(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) return
        val root = runCatching { JSONObject(clean) }.getOrNull() ?: return
        val type = root.optString("type")
        val cfg = currentConfig

        when (type) {
            "session.created" -> {
                // Session exists; wait for session.updated to confirm our locked voice/format/tools.
            }
            "session.updated" -> {
                sessionReady.set(true)
                sessionUpdatedDeferred?.complete(true)
                _events.tryEmit(TransportEvent.Connected)
            }
            "response.audio.delta" -> {
                val delta = root.optString("delta")
                if (delta.isNotBlank()) {
                    val bytes = runCatching { Base64.decode(delta, Base64.DEFAULT) }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        _events.tryEmit(TransportEvent.AudioChunk(bytes, 24000))
                    }
                }
            }
            "response.audio_transcript.delta" -> {
                val delta = root.optString("delta")
                if (delta.isNotBlank()) {
                    synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.append(delta) }
                    _events.tryEmit(TransportEvent.AssistantTranscript(delta, isFinal = false))
                }
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val tx = root.optString("transcript").trim()
                if (tx.isNotBlank()) {
                    _events.tryEmit(TransportEvent.UserTranscript(tx, isFinal = true))
                }
            }
            "response.function_call_arguments.done" -> {
                val callId = root.optString("call_id").ifBlank { "call_0" }
                val name = root.optString("name").trim()
                val argsRaw = root.optString("arguments").ifBlank { "{}" }
                val argsMap = linkedMapOf<String, String>()
                runCatching {
                    val obj = JSONObject(argsRaw)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        argsMap[k] = obj.opt(k)?.toString().orEmpty()
                    }
                }
                if (name.isNotBlank()) {
                    _events.tryEmit(TransportEvent.ToolCall(callId, name, argsMap))
                }
            }
            "input_audio_buffer.speech_started" -> {
                _events.tryEmit(TransportEvent.Interrupted)
            }
            "response.done" -> {
                val finalAssistant = synchronized(assistantTranscriptBuf) {
                    val s = assistantTranscriptBuf.toString().trim()
                    assistantTranscriptBuf.clear()
                    s
                }
                if (finalAssistant.isNotEmpty()) {
                    _events.tryEmit(TransportEvent.AssistantTranscript(finalAssistant, isFinal = true))
                }
                _events.tryEmit(TransportEvent.TurnComplete)
            }
            "error" -> {
                val errObj = root.optJSONObject("error")
                val errMsg = errObj?.optString("message").orEmpty().ifBlank { clean }
                val lower = errMsg.lowercase()
                val voiceErr = when {
                    lower.contains("rate_limit") || lower.contains("quota") || lower.contains("429") ->
                        VoiceError.QuotaExceeded(
                            provider = cfg?.providerLabel ?: "OpenAI",
                            failedStage = "Live WebSocket",
                            lockedModelId = cfg?.modelId.orEmpty()
                        )
                    lower.contains("invalid_api_key") || lower.contains("unauthorized") ->
                        VoiceError.AuthenticationFailed(
                            provider = cfg?.providerLabel ?: "OpenAI",
                            code = 401,
                            failedStage = "Live WebSocket",
                            lockedModelId = cfg?.modelId.orEmpty()
                        )
                    lower.contains("model") && (lower.contains("not found") || lower.contains("invalid") || lower.contains("does not exist")) ->
                        VoiceError.EndpointIncompatible(
                            slotName = VoiceSlotType.LIVE_VOICE.displayTitle,
                            modelId = cfg?.modelId.orEmpty(),
                            detail = errMsg,
                            failedStage = "Live WebSocket"
                        )
                    else -> VoiceError.ProtocolError(
                        code = 0,
                        detail = errMsg,
                        failedStage = "Live WebSocket",
                        lockedModelId = cfg?.modelId.orEmpty()
                    )
                }
                _events.tryEmit(TransportEvent.Error(voiceErr))
                sessionUpdatedDeferred?.complete(false)
            }
        }
    }

    override suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int) {
        if (!sessionReady.get() || pcm16.isEmpty()) return
        val ws = webSocket ?: return
        val pcm24k = if (sampleRateHz == 24000) {
            pcm16
        } else {
            AudioCapturePlaybackEngine.resamplePcm16(pcm16, sampleRateHz, 24000)
        }
        val b64 = Base64.encodeToString(pcm24k, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("type", "input_audio_buffer.append")
            .put("audio", b64)
        runCatching { ws.send(payload.toString()) }
    }

    override suspend fun sendTextMessage(text: String) {
        val clean = text.trim()
        if (!sessionReady.get() || clean.isEmpty()) return
        val ws = webSocket ?: return
        val item = JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "message")
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "input_text")
                                .put("text", clean)
                        )
                    )
            )
        runCatching { ws.send(item.toString()) }
        runCatching { ws.send(JSONObject().put("type", "response.create").toString()) }
    }

    override suspend fun signalEndOfUserTurn() {
        if (!sessionReady.get()) return
        val ws = webSocket ?: return
        runCatching { ws.send(JSONObject().put("type", "input_audio_buffer.commit").toString()) }
        runCatching { ws.send(JSONObject().put("type", "response.create").toString()) }
    }

    override suspend fun sendToolResult(callId: String, name: String, resultJson: String) {
        val ws = webSocket ?: return
        val itemPayload = JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "function_call_output")
                    .put("call_id", callId)
                    .put("output", resultJson)
            )
        runCatching { ws.send(itemPayload.toString()) }
        runCatching { ws.send(JSONObject().put("type", "response.create").toString()) }
    }

    override suspend fun cancelCurrentResponse() {
        val ws = webSocket ?: return
        runCatching { ws.send(JSONObject().put("type", "response.cancel").toString()) }
    }

    override suspend fun disconnect() {
        closedByCaller.set(true)
        sessionReady.set(false)
        sessionUpdatedDeferred?.complete(false)
        sessionUpdatedDeferred = null
        synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.clear() }
        runCatching { webSocket?.close(1000, "Session ended") }
        webSocket = null
        currentConfig = null
    }

    companion object {
        const val SESSION_TIMEOUT_MS = 12_000L
        const val PING_INTERVAL_SECONDS = 15L

        fun defaultWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .build()

        internal fun buildRealtimeUrl(baseUrl: String, modelId: String): String {
            var clean = baseUrl.trim().trimEnd('/')
                .replaceFirst("https://", "wss://")
                .replaceFirst("http://", "ws://")
            val suffixes = listOf("/realtime", "/chat/completions", "/responses", "/models")
            for (s in suffixes) {
                if (clean.endsWith(s, ignoreCase = true)) {
                    clean = clean.dropLast(s.length).trimEnd('/')
                }
            }
            clean = clean.replace(Regex("/v1/v1(?=/|$)", RegexOption.IGNORE_CASE), "/v1").trimEnd('/')
            val root = if (clean.isBlank()) "wss://api.openai.com/v1" else clean
            val encodedModel = java.net.URLEncoder.encode(modelId.trim(), "UTF-8")
            return "$root/realtime?model=$encodedModel"
        }

        internal fun buildSessionUpdatePayload(config: TransportSessionConfig): JSONObject {
            val session = JSONObject()
                .put("modalities", JSONArray().put("audio").put("text"))
                .put("voice", VoiceSanitizer.sanitizeOpenAiVoice(config.voiceName, realtimeOnly = true))
                .put("instructions", config.systemInstruction)
                .put("input_audio_format", "pcm16")
                .put("output_audio_format", "pcm16")
                .put("input_audio_transcription", JSONObject().put("model", "whisper-1"))
                .put(
                    "turn_detection",
                    JSONObject()
                        .put("type", "server_vad")
                        .put("silence_duration_ms", config.serverVadSilenceMs.coerceIn(650, 1800))
                        .put("prefix_padding_ms", 300)
                )

            if (config.tools.isNotEmpty()) {
                val toolsArr = JSONArray()
                for (tool in config.tools) {
                    val params = runCatching { JSONObject(tool.parametersJson) }
                        .getOrElse { JSONObject().put("type", "object").put("properties", JSONObject()) }
                    toolsArr.put(
                        JSONObject()
                            .put("type", "function")
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", params)
                    )
                }
                session.put("tools", toolsArr)
            }

            return JSONObject()
                .put("type", "session.update")
                .put("session", session)
        }
    }
}
