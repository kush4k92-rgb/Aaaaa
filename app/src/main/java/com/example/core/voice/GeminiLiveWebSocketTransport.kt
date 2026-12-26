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
 * Route A WebSocket transport for Gemini Live (`BidiGenerateContent`).
 * - Decodes BOTH Text AND Binary (`ByteString` UTF-8) WebSocket frames so Gemini Live
 *   `setupComplete`, audio chunks, transcripts, and tool calls are never silently dropped.
 * - Locked strictly to `config.modelId`, `config.voiceName`, and `config.apiKey`.
 * - Supports `clientContent` typed text messages inside an active live voice session.
 * - Supports `sessionResumption` handles when provided by the server.
 * - Sends keep-alive WebSocket pings every 15 seconds.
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
    @Volatile
    private var serverVadEnabled: Boolean = true
    @Volatile
    var lastSentResumptionHandle: String? = null
        private set

    private val userTranscriptBuf = StringBuilder()
    private val assistantTranscriptBuf = StringBuilder()

    internal fun isSetupReady(): Boolean = setupReady.get()
    internal fun isServerVadEnabled(): Boolean = serverVadEnabled

    override suspend fun connect(config: TransportSessionConfig) {
        disconnect()
        closedByCaller.set(false)
        setupReady.set(false)
        currentConfig = config
        serverVadEnabled = true
        lastSentResumptionHandle = config.resumptionHandle?.takeIf { it.isNotBlank() }
        synchronized(userTranscriptBuf) { userTranscriptBuf.clear() }
        synchronized(assistantTranscriptBuf) { assistantTranscriptBuf.clear() }

        val cleanModel = normalizeGeminiModel(config.modelId)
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
        setupCompleteDeferred = deferred

        val url = buildWebSocketUrl(config.baseUrl, config.apiKey)
        val req = Request.Builder().url(url).build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupPayload = buildSetupPayload(config)
                webSocket.send(setupPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingJson(text)
            }

            // CRITICAL: Gemini Live frequently sends JSON frames as Binary ByteString frames!
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleIncomingJson(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                setupReady.set(false)
                if (!closedByCaller.get()) {
                    flushPendingTranscripts()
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

        // Await setupComplete before returning so caller streams audio only once server confirms readiness.
        val confirmed = withTimeoutOrNull(SETUP_TIMEOUT_MS) { deferred.await() }
        if (confirmed == null && !closedByCaller.get() && !setupReady.get()) {
            _events.tryEmit(
                TransportEvent.Error(
                    VoiceError.RequestTimeout(
                        provider = config.providerLabel,
                        failedStage = "Live WebSocket",
                        lockedModelId = cleanModel,
                        detail = "Gemini Live setupComplete timed out after ${SETUP_TIMEOUT_MS / 1000}s"
                    )
                )
            )
            runCatching { webSocket?.cancel() }
            webSocket = null
        }
    }

    internal fun handleIncomingFrameForTest(bytes: ByteString) {
        handleIncomingJson(bytes.utf8())
    }

    internal fun handleIncomingJson(raw: String) {
        val cleanRaw = raw.trim()
        if (cleanRaw.isEmpty()) return
        val root = runCatching { JSONObject(cleanRaw) }.getOrNull() ?: return

        if (root.has("error")) {
            val errObj = root.optJSONObject("error")
            val code = errObj?.optInt("code", 0) ?: 0
            val msg = errObj?.optString("message").orEmpty().ifBlank { cleanRaw }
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

        if (root.has("sessionResumptionUpdate")) {
            val res = root.optJSONObject("sessionResumptionUpdate")
            val newHandle = res?.optString("newHandle").orEmpty()
            val resumable = res?.optBoolean("resumable", false) ?: false
            if (newHandle.isNotBlank()) {
                _events.tryEmit(TransportEvent.ResumptionHandle(newHandle, resumable))
            }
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
                    _events.tryEmit(TransportEvent.AssistantTranscript(txt.trim(), isFinal = false))
                }
            }
        }

        if (serverContent.optBoolean("interrupted", false)) {
            flushPendingTranscripts()
            _events.tryEmit(TransportEvent.Interrupted)
        }

        if (serverContent.optBoolean("turnComplete", false)) {
            flushPendingTranscripts()
            _events.tryEmit(TransportEvent.TurnComplete)
        }
    }

    private fun flushPendingTranscripts() {
        val uFinal = flushBuffer(userTranscriptBuf)
        if (uFinal.isNotEmpty()) _events.tryEmit(TransportEvent.UserTranscript(uFinal, isFinal = true))
        val aFinal = flushBuffer(assistantTranscriptBuf)
        if (aFinal.isNotEmpty()) _events.tryEmit(TransportEvent.AssistantTranscript(aFinal, isFinal = true))
    }

    override suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int) {
        if (!setupReady.get() || pcm16.isEmpty()) return
        val ws = webSocket ?: return
        val effectiveBytes = if (sampleRateHz == 16000) {
            pcm16
        } else {
            AudioCapturePlaybackEngine.resamplePcm16(pcm16, sampleRateHz, 16000)
        }
        val b64 = Base64.encodeToString(effectiveBytes, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", b64)
            )
        )
        runCatching { ws.send(msg.toString()) }
    }

    override suspend fun sendTextMessage(text: String) {
        val clean = text.trim()
        if (!setupReady.get() || clean.isEmpty()) return
        val ws = webSocket ?: return
        val payload = buildClientContentTextPayload(clean)
        runCatching { ws.send(payload.toString()) }
    }

    override suspend fun signalEndOfUserTurn() {
        // When server-side automaticActivityDetection (server VAD) is enabled, never emit a
        // competing client-side audioStreamEnd / turn-commit event that conflicts with server VAD.
        if (serverVadEnabled) return
        sendAudioStreamEnd()
    }

    internal suspend fun sendAudioStreamEnd() {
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
        // Gemini Live handles barge-in server-side via continuous audio stream;
        // local AudioTrack flush occurs immediately inside AudioCapturePlaybackEngine.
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
        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-latest"
        const val SETUP_TIMEOUT_MS = 12_000L
        const val PING_INTERVAL_SECONDS = 15L

        val CORE_GEMINI_LIVE_VOICES: List<String> = listOf(
            "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr"
        )

        /**
         * Resolves a Gemini Live voice name safely to avoid WebSocket 1007 rejections.
         * - Migrates legacy/OpenAI voice names (Onyx -> Charon, Echo -> Puck, Alloy/Nova/Shimmer -> Kore).
         * - Prefers the broadly supported 8 core Gemini Live voices unless an extended voice is
         *   explicitly confirmed supported by the active model.
         */
        fun resolveGeminiLiveVoice(
            rawVoice: String?,
            @Suppress("UNUSED_PARAMETER") modelId: String = "",
            confirmedExtendedVoices: Set<String> = emptySet()
        ): String {
            val clean = rawVoice.orEmpty().removePrefix("api_").trim()
            CORE_GEMINI_LIVE_VOICES.firstOrNull { it.equals(clean, ignoreCase = true) }?.let { return it }
            if (confirmedExtendedVoices.any { it.equals(clean, ignoreCase = true) }) {
                confirmedExtendedVoices.first { it.equals(clean, ignoreCase = true) }.let { return it }
            }
            return when (clean.lowercase()) {
                "onyx", "algenib" -> "Charon"
                "echo" -> "Puck"
                "enceladus" -> "Orus"
                "ash", "verse", "ballad", "fable" -> "Fenrir"
                "autonoe" -> "Aoede"
                "callirrhoe" -> "Leda"
                "alloy", "nova", "shimmer", "coral", "sage", "marin", "cedar" -> "Kore"
                else -> "Kore"
            }
        }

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

        internal fun buildClientContentTextPayload(text: String): JSONObject = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text)))
                    )
                )
                .put("turnComplete", true)
        )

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
                                    JSONObject().put(
                                        "voiceName",
                                        resolveGeminiLiveVoice(
                                            rawVoice = config.voiceName,
                                            modelId = cleanModel
                                        )
                                    )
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
                            .put("silenceDurationMs", config.serverVadSilenceMs.coerceIn(700, 1800))
                    )
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", config.systemInstruction)))
                )

            if (!config.resumptionHandle.isNullOrBlank()) {
                setup.put("sessionResumption", JSONObject().put("handle", config.resumptionHandle))
            } else {
                setup.put("sessionResumption", JSONObject())
            }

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
