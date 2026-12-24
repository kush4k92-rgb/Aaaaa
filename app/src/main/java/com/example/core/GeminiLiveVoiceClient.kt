package com.example.core

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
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

/**
 * Real bidirectional Native Live Audio WebSocket client for Gemini Live (BidiGenerateContent)
 * and OpenAI Realtime API.
 * Streams 16kHz PCM16 microphone input (with hardware AcousticEchoCanceler when available)
 * and plays 24kHz PCM16 audio responses directly via AudioTrack with barge-in interrupt support.
 */
class GeminiLiveVoiceClient(
    private val onStateChanged: (status: String, isSpeaking: Boolean, isError: Boolean) -> Unit,
    private val onTranscript: (text: String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // keep WebSocket open
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var audioTrack: AudioTrack? = null
    private var captureJob: Job? = null
    private var reconnectJob: Job? = null
    private val running = AtomicBoolean(false)
    private val userStopped = AtomicBoolean(false)
    private val retryCount = AtomicInteger(0)

    private var lastConnectAction: (() -> Unit)? = null

    val isActive: Boolean get() = running.get()

    fun startGeminiLive(
        modelId: String,
        apiKey: String,
        voiceName: String = "Kore",
        systemInstruction: String = "You are JARVIS 2.0, a calm, deeply experienced multilingual human-like voice assistant."
    ) {
        stop()
        userStopped.set(false)
        retryCount.set(0)
        lastConnectAction = { connectGeminiLive(modelId, apiKey, voiceName, systemInstruction) }
        connectGeminiLive(modelId, apiKey, voiceName, systemInstruction)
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
        onStateChanged(if (retryCount.get() > 0) "Reconnecting Live Audio..." else "Connecting Live Audio...", false, false)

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
                        .put(
                            "systemInstruction",
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
                        )
                )
                webSocket.send(setup.toString())
                initPlaybackTrack()
                startMicStreaming { pcmChunk ->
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
                    webSocket.send(msg.toString())
                }
                onStateChanged("Live Audio Connected", false, false)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return
                val serverContent = root.optJSONObject("serverContent") ?: return
                if (serverContent.optBoolean("interrupted", false)) {
                    flushPlayback()
                    onStateChanged("Listening...", false, false)
                }
                val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val partText = part.optString("text")
                        if (partText.isNotBlank()) onTranscript(partText)
                        val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                        val data = inline?.optString("data").orEmpty()
                        if (data.isNotBlank()) {
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(data, Base64.DEFAULT))
                        }
                    }
                }
                if (serverContent.optBoolean("turnComplete", false)) {
                    onStateChanged("Listening...", false, false)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (running.get() && !userStopped.get()) {
                    if (isFatalHttpCode(code)) {
                        running.set(false)
                        releaseAudio()
                        onStateChanged("Live Audio HTTP $code — check API key or verified voice model.", false, true)
                    } else if (!scheduleTransientReconnect("Live Audio")) {
                        running.set(false)
                        releaseAudio()
                        onStateChanged("Live Audio error: ${t.localizedMessage ?: "connection failed"}", false, true)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val abnormal = code != 1000 && code != 1001
                if (abnormal && !userStopped.get() && running.get() && scheduleTransientReconnect("Live Audio")) {
                    return
                }
                running.set(false)
                releaseAudio()
                onStateChanged(if (abnormal && !userStopped.get()) "Live Audio closed ($code): $reason" else "Live Audio ended", false, abnormal && !userStopped.get())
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
        retryCount.set(0)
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
                    )
                webSocket.send(cfg.toString())
                initPlaybackTrack()
                startMicStreaming { pcmChunk ->
                    val b64 = Base64.encodeToString(pcmChunk, Base64.NO_WRAP)
                    webSocket.send(
                        JSONObject()
                            .put("type", "input_audio_buffer.append")
                            .put("audio", b64)
                            .toString()
                    )
                }
                onStateChanged("Realtime Connected", false, false)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val ev = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (ev.optString("type")) {
                    "response.audio.delta" -> {
                        val delta = ev.optString("delta")
                        if (delta.isNotBlank()) {
                            onStateChanged("Speaking...", true, false)
                            writePcm24k(Base64.decode(delta, Base64.DEFAULT))
                        }
                    }
                    "response.audio_transcript.delta" -> {
                        val t = ev.optString("delta")
                        if (t.isNotBlank()) onTranscript(t)
                    }
                    "input_audio_buffer.speech_started" -> {
                        flushPlayback()
                        onStateChanged("Listening...", false, false)
                    }
                    "response.done" -> onStateChanged("Listening...", false, false)
                    "error" -> onStateChanged("Realtime error: ${ev.optJSONObject("error")?.optString("message").orEmpty()}", false, true)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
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
        val backoffMs = if (attempt == 1) 1200L else 2500L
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
        flushPlayback()
        runCatching {
            webSocket?.send(JSONObject().put("type", "response.cancel").toString())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(onPcmChunk: (ByteArray) -> Unit) {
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

        audioRecord = record
        record.startRecording()

        captureJob = scope.launch {
            val buffer = ByteArray(3200) // ~100ms of 16kHz PCM16
            while (isActive && running.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    onPcmChunk(buffer.copyOf(read))
                }
            }
        }
    }

    private fun initPlaybackTrack() {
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
        runCatching {
            audioTrack?.write(bytes, 0, bytes.size)
        }
    }

    private fun flushPlayback() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    private fun releaseAudio() {
        captureJob?.cancel()
        captureJob = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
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
        reconnectJob?.cancel()
        reconnectJob = null
        lastConnectAction = null
        runCatching { webSocket?.close(1000, "User stopped") }
        webSocket = null
        releaseAudio()
    }

    companion object {
        private const val MAX_RETRIES = 2
    }
}
