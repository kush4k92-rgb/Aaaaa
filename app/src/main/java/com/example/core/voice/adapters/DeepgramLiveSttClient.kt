package com.example.core.voice.adapters

import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceSlotType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stateful, duplicate-free Deepgram transcript aggregator across `is_final`, `speech_final`,
 * and `UtteranceEnd` frames for a single conversational turn.
 */
class DeepgramTranscriptAggregator {
    private val committedSegments = mutableListOf<String>()
    private var latestInterim: String = ""

    @Synchronized
    fun resetTurn() {
        committedSegments.clear()
        latestInterim = ""
    }

    @Synchronized
    fun ingestInterim(transcript: String): String {
        val clean = transcript.trim()
        latestInterim = clean
        return combinedTextLocked()
    }

    @Synchronized
    fun ingestFinalSegment(segment: String): Pair<String, Boolean> {
        val clean = segment.trim()
        var added = false
        if (clean.isNotEmpty()) {
            val prev = committedSegments.lastOrNull()
            val normalizedNew = clean.lowercase()
            val normalizedPrev = prev?.lowercase().orEmpty()
            when {
                normalizedPrev == normalizedNew -> {
                    // Exact duplicate of previous finalized segment -> ignore
                }
                normalizedPrev.isNotEmpty() && normalizedNew.startsWith(normalizedPrev) -> {
                    // Expanded refinement of previous segment -> replace cleanly
                    committedSegments[committedSegments.lastIndex] = clean
                    added = true
                }
                else -> {
                    committedSegments.add(clean)
                    added = true
                }
            }
        }
        latestInterim = ""
        return combinedTextLocked() to added
    }

    @Synchronized
    fun drainUtterance(): String {
        val full = combinedTextLocked()
        committedSegments.clear()
        latestInterim = ""
        return full
    }

    @Synchronized
    fun currentDisplayText(): String = combinedTextLocked()

