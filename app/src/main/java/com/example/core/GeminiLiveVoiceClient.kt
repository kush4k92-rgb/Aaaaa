package com.example.core

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

typealias LiveToolCallHandler = (
    callId: String,
    toolName: String,
    args: Map<String, String>,
    respond: (resultText: String) -> Unit
) -> Unit

/**
 * Persistent Real-Time Native Live Audio WebSocket client for Gemini Live (BidiGenerateContent)
 * and OpenAI Realtime API.
 * - Streams 16kHz Mono PCM16 mic input continuously with AcousticEchoCanceler + NoiseSuppressor.
 * - Uses Gemini Live native server-side automaticActivityDetection (patient LOW sensitivity,
 *   ~1700ms pause tolerance) — zero rigid 15s turn cut-off watchdogs!
 * - Plays incoming 24kHz PCM16 audio chunks immediately via low-latency AudioTrack (MODE_STREAM)
 *   with instant barge-in flush when the user speaks.
 * - Registers core JARVIS tools in setup.tools[].functionDeclarations and round-trips
 *   toolCall -> LiveToolCallHandler -> toolResponse over the SAME WebSocket.
 * - Locks the confirmed native audio model and silently reconnects the EXACT SAME model
 *   (gentle 1s–2s retry) if the mobile network blips — never switches models mid-session.
 */
