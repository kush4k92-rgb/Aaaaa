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

/**
 * Real bidirectional Native Live Audio WebSocket client for Gemini Live (BidiGenerateContent)
 * and OpenAI Realtime API.
 * Streams 16kHz PCM16 microphone input (with hardware AcousticEchoCanceler when available),
 * runs RMS-based VAD with 1050ms end-of-speech silence commit so turns never hang on LISTENING,
 * and plays 24kHz PCM16 audio responses directly via AudioTrack with barge-in interrupt support.
 */
class GeminiLiveVoiceClient(
    private val onStateChanged: (status: String, isSpeaking: Boolean, isError: Boolean) -> Unit,
    private val onTranscript: (text: String) -> Unit,
    private val onUserTranscript: ((text: String) -> Unit)? = null,
    private val onAudioLevel: ((Float) -> Unit)? = null,
    private val onLiveUnavailable: ((reason: String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // keep WebSocket open
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null
    private var captureJob: Job? = null
    private var reconnectJob: Job? = null
    private var thinkingWatchdogJob: Job? = null
    private var setupWatchdogJob: Job? = null
    private val running = AtomicBoolean(false)
    private val userStopped = AtomicBoolean(false)
    private val awaitingResponse = AtomicBoolean(false)
    private val isPlayingAudio = AtomicBoolean(false)
    private val setupCompleteReceived = AtomicBoolean(false)
    private val fallbackAttempted = AtomicBoolean(false)
    private val unavailableEmitted = AtomicBoolean(false)
    private val retryCount = AtomicInteger(0)
    private val userTranscriptBuffer = StringBuilder()

    private var lastConnectAction: (() -> Unit)? = null

    val isActive: Boolean get() = running.get()

    internal fun isStreamingAllowed(): Boolean = setupCompleteReceived.get()

    fun startGeminiLive(
        modelId: String,
        apiKey: String,
        voiceName: String = "Kore",
        systemInstruction: String = "You are JARVIS 2.0, a calm, deeply experienced multilingual human-like voice assistant."
    ) {
        stop()
        userStopped.set(false)
        awaitingResponse.set(false)
        setupCompleteReceived.set(false)
        fallbackAttempted.set(false)
        unavailableEmitted.set(false)
        retryCount.set(0)
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        val primaryModel = AiProviderClient.normalizeModelIdStatic(modelId, "gemini").ifBlank {
            DEFAULT_GEMINI_LIVE_MODEL
        }
        lastConnectAction = { connectGeminiLive(primaryModel, apiKey, voiceName, systemInstruction) }
        connectGeminiLive(primaryModel, apiKey, voiceName, systemInstruction)
    }

    private fun emitLiveUnavailable(reason: String) {
        if (userStopped.get() || !unavailableEmitted.compareAndSet(false, true)) return
        val shortReason = reason.replace(Regex("\\s+"), " ").trim().take(72).ifBlank { "Live WebSocket unavailable" }
        running.set(false)
        cancelSetupWatchdog()
        cancelThinkingWatchdog()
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
        setupWatchdogJob = scope.launch {
            delay(SETUP_COMPLETE_TIMEOUT_MS)
            if (running.get() && !userStopped.get() && !setupCompleteReceived.get()) {
                onTimeout()
            }
        }
    }

    private fun cancelSetupWatchdog() {
        setupWatchdogJob?.cancel()
        setupWatchdogJob = null
    }

    private fun scheduleThinkingWatchdog() {
        thinkingWatchdogJob?.cancel()
        thinkingWatchdogJob = scope.launch {
            delay(THINKING_WATCHDOG_MS)
            if (running.get() && awaitingResponse.get()) {
                awaitingResponse.set(false)
                emitLiveUnavailable("Live reply timed out")
            }
        }
    }

    private fun cancelThinkingWatchdog() {
        thinkingWatchdogJob?.cancel()
        thinkingWatchdogJob = null
        awaitingResponse.set(false)
    }

    private fun emitUserTranscriptIfReady(rawChunk: String? = null, flush: Boolean = false) {
        val emitText = synchronized(userTranscriptBuffer) {
            if (!rawChunk.isNullOrBlank()) {
                if (userTranscriptBuffer.isNotEmpty() && !userTranscriptBuffer.endsWith(" ") && !rawChunk.startsWith(" ")) {
                    userTranscriptBuffer.append(' ')
                }
                userTranscriptBuffer.append(rawChunk.trim())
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

    private fun connectGeminiLive(
        modelId: String,
        apiKey: String,
        voiceName: String,
        systemInstruction: String
    ) {
        val cleanModel = AiProviderClient.normalizeModelIdStatic(modelId, "gemini")
        val fullModel = if (cleanModel.startsWith("models/")) cleanModel else "models/$cleanModel"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()
        running.set(true)
        setupCompleteReceived.set(false)
        onStateChanged(if (retryCount.get() > 0) "Reconnecting Live Audio..." else "Connecting Live Audio...", false, false)

        fun beginGeminiStreaming(ws: WebSocket) {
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
                },
                onEndOfSpeech = {
                    awaitingResponse.set(true)
                    onStateChanged("Thinking...", false, false)
                    scheduleThinkingWatchdog()
                    runCatching {
                        ws.send(
                            JSONObject().put(
                                "realtimeInput",
                                JSONObject().put("audioStreamEnd", true)
                            ).toString()
                        )
                    }
                },
                onNoSpeech = {
                    if (!awaitingResponse.get()) {
                        onStateChanged("Didn't hear anything", false, false)
                    }
                }
            )
            onStateChanged("Listening...", false, false)
        }

        fun tryFallbackModel(reason: String): Boolean {
            if (setupCompleteReceived.get() || fallbackAttempted.get() || userStopped.get()) return false
            if (cleanModel.equals(FALLBACK_GEMINI_LIVE_MODEL, ignoreCase = true)) return false
            fallbackAttempted.set(true)
            cancelSetupWatchdog()
            releaseAudio()
            runCatching { webSocket?.cancel() }
            webSocket = null
            onStateChanged("Switching Live Voice...", false, false)
            scope.launch {
                delay(150L)
                if (!userStopped.get() && running.get()) {
                    lastConnectAction = { connectGeminiLive(FALLBACK_GEMINI_LIVE_MODEL, apiKey, voiceName, systemInstruction) }
                    connectGeminiLive(FALLBACK_GEMINI_LIVE_MODEL, apiKey, voiceName, systemInstruction)
                }
            }
            return true
        }

        scheduleSetupWatchdog {
            if (!tryFallbackModel("Setup timed out")) {
                emitLiveUnavailable("Live setup timed out")
            }
        }

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retryCount.set(0)
                val setup = JSONObject().put(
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
                        .put("inputAudioTranscription", JSONObject())
                        .put("outputAudioTranscription", JSONObject())
                        .put(
                            "systemInstruction",
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
                        )
                )
                webSocket.send(setup.toString())
                initPlaybackTrack()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (root.has("error")) {
                    val errMsg = root.optJSONObject("error")?.optString("message").orEmpty()
                        .ifBlank { root.optString("error").orEmpty() }
                        .ifBlank { "Live Audio server error" }
                    cancelThinkingWatchdog()
                    cancelSetupWatchdog()
                    if (!tryFallbackModel(errMsg)) {
                        emitLiveUnavailable(errMsg)
                    }
                    return
                }
                if (root.has("setupComplete")) {
                    setupCompleteReceived.set(true)
                    cancelSetupWatchdog()
                    beginGeminiStreaming(webSocket)
                    return
                }
                val serverContent = root.optJSONObject("serverContent") ?: return
                if (serverContent.optBoolean("interrupted", false)) {
                    cancelThinkingWatchdog()
                    flushPlayback()
                    onStateChanged("Listening...", false, false)
                }
                val inputTx = serverContent.optJSONObject("inputTranscription")?.optString("text").orEmpty()
                if (inputTx.isNotBlank()) {
                    onTranscript(inputTx)
                    emitUserTranscriptIfReady(inputTx, flush = false)
                }
                val outputTx = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                if (outputTx.isNotBlank()) {
                    onTranscript(outputTx)
                }
                val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    emitUserTranscriptIfReady(flush = true)
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val partText = part.optString("text")
                        if (partText.isNotBlank()) onTranscript(partText)
                        val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                        val data = inline?.optString("data").orEmpty()
                        if (data.isNotBlank()) {
                            cancelThinkingWatchdog()
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(data, Base64.DEFAULT))
                        }
                    }
                }
                if (serverContent.optBoolean("turnComplete", false)) {
                    cancelThinkingWatchdog()
                    emitUserTranscriptIfReady(flush = true)
                    onStateChanged("Listening...", false, false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                cancelThinkingWatchdog()
                cancelSetupWatchdog()
                val code = response?.code
                if (running.get() && !userStopped.get()) {
                    val reason = if (code != null) "Live HTTP $code" else (t.localizedMessage ?: "Connection failed")
                    if (isFatalHttpCode(code) || !setupCompleteReceived.get()) {
                        if (!tryFallbackModel(reason)) {
                            emitLiveUnavailable(reason)
                        }
                    } else if (!scheduleTransientReconnect("Live Audio")) {
                        emitLiveUnavailable(reason)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cancelThinkingWatchdog()
                cancelSetupWatchdog()
                val abnormal = code != 1000 && code != 1001
                val cleanReason = reason.ifBlank { "Closed ($code)" }
                if (abnormal && !userStopped.get() && running.get()) {
                    if (tryFallbackModel(cleanReason)) return
                    if (code == 1008 || !setupCompleteReceived.get()) {
                        emitLiveUnavailable("Live WS $code: $cleanReason")
                        return
                    }
                    if (scheduleTransientReconnect("Live Audio")) return
                    emitLiveUnavailable("Live WS $code: $cleanReason")
                    return
                }
                running.set(false)
                releaseAudio()
                onStateChanged("Live Audio ended", false, false)
            }
        })
    }

    fun startOpenAiRealtime(
        modelId: String,
        apiKey: String,
        voiceName: String = "nova"
    ) {
        stop()
        userStopped.set(false)
        awaitingResponse.set(false)
        retryCount.set(0)
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        lastConnectAction = { connectOpenAiRealtime(modelId, apiKey, voiceName) }
        connectOpenAiRealtime(modelId, apiKey, voiceName)
    }

    private fun connectOpenAiRealtime(
        modelId: String,
        apiKey: String,
        voiceName: String
    ) {
        val url = "wss://api.openai.com/v1/realtime?model=${modelId.ifBlank { "gpt-4o-realtime-preview" }}"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("OpenAI-Beta", "realtime=v1")
            .build()
        running.set(true)
        onStateChanged(if (retryCount.get() > 0) "Reconnecting Realtime..." else "Connecting Realtime...", false, false)

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retryCount.set(0)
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
                    )
                webSocket.send(cfg.toString())
                initPlaybackTrack()
                startMicStreaming(
                    onPcmChunk = { pcmChunk ->
                        val b64 = Base64.encodeToString(pcmChunk, Base64.NO_WRAP)
                        webSocket.send(
                            JSONObject()
                                .put("type", "input_audio_buffer.append")
                                .put("audio", b64)
                                .toString()
                        )
                    },
                    onEndOfSpeech = {
                        awaitingResponse.set(true)
                        onStateChanged("Thinking...", false, false)
                        scheduleThinkingWatchdog()
                        runCatching {
                            webSocket.send(JSONObject().put("type", "input_audio_buffer.commit").toString())
                            webSocket.send(JSONObject().put("type", "response.create").toString())
                        }
                    }
                )
                onStateChanged("Realtime Connected", false, false)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val ev = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (ev.optString("type")) {
                    "conversation.item.input_audio_transcription.completed" -> {
                        val userTx = ev.optString("transcript").trim()
                        if (userTx.isNotBlank()) {
                            onTranscript(userTx)
                            onUserTranscript?.invoke(userTx)
                        }
                    }
                    "response.audio.delta" -> {
                        val delta = ev.optString("delta")
                        if (delta.isNotBlank()) {
                            cancelThinkingWatchdog()
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(delta, Base64.DEFAULT))
                        }
                    }
                    "response.audio_transcript.delta" -> {
                        val t = ev.optString("delta")
                        if (t.isNotBlank()) onTranscript(t)
                    }
                    "input_audio_buffer.speech_started" -> {
                        cancelThinkingWatchdog()
                        flushPlayback()
                        onStateChanged("Listening...", false, false)
                    }
                    "response.done" -> {
                        cancelThinkingWatchdog()
                        onStateChanged("Listening...", false, false)
                    }
                    "error" -> {
                        cancelThinkingWatchdog()
                        onStateChanged("Realtime error: ${ev.optJSONObject("error")?.optString("message").orEmpty()}", false, true)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                cancelThinkingWatchdog()
                val code = response?.code
                if (running.get() && !userStopped.get()) {
                    if (isFatalHttpCode(code)) {
                        running.set(false)
                        releaseAudio()
                        onStateChanged("Realtime HTTP $code — check API key or verified voice model.", false, true)
                    } else if (!scheduleTransientReconnect("Realtime")) {
                        running.set(false)
                        releaseAudio()
                        onStateChanged("Realtime error: ${t.localizedMessage ?: "connection failed"}", false, true)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                cancelThinkingWatchdog()
                val abnormal = code != 1000 && code != 1001
                if (abnormal && !userStopped.get() && running.get() && scheduleTransientReconnect("Realtime")) {
                    return
                }
                running.set(false)
                releaseAudio()
                onStateChanged(if (abnormal && !userStopped.get()) "Realtime closed ($code): $reason" else "Realtime ended", false, abnormal && !userStopped.get())
            }
        })
    }

    private fun isFatalHttpCode(code: Int?): Boolean = code == 400 || code == 401 || code == 403 || code == 404

    private fun scheduleTransientReconnect(label: String): Boolean {
        val action = lastConnectAction ?: return false
        val attempt = retryCount.incrementAndGet()
        if (attempt > MAX_RETRIES) return false
        releaseAudio()
        val backoffMs = RECONNECT_BACKOFF_MS.getOrElse(attempt - 1) { RECONNECT_BACKOFF_MS.last() }
        onStateChanged("Reconnecting $label ($attempt/$MAX_RETRIES)...", false, false)
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(backoffMs)
            if (!userStopped.get() && running.get()) {
                action()
            }
        }
        return true
    }

    fun bargeInInterrupt() {
        cancelThinkingWatchdog()
        flushPlayback()
        runCatching {
            webSocket?.send(JSONObject().put("type", "response.cancel").toString())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(
        onPcmChunk: (ByteArray) -> Unit,
        onEndOfSpeech: () -> Unit,
        onNoSpeech: (() -> Unit)? = null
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

        captureJob = scope.launch {
            val buffer = ByteArray(3200) // ~100ms of 16kHz PCM16
            var speechActive = false
            var speechStartedAtMs = 0L
            var lastSpeechAtMs = 0L
            var listeningArmedAtMs = System.currentTimeMillis()

            while (isActive && running.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val chunk = buffer.copyOf(read)
                    val level = computeNormalizedRms(chunk, read)
                    onAudioLevel?.invoke(level)
                    onPcmChunk(chunk)

                    val now = System.currentTimeMillis()
                    if (level >= SPEECH_RMS_THRESHOLD) {
                        if (isPlayingAudio.get() && level >= BARGE_IN_RMS_THRESHOLD) {
                            bargeInInterrupt()
                        }
                        if (!speechActive) {
                            speechActive = true
                            speechStartedAtMs = now
                            cancelThinkingWatchdog()
                            onStateChanged("Listening...", false, false)
                        }
                        lastSpeechAtMs = now
                    }
                    if (speechActive) {
                        val reachedSilence = shouldCommitEndOfTurn(speechActive, speechStartedAtMs, lastSpeechAtMs, now)
                        val reachedMaxUtterance = (now - speechStartedAtMs) >= MAX_UTTERANCE_MS
                        if (reachedSilence || reachedMaxUtterance) {
                            speechActive = false
                            listeningArmedAtMs = now
                            onEndOfSpeech()
                        }
                    } else if (!awaitingResponse.get() && (now - listeningArmedAtMs) >= NO_SPEECH_TIMEOUT_MS) {
                        listeningArmedAtMs = now
                        onNoSpeech?.invoke()
                    }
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
        ).coerceAtLeast(12000)
        audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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
        cancelSetupWatchdog()
        cancelThinkingWatchdog()
        reconnectJob?.cancel()
        reconnectJob = null
        lastConnectAction = null
        synchronized(userTranscriptBuffer) { userTranscriptBuffer.clear() }
        runCatching { webSocket?.close(1000, "User stopped") }
        webSocket = null
        releaseAudio()
    }

    companion object {
        internal const val MAX_RETRIES = 3
        internal val RECONNECT_BACKOFF_MS = listOf(1000L, 3000L, 6000L)
        const val PREVIEW_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-preview-09-2025"
        const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-2.5-flash-native-audio-latest"
        const val FALLBACK_GEMINI_LIVE_MODEL = "gemini-2.0-flash-live-001"
        const val SPEECH_RMS_THRESHOLD = 0.08f
        const val BARGE_IN_RMS_THRESHOLD = 0.14f
        const val SILENCE_COMMIT_MS = 2300L
        const val MAX_UTTERANCE_MS = 30_000L
        const val NO_SPEECH_TIMEOUT_MS = 10_000L
        const val MIN_SPEECH_MS = 250L
        const val THINKING_WATCHDOG_MS = 15_000L
        const val SETUP_COMPLETE_TIMEOUT_MS = 6_000L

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
