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
 * Genuine real-time streaming WebSocket STT client for Deepgram (`/v1/listen`).
 * - Streams raw 16kHz Mono PCM16 frames directly as Binary WebSocket frames.
 * - Emits live partial transcripts (`isFinal = false`) and final transcripts (`isFinal = true`).
 * - Decodes both Text and Binary UTF-8 JSON responses cleanly.
 */
class DeepgramLiveSttClient(
    private val okHttpClient: OkHttpClient = defaultClient()
) {
    @Volatile
    private var webSocket: WebSocket? = null
    private val openFlag = AtomicBoolean(false)
    private val closedByCaller = AtomicBoolean(false)

    suspend fun connect(
        url: String,
        apiKey: String,
        modelId: String,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (VoiceError) -> Unit
    ): Boolean {
        disconnect()
        closedByCaller.set(false)
        openFlag.set(false)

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
                handleMessage(text, onPartial, onFinal, onError)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8(), onPartial, onFinal, onError)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openFlag.set(false)
                if (!closedByCaller.get() && code != 1000) {
                    onError(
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
                    onError(err)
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
        onError: (VoiceError) -> Unit
    ) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (obj.has("err_msg") || obj.has("error")) {
            val msg = obj.optString("err_msg").ifBlank { obj.optString("error") }
            onError(VoiceError.ProtocolError(0, msg, "STT Stream"))
            return
        }
        val transcript = obj.optJSONObject("channel")
            ?.optJSONArray("alternatives")
            ?.optJSONObject(0)
            ?.optString("transcript")
            ?.trim()
            .orEmpty()
        if (transcript.isBlank()) return
        val isFinal = obj.optBoolean("is_final", false) || obj.optBoolean("speech_final", false)
        if (isFinal) onFinal(transcript) else onPartial(transcript)
    }

    fun sendPcm16(pcm: ByteArray, length: Int = pcm.size) {
        if (!openFlag.get() || length <= 0) return
        val ws = webSocket ?: return
        runCatching { ws.send(pcm.toByteString(0, length)) }
    }

    fun finalizeStream() {
        val ws = webSocket ?: return
        runCatching { ws.send("{\"type\":\"Finalize\"}") }
    }

    fun disconnect() {
        closedByCaller.set(true)
        openFlag.set(false)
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