class GeminiLiveVoiceClient(
    private val onStateChanged: (status: String, isSpeaking: Boolean, isError: Boolean) -> Unit,
    private val onTranscript: (text: String) -> Unit,
    private val onUserTranscript: ((text: String) -> Unit)? = null,
    private val onAssistantTranscript: ((text: String) -> Unit)? = null,
    private val onAudioLevel: ((Float) -> Unit)? = null,
    private val onToolCall: LiveToolCallHandler? = null,
    private val onLiveUnavailable: ((reason: String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // keep WebSocket open indefinitely
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var externalScope: CoroutineScope? = null
    private fun activeScope(): CoroutineScope = externalScope ?: scope

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null
    private var captureJob: Job? = null
    private var reconnectJob: Job? = null
    private var setupWatchdogJob: Job? = null

    private val running = AtomicBoolean(false)
    private val userStopped = AtomicBoolean(false)
    private val isPlayingAudio = AtomicBoolean(false)
    private val setupCompleteReceived = AtomicBoolean(false)
    private val modelLockedForSession = AtomicBoolean(false)
    private val initialFallbackAttempted = AtomicBoolean(false)
    private val unavailableEmitted = AtomicBoolean(false)
    private val retryCount = AtomicInteger(0)

    private val userTranscriptBuffer = StringBuilder()
    private val assistantTranscriptBuffer = StringBuilder()

    @Volatile
    var lockedModelId: String = ""
        private set

    private var lastConnectAction: (() -> Unit)? = null

    val isActive: Boolean get() = running.get()

    internal fun isStreamingAllowed(): Boolean = setupCompleteReceived.get()

    fun attachScope(scopeOverride: CoroutineScope?) {
        externalScope = scopeOverride
    }

    fun startGeminiLive(
        modelId: String,
        apiKey: String,
        voiceName: String = "Kore",
        systemInstruction: String = DEFAULT_SYSTEM_INSTRUCTION
    ) {
        stop()
        userStopped.set(false)
        setupCompleteReceived.set(false)
        modelLockedForSession.set(false)
        initialFallbackAttempted.set(false)
        unavailableEmitted.set(false)
        retryCount.set(0)
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        synchronized(assistantTranscriptBuffer) { assistantTranscriptBuffer.clear() }

        val primaryModel = AiProviderClient.normalizeModelIdStatic(modelId, "gemini").ifBlank {
            DEFAULT_GEMINI_LIVE_MODEL
        }
        lockedModelId = primaryModel
        lastConnectAction = { connectGeminiLive(lockedModelId, apiKey, voiceName, systemInstruction) }
        connectGeminiLive(lockedModelId, apiKey, voiceName, systemInstruction)
    }

    private fun emitLiveUnavailable(reason: String) {
        if (userStopped.get() || !unavailableEmitted.compareAndSet(false, true)) return
        val shortReason = reason.replace(Regex("\\s+"), " ").trim().take(90).ifBlank { "Live WebSocket unavailable" }
        running.set(false)
        cancelSetupWatchdog()
        reconnectJob?.cancel()
        reconnectJob = null
        runCatching { webSocket?.cancel() }
        webSocket = null
        releaseAudio()
        if (onLiveUnavailable != null) {
            onLiveUnavailable.invoke(shortReason)
        } else {
            onStateChanged(shortReason, false, true)
        }
    }

    private fun scheduleSetupWatchdog(onTimeout: () -> Unit) {
        setupWatchdogJob?.cancel()
        setupWatchdogJob = activeScope().launch {
            delay(INITIAL_SETUP_TIMEOUT_MS)
            if (running.get() && !userStopped.get() && !setupCompleteReceived.get()) {
                onTimeout()
            }
        }
    }

    private fun cancelSetupWatchdog() {
        setupWatchdogJob?.cancel()
        setupWatchdogJob = null
    }

    private fun bufferAndEmitUserTranscript(rawChunk: String? = null, flush: Boolean = false) {
        val emitText = synchronized(userTranscriptBuffer) {
            if (!rawChunk.isNullOrBlank()) {
                appendChunk(userTranscriptBuffer, rawChunk)
            }
            if (flush && userTranscriptBuffer.isNotBlank()) {
                val out = userTranscriptBuffer.toString().trim()
                userTranscriptBuffer.clear()
                out
            } else null
        }
        if (!emitText.isNullOrBlank()) {
            onUserTranscript?.invoke(emitText)
        }
    }

    private fun bufferAndEmitAssistantTranscript(rawChunk: String? = null, flush: Boolean = false) {
        val emitText = synchronized(assistantTranscriptBuffer) {
            if (!rawChunk.isNullOrBlank()) {
                appendChunk(assistantTranscriptBuffer, rawChunk)
            }
            if (flush && assistantTranscriptBuffer.isNotBlank()) {
                val out = assistantTranscriptBuffer.toString().trim()
                assistantTranscriptBuffer.clear()
                out
            } else null
        }
        if (!emitText.isNullOrBlank()) {
            onAssistantTranscript?.invoke(emitText)
        }
    }

    private fun appendChunk(buf: StringBuilder, chunk: String) {
        val clean = chunk.trim()
        if (clean.isEmpty()) return
        if (buf.isNotEmpty() && !buf.endsWith(" ") && !chunk.startsWith(" ")) {
            buf.append(' ')
        }
        buf.append(clean)
    }

    private fun connectGeminiLive(
        modelId: String,
        apiKey: String,
        voiceName: String,
        systemInstruction: String
    ) {
        val cleanModel = AiProviderClient.normalizeModelIdStatic(modelId, "gemini")
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()
        running.set(true)
        setupCompleteReceived.set(false)
        onStateChanged(if (retryCount.get() > 0) "Reconnecting..." else "Connecting Live Audio...", false, false)

        fun beginContinuousStreaming(ws: WebSocket) {
            if (!running.get() || userStopped.get()) return
            if (captureJob?.isActive == true) return
            initPlaybackTrack()
            startMicStreaming(
                onPcmChunk = { pcmChunk ->
                    if (!setupCompleteReceived.get()) return@startMicStreaming
                    val b64 = Base64.encodeToString(pcmChunk, Base64.NO_WRAP)
                    val msg = JSONObject().put(
                        "realtimeInput",
                        JSONObject().put(
                            "mediaChunks",
                            JSONArray().put(
                                JSONObject()
                                    .put("mimeType", "audio/pcm;rate=16000")
                                    .put("data", b64)
                            )
                        )
                    )
                    runCatching { ws.send(msg.toString()) }
                }
            )
            onStateChanged("Listening...", false, false)
        }

        /**
         * Fallback is strictly permitted ONLY at initial setup (before the locked model succeeds once).
         * Once modelLockedForSession == true, we ALWAYS reconnect the exact same locked model.
         */
        fun tryInitialSetupFallback(): Boolean {
            if (modelLockedForSession.get() || setupCompleteReceived.get() || initialFallbackAttempted.get() || userStopped.get()) {
                return false
            }
            if (cleanModel.equals(FALLBACK_GEMINI_LIVE_MODEL, ignoreCase = true)) return false
            initialFallbackAttempted.set(true)
            lockedModelId = FALLBACK_GEMINI_LIVE_MODEL
            cancelSetupWatchdog()
            releaseAudio()
            runCatching { webSocket?.cancel() }
            webSocket = null
            onStateChanged("Connecting Live Audio...", false, false)
            activeScope().launch {
                delay(200L)
                if (!userStopped.get() && running.get()) {
                    lastConnectAction = { connectGeminiLive(lockedModelId, apiKey, voiceName, systemInstruction) }
                    connectGeminiLive(lockedModelId, apiKey, voiceName, systemInstruction)
                }
            }
            return true
        }

        scheduleSetupWatchdog {
            if (!tryInitialSetupFallback()) {
                if (modelLockedForSession.get()) {
                    scheduleSilentReconnect("Live Audio")
                } else {
                    emitLiveUnavailable("Live setup timed out")
                }
            }
        }

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retryCount.set(0)
                val setup = buildGeminiLiveSetupPayload(cleanModel, voiceName, systemInstruction)
                webSocket.send(setup.toString())
                initPlaybackTrack()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (root.has("error")) {
                    val errMsg = root.optJSONObject("error")?.optString("message").orEmpty()
                        .ifBlank { root.optString("error").orEmpty() }
                        .ifBlank { "Live Audio server error" }
                    cancelSetupWatchdog()
                    if (modelLockedForSession.get()) {
                        // Never mutate/downgrade a locked model mid-session; gently retry same model.
                        if (!scheduleSilentReconnect("Live Audio")) {
                            emitLiveUnavailable(errMsg)
                        }
                    } else if (!tryInitialSetupFallback()) {
                        emitLiveUnavailable(errMsg)
                    }
                    return
                }
                if (root.has("setupComplete")) {
                    setupCompleteReceived.set(true)
                    modelLockedForSession.set(true)
                    lockedModelId = cleanModel
                    cancelSetupWatchdog()
                    beginContinuousStreaming(webSocket)
                    return
                }
                if (root.has("toolCall")) {
                    handleIncomingToolCalls(webSocket, root.optJSONObject("toolCall"))
                    return
                }

                val serverContent = root.optJSONObject("serverContent") ?: return
                if (serverContent.optBoolean("interrupted", false)) {
                    flushPlayback()
                    bufferAndEmitAssistantTranscript(flush = true)
                    onStateChanged("Listening...", false, false)
                }

                val inputTx = serverContent.optJSONObject("inputTranscription")?.optString("text").orEmpty()
                if (inputTx.isNotBlank()) {
                    onTranscript(inputTx)
                    bufferAndEmitUserTranscript(inputTx, flush = false)
                }

                val outputTx = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                if (outputTx.isNotBlank()) {
                    onTranscript(outputTx)
                    bufferAndEmitAssistantTranscript(outputTx, flush = false)
                }

                val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    bufferAndEmitUserTranscript(flush = true)
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val partText = part.optString("text")
                        if (partText.isNotBlank()) {
                            onTranscript(partText)
                            bufferAndEmitAssistantTranscript(partText, flush = false)
                        }
                        val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                        val data = inline?.optString("data").orEmpty()
                        if (data.isNotBlank()) {
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(data, Base64.DEFAULT))
                        }
                    }
                }

                if (serverContent.optBoolean("turnComplete", false)) {
                    bufferAndEmitUserTranscript(flush = true)
                    bufferAndEmitAssistantTranscript(flush = true)
                    onStateChanged("Listening...", false, false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                cancelSetupWatchdog()
                val code = response?.code
                if (!running.get() || userStopped.get()) return
                val reason = if (code != null) "Live HTTP $code" else (t.localizedMessage ?: "Connection interrupted")
                if (modelLockedForSession.get()) {
                    // Always reconnect the EXACT SAME locked model silently on mobile network blips.
                    scheduleSilentReconnect("Live Audio")
                } else if (isFatalHttpCode(code)) {
                    if (!tryInitialSetupFallback()) emitLiveUnavailable(reason)
                } else if (!scheduleSilentReconnect("Live Audio")) {
                    emitLiveUnavailable(reason)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cancelSetupWatchdog()
                val abnormal = code != 1000 && code != 1001
                if (!userStopped.get() && running.get() && (abnormal || modelLockedForSession.get())) {
                    if (modelLockedForSession.get()) {
                        scheduleSilentReconnect("Live Audio")
                        return
                    }
                    if (tryInitialSetupFallback()) return
                    if (code == 1008) {
                        emitLiveUnavailable("Live WS $code: ${reason.ifBlank { "Unsupported model" }}")
                        return
                    }
                    if (scheduleSilentReconnect("Live Audio")) return
                    emitLiveUnavailable("Live WS $code: ${reason.ifBlank { "Connection closed" }}")
                    return
                }
                running.set(false)
                releaseAudio()
                onStateChanged("Live Audio ended", false, false)
            }
        })
    }

    private fun handleIncomingToolCalls(ws: WebSocket, toolCallObj: JSONObject?) {
        val calls = toolCallObj?.optJSONArray("functionCalls") ?: return
        if (calls.length() == 0) return
        bufferAndEmitUserTranscript(flush = true)
        onStateChanged("Working...", false, false)

        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val callId = call.optString("id").ifBlank { "call_$i" }
            val name = call.optString("name").trim()
            if (name.isEmpty()) continue
            val argsJson = call.optJSONObject("args") ?: JSONObject()
            val argsMap = linkedMapOf<String, String>()
            val keys = argsJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                argsMap[k] = argsJson.opt(k)?.toString().orEmpty()
            }
            val handler = onToolCall
            if (handler == null) {
                val respPayload = buildToolResponsePayload(callId, name, "Tool handler unavailable.")
                runCatching { ws.send(respPayload.toString()) }
            } else {
                activeScope().launch {
                    handler.invoke(callId, name, argsMap) { resultText ->
                        val respPayload = buildToolResponsePayload(callId, name, resultText)
                        runCatching { ws.send(respPayload.toString()) }
                    }
                }
            }
        }
    }

    fun startOpenAiRealtime(
        modelId: String,
        apiKey: String,
        voiceName: String = "nova"
    ) {
        stop()
        userStopped.set(false)
        modelLockedForSession.set(false)
        retryCount.set(0)
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        synchronized(assistantTranscriptBuffer) { assistantTranscriptBuffer.clear() }
        lockedModelId = modelId.ifBlank { DEFAULT_OPENAI_REALTIME_MODEL }
        lastConnectAction = { connectOpenAiRealtime(lockedModelId, apiKey, voiceName) }
        connectOpenAiRealtime(lockedModelId, apiKey, voiceName)
    }

    private fun connectOpenAiRealtime(
        modelId: String,
        apiKey: String,
        voiceName: String
    ) {
        val url = "wss://api.openai.com/v1/realtime?model=${modelId.ifBlank { DEFAULT_OPENAI_REALTIME_MODEL }}"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("OpenAI-Beta", "realtime=v1")
            .build()
        running.set(true)
        onStateChanged(if (retryCount.get() > 0) "Reconnecting..." else "Connecting Realtime...", false, false)

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retryCount.set(0)
                modelLockedForSession.set(true)
                setupCompleteReceived.set(true)
                val cfg = JSONObject()
                    .put("type", "session.update")
                    .put(
                        "session",
                        JSONObject()
                            .put("modalities", JSONArray().put("audio").put("text"))
                            .put("voice", voiceName)
                            .put("input_audio_format", "pcm16")
                            .put("output_audio_format", "pcm16")
                            .put("input_audio_transcription", JSONObject().put("model", "whisper-1"))
                            .put(
                                "turn_detection",
                                JSONObject()
                                    .put("type", "server_vad")
                                    .put("silence_duration_ms", SERVER_VAD_SILENCE_MS)
                            )
                    )
                webSocket.send(cfg.toString())
                initPlaybackTrack()
                startMicStreaming(
                    onPcmChunk = { pcmChunk ->
                        val b64 = Base64.encodeToString(pcmChunk, Base64.NO_WRAP)
                        runCatching {
                            webSocket.send(
                                JSONObject()
                                    .put("type", "input_audio_buffer.append")
                                    .put("audio", b64)
                                    .toString()
                            )
                        }
                    }
                )
                onStateChanged("Listening...", false, false)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (root.optString("type")) {
                    "response.audio.delta" -> {
                        val delta = root.optString("delta")
                        if (delta.isNotBlank()) {
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(delta, Base64.DEFAULT))
                        }
                    }
                    "response.audio_transcript.delta" -> {
                        val d = root.optString("delta")
                        if (d.isNotBlank()) {
                            onTranscript(d)
                            bufferAndEmitAssistantTranscript(d, flush = false)
                        }
                    }
                    "conversation.item.input_audio_transcription.completed" -> {
                        val tx = root.optString("transcript")
                        if (tx.isNotBlank()) {
                            onTranscript(tx)
                            bufferAndEmitUserTranscript(tx, flush = true)
                        }
                    }
                    "input_audio_buffer.speech_started" -> {
                        flushPlayback()
                        onStateChanged("Listening...", false, false)
                    }
                    "response.done" -> {
                        bufferAndEmitAssistantTranscript(flush = true)
                        onStateChanged("Listening...", false, false)
                    }
                    "error" -> {
                        val errMsg = root.optJSONObject("error")?.optString("message") ?: "Realtime error"
                        emitLiveUnavailable(errMsg)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (!running.get() || userStopped.get()) return
                if (modelLockedForSession.get()) {
                    scheduleSilentReconnect("Realtime")
                } else if (isFatalHttpCode(code)) {
                    emitLiveUnavailable("Realtime HTTP $code — check API key.")
                } else {
                    scheduleSilentReconnect("Realtime")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val abnormal = code != 1000 && code != 1001
                if (!userStopped.get() && running.get() && (abnormal || modelLockedForSession.get())) {
                    scheduleSilentReconnect("Realtime")
                    return
                }
                running.set(false)
                releaseAudio()
                onStateChanged("Realtime ended", false, false)
            }
        })
    }

    private fun isFatalHttpCode(code: Int?): Boolean = code == 400 || code == 401 || code == 403 || code == 404

    /**
     * Gentle silent reconnect of the EXACT SAME locked model (1s -> 1.5s -> 2s, capped at 2s)
     * whenever the user's active Live Voice session is still running.
     */
    private fun scheduleSilentReconnect(label: String): Boolean {
        val action = lastConnectAction ?: return false
        if (userStopped.get() || !running.get()) return false
        val attempt = retryCount.incrementAndGet()
        releaseAudio()
        val backoffMs = RECONNECT_BACKOFF_MS.getOrElse(attempt - 1) { RECONNECT_BACKOFF_MS.last() }
        onStateChanged("Reconnecting $label...", false, false)
        reconnectJob?.cancel()
        reconnectJob = activeScope().launch {
            delay(backoffMs)
            if (!userStopped.get() && running.get()) {
                action()
            }
        }
        return true
    }

    fun bargeInInterrupt() {
        flushPlayback()
        runCatching {
            webSocket?.send(JSONObject().put("type", "response.cancel").toString())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(
        onPcmChunk: (ByteArray) -> Unit
    ) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull() ?: return

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }

        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply {
                    enabled = true
                }
            }
        }

        audioRecord = record
        record.startRecording()

        captureJob = activeScope().launch {
            val buffer = ByteArray(1600) // ~50ms low-latency PCM16 chunks
            while (isActive && running.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val chunk = buffer.copyOf(read)
                    val level = computeNormalizedRms(chunk, read)
                    onAudioLevel?.invoke(level)
                    // Instant local barge-in: if user speaks while JARVIS is talking, flush AudioTrack immediately.
                    if (isPlayingAudio.get() && level >= BARGE_IN_RMS_THRESHOLD) {
                        bargeInInterrupt()
                        onStateChanged("Listening...", false, false)
                    }
                    onPcmChunk(chunk)
                }
            }
        }
    }

    private fun initPlaybackTrack() {
        if (audioTrack != null) {
            runCatching {
                if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    audioTrack?.play()
                }
            }
            return
        }
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(9600)
        audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        }.getOrNull()
    }

    private fun writePcm24k(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        runCatching {
            if (audioTrack == null) initPlaybackTrack()
            val track = audioTrack ?: return
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            isPlayingAudio.set(true)
            var offset = 0
            while (offset < bytes.size && running.get() && isPlayingAudio.get()) {
                val written = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
        }
    }

    private fun flushPlayback() {
        isPlayingAudio.set(false)
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    private fun releaseAudio() {
        isPlayingAudio.set(false)
        captureJob?.cancel()
        captureJob = null
        onAudioLevel?.invoke(0f)
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
    }

    fun stop() {
        userStopped.set(true)
        running.set(false)
        modelLockedForSession.set(false)
        cancelSetupWatchdog()
        reconnectJob?.cancel()
        reconnectJob = null
        lastConnectAction = null
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        synchronized(assistantTranscriptBuffer) { assistantTranscriptBuffer.clear() }
        runCatching { webSocket?.close(1000, "User stopped") }
        webSocket = null
        releaseAudio()
    }

    companion object {
        internal val RECONNECT_BACKOFF_MS = listOf(1000L, 1500L, 2000L)
        const val PREVIEW_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-09-2025"
        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-latest"
        const val FALLBACK_GEMINI_LIVE_MODEL = "gemini-2.0-flash-live-001"
        const val DEFAULT_OPENAI_REALTIME_MODEL = "gpt-4o-realtime-preview"
        const val SERVER_VAD_SILENCE_MS = 1700
        const val SERVER_VAD_PREFIX_PADDING_MS = 300
        const val INITIAL_SETUP_TIMEOUT_MS = 12_000L
        const val SPEECH_RMS_THRESHOLD = 0.08f
        const val BARGE_IN_RMS_THRESHOLD = 0.14f
        const val SILENCE_COMMIT_MS = 1700L
        const val MIN_SPEECH_MS = 250L

        const val DEFAULT_SYSTEM_INSTRUCTION =
            "You are JARVIS 2.0, a fast, calm, deeply experienced multilingual human-like voice assistant fluent in Hindi, English, Hinglish, and mixed speech. " +
                "Respond concisely and naturally in the user's language. Whenever the user asks to open an app, control phone settings, search the web, navigate inside an app, make a call, generate an image, or create a note/task, ALWAYS invoke the matching tool function immediately and speak the real result."

        internal fun preferredModelOrder(): List<String> = listOf(
            DEFAULT_GEMINI_LIVE_MODEL,
            PREVIEW_GEMINI_LIVE_MODEL,
            FALLBACK_GEMINI_LIVE_MODEL
        )

        internal fun resolvePreferredGeminiLiveModel(
            requestedModel: String,
            discoveredModels: List<String> = emptyList()
        ): String {
            val cleanReq = AiProviderClient.normalizeModelIdStatic(requestedModel, "gemini")
            val normalizedList = discoveredModels
                .map { AiProviderClient.normalizeModelIdStatic(it, "gemini") }
                .filter { it.isNotBlank() }
            if (cleanReq.isNotBlank() && (cleanReq.contains("native-audio", true) || cleanReq.contains("live", true))) {
                if (normalizedList.isEmpty() || normalizedList.any { it.equals(cleanReq, ignoreCase = true) }) {
                    return cleanReq
                }
            }
            for (cand in preferredModelOrder()) {
                if (normalizedList.any { it.equals(cand, ignoreCase = true) }) return cand
            }
            val anyLive = normalizedList.firstOrNull {
                val l = it.lowercase()
                l.contains("native-audio") || l.contains("live")
            }
            return anyLive ?: DEFAULT_GEMINI_LIVE_MODEL
        }

        internal fun buildCoreFunctionDeclarations(): JSONArray = JSONArray().apply {
            put(
                JSONObject()
                    .put("name", "open_app")
                    .put("description", "Open an installed Android app by name or alias (e.g., YouTube, WhatsApp, Chrome, Play Store, Settings).")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("app_name", JSONObject().put("type", "STRING").put("description", "Target app name or alias"))
                                    .put("action_query", JSONObject().put("type", "STRING").put("description", "Optional in-app search or media query"))
                            )
                            .put("required", JSONArray().put("app_name"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "universal_app_automation")
                    .put("description", "Perform multi-step actions inside any Android app or browser (e.g., open Play Store and check Play Protect, open YouTube and go to profile).")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("app_name", JSONObject().put("type", "STRING").put("description", "Target app or URL"))
                                    .put("goal", JSONObject().put("type", "STRING").put("description", "Step-by-step goal to accomplish inside the app"))
                            )
                            .put("required", JSONArray().put("app_name").put("goal"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "phone_control")
                    .put("description", "Control real Android hardware and system settings (flashlight, volume, brightness, auto-rotate, DND, settings panels, SMS, direct calls).")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put(
                                        "action",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put(
                                                "description",
                                                "One of: torch_on, torch_off, volume_up, volume_down, volume_mute, volume_set, brightness_set, auto_rotate_on, auto_rotate_off, dnd_on, dnd_off, open_settings, read_sms, send_sms, call_contact, go_home"
                                            )
                                    )
                                    .put("value", JSONObject().put("type", "STRING").put("description", "Optional numeric value (0-100) or settings target (wifi, bluetooth, display, sound, dnd)"))
                                    .put("target", JSONObject().put("type", "STRING").put("description", "Optional contact name or phone number"))
                                    .put("message", JSONObject().put("type", "STRING").put("description", "Optional SMS body text"))
                            )
                            .put("required", JSONArray().put("action"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "make_ai_call")
                    .put("description", "Stage an AI-assisted phone call to a contact with an instruction for what to ask or say.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("contact_name", JSONObject().put("type", "STRING").put("description", "Contact name or phone number"))
                                    .put("instruction", JSONObject().put("type", "STRING").put("description", "What to ask or communicate on the call"))
                            )
                            .put("required", JSONArray().put("contact_name").put("instruction"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "web_search")
                    .put("description", "Search the web via the Android browser.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject().put("query", JSONObject().put("type", "STRING").put("description", "Search query"))
                            )
                            .put("required", JSONArray().put("query"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "generate_image")
                    .put("description", "Generate an image in JARVIS Image Studio using the user's configured AI provider.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("prompt", JSONObject().put("type", "STRING").put("description", "Visual prompt to generate"))
                                    .put("aspect_ratio", JSONObject().put("type", "STRING").put("description", "Aspect ratio such as 1:1, 16:9, or 9:16"))
                            )
                            .put("required", JSONArray().put("prompt"))
                    )
            )
            put(
                JSONObject()
                    .put("name", "notes_and_tasks")
                    .put("description", "Create a task, save a personal memory/note, or list active tasks.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("action", JSONObject().put("type", "STRING").put("description", "One of: add_task, save_memory, list_tasks"))
                                    .put("title", JSONObject().put("type", "STRING").put("description", "Task title or memory label"))
                                    .put("notes", JSONObject().put("type", "STRING").put("description", "Optional notes or memory value"))
                            )
                            .put("required", JSONArray().put("action"))
                    )
            )
        }

        internal fun buildGeminiLiveSetupPayload(
            modelId: String,
            voiceName: String = "Kore",
            systemInstruction: String = DEFAULT_SYSTEM_INSTRUCTION
        ): JSONObject {
            val cleanModel = AiProviderClient.normalizeModelIdStatic(modelId, "gemini")
            val fullModel = if (cleanModel.startsWith("models/")) cleanModel else "models/$cleanModel"
            return JSONObject().put(
                "setup",
                JSONObject()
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
                                        JSONObject().put("voiceName", voiceName)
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
                                .put("prefixPaddingMs", SERVER_VAD_PREFIX_PADDING_MS)
                                .put("silenceDurationMs", SERVER_VAD_SILENCE_MS)
                        )
                    )
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put(
                        "tools",
                        JSONArray().put(
                            JSONObject().put("functionDeclarations", buildCoreFunctionDeclarations())
                        )
                    )
                    .put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
                    )
            )
        }

        internal fun buildToolResponsePayload(
            callId: String,
            toolName: String,
            resultText: String
        ): JSONObject = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", callId)
                        .put("name", toolName)
                        .put("response", JSONObject().put("result", resultText))
                )
            )
        )

        internal fun computeNormalizedRms(pcm16: ByteArray, length: Int): Float {
            val sampleCount = length / 2
            if (sampleCount <= 0) return 0f
            var sumSq = 0.0
            var i = 0
            while (i + 1 < length) {
                val lo = pcm16[i].toInt() and 0xFF
                val hi = pcm16[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val norm = sample / 32768.0
                sumSq += norm * norm
                i += 2
            }
            val rms = sqrt(sumSq / sampleCount)
            return (rms * 4.5).toFloat().coerceIn(0f, 1f)
        }

        internal fun shouldCommitEndOfTurn(
            speechActive: Boolean,
            speechStartedAtMs: Long,
            lastSpeechAtMs: Long,
            nowMs: Long,
            silenceCommitMs: Long = SILENCE_COMMIT_MS,
            minSpeechMs: Long = MIN_SPEECH_MS
        ): Boolean {
            if (!speechActive) return false
            val spokeFor = lastSpeechAtMs - speechStartedAtMs
            val silentFor = nowMs - lastSpeechAtMs
            return spokeFor >= minSpeechMs && silentFor >= silenceCommitMs
        }
    }
}