    private fun combinedTextLocked(): String {
        val base = committedSegments.joinToString(" ").trim()
        return when {
            base.isEmpty() -> latestInterim
            latestInterim.isEmpty() -> base
            base.endsWith(latestInterim, ignoreCase = true) -> base
            else -> "$base $latestInterim"
        }.replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * Genuine persistent real-time streaming WebSocket STT client for Deepgram (`/v1/listen`).
 * - Streams raw 16kHz Mono PCM16 frames directly as Binary WebSocket frames.
 * - Stays connected across turns (`isConnected`, `KeepAlive`, `resetTurn()`), avoiding per-turn handshakes.
 * - Aggregates `is_final`, `speech_final`, and `UtteranceEnd` events without duplicate or dropped words.
 * - Decodes both Text and Binary UTF-8 JSON responses cleanly.
 */
class DeepgramLiveSttClient(
    private val okHttpClient: OkHttpClient = defaultClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null
    private val openFlag = AtomicBoolean(false)
    private val closedByCaller = AtomicBoolean(false)

    val aggregator = DeepgramTranscriptAggregator()

    @Volatile private var listenerPartial: (String) -> Unit = {}
    @Volatile private var listenerFinalSegment: (String) -> Unit = {}
    @Volatile private var listenerUtteranceEnd: (String) -> Unit = {}
    @Volatile private var listenerError: (VoiceError) -> Unit = {}

    val isConnected: Boolean get() = openFlag.get() && webSocket != null

    fun setListeners(
        onPartial: (String) -> Unit = {},
        onFinal: (String) -> Unit = {},
        onUtteranceEnd: (String) -> Unit = {},
        onError: (VoiceError) -> Unit = {}
    ) {
        listenerPartial = onPartial
        listenerFinalSegment = onFinal
        listenerUtteranceEnd = onUtteranceEnd
        listenerError = onError
    }

    fun resetTurn() {
        aggregator.resetTurn()
    }

    suspend fun connect(
        url: String,
        apiKey: String,
        modelId: String,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onUtteranceEnd: (String) -> Unit = {},
        onError: (VoiceError) -> Unit
    ): Boolean {
        setListeners(onPartial, onFinal, onUtteranceEnd, onError)
        if (isConnected) {
            resetTurn()
            return true
        }
        disconnect()
        closedByCaller.set(false)
        openFlag.set(false)
        resetTurn()

        val opened = CompletableDeferred<Boolean>()
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Token ${apiKey.trim()}")
            .build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openFlag.set(true)
                opened.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text, listenerPartial, listenerFinalSegment, listenerUtteranceEnd, listenerError)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8(), listenerPartial, listenerFinalSegment, listenerUtteranceEnd, listenerError)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openFlag.set(false)
                if (!closedByCaller.get() && code != 1000) {
                    listenerError(
                        VoiceErrorParser.fromWebSocketClose(
                            closeCode = code,
                            reason = reason,
                            providerLabel = "Deepgram",
                            slotType = VoiceSlotType.STT,
                            modelId = modelId
                        )
                    )
                }
                opened.complete(false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                openFlag.set(false)
                if (!closedByCaller.get()) {
                    val err = if (response != null && response.code >= 400) {
                        val body = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                        VoiceErrorParser.fromHttp(
                            code = response.code,
                            rawBody = body,
                            providerLabel = "Deepgram",
                            slotType = VoiceSlotType.STT,
                            modelId = modelId,
                            retryAfterHeader = response.header("Retry-After")
                        )
                    } else {
                        VoiceErrorParser.fromThrowable(t, "Deepgram", "STT Stream", modelId)
                    }
                    listenerError(err)
                }
                opened.complete(false)
            }
        })

        return withTimeoutOrNull(10_000L) { opened.await() } == true
    }

    internal fun handleMessage(
        raw: String,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onUtteranceEnd: (String) -> Unit = {},
        onError: (VoiceError) -> Unit
    ) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (obj.has("err_msg") || obj.has("error")) {
            val msg = obj.optString("err_msg").ifBlank { obj.optString("error") }
            onError(VoiceError.ProtocolError(0, msg, "STT Stream"))
            return
        }

        val type = obj.optString("type")
        if (type == "UtteranceEnd") {
            val full = aggregator.drainUtterance()
            if (full.isNotEmpty()) {
                onUtteranceEnd(full)
            }
            return
        }

        val transcript = obj.optJSONObject("channel")
            ?.optJSONArray("alternatives")
            ?.optJSONObject(0)
            ?.optString("transcript")
            ?.trim()
            .orEmpty()

        val isFinal = obj.optBoolean("is_final", false)
        val speechFinal = obj.optBoolean("speech_final", false)

        if (transcript.isNotEmpty()) {
            if (isFinal) {
                val (combined, added) = aggregator.ingestFinalSegment(transcript)
                if (added) onFinal(transcript)
                if (combined.isNotEmpty()) onPartial(combined)
            } else {
                val combined = aggregator.ingestInterim(transcript)
                if (combined.isNotEmpty()) onPartial(combined)
            }
        }

        if (speechFinal) {
            val full = aggregator.drainUtterance()
            if (full.isNotEmpty()) {
                onUtteranceEnd(full)
            }
        }
    }

    fun sendPcm16(pcm: ByteArray, length: Int = pcm.size) {
        if (!openFlag.get() || length <= 0) return
        val ws = webSocket ?: return
        runCatching { ws.send(pcm.toByteString(0, length)) }
    }

    fun sendKeepAlive() {
        if (!openFlag.get()) return
        val ws = webSocket ?: return
        runCatching { ws.send("{\"type\":\"KeepAlive\"}") }
    }

    fun finalizeStream() {
        val ws = webSocket ?: return
        runCatching { ws.send("{\"type\":\"Finalize\"}") }
    }

    fun disconnect() {
        closedByCaller.set(true)
        openFlag.set(false)
        aggregator.resetTurn()
        runCatching { webSocket?.send("{\"type\":\"CloseStream\"}") }
        runCatching { webSocket?.close(1000, "Done") }
        webSocket = null
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }
}
