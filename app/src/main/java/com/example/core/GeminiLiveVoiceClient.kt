package com.example.core

import org.json.JSONArray
import org.json.JSONObject

typealias LiveToolCallHandler = (
    callId: String,
    toolName: String,
    args: Map<String, String>,
    respond: (resultText: String) -> Unit
) -> Unit

/**
 * Retired legacy stub retained ONLY for source compatibility with static helper tests.
 *
 * All active real-time Voice-to-Voice, microphone capture, playback, and WebSocket
 * lifecycle ownership now lives exclusively in `com.example.core.voice.*`
 * (`VoiceSessionOrchestrator`, `AudioCapturePlaybackEngine`, `GeminiLiveWebSocketTransport`,
 * `OpenAiRealtimeWebSocketTransport`, `NativeSpeechToSpeechPipeline`, `StreamingVoicePipeline`).
 *
 * This class NEVER opens `AudioRecord`, `AudioTrack`, or any `WebSocket`.
 */
@Deprecated("Retired in favor of com.example.core.voice.GeminiLiveWebSocketTransport and NativeSpeechToSpeechPipeline.")
class GeminiLiveVoiceClient(
    @Suppress("UNUSED_PARAMETER") private val onStateChanged: (status: String, isSpeaking: Boolean, isError: Boolean) -> Unit = { _, _, _ -> },
    @Suppress("UNUSED_PARAMETER") private val onTranscript: (text: String) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") private val onUserTranscript: ((text: String) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") private val onAssistantTranscript: ((text: String) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") private val onAudioLevel: ((Float) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") private val onToolCall: LiveToolCallHandler? = null,
    @Suppress("UNUSED_PARAMETER") private val onLiveUnavailable: ((reason: String) -> Unit)? = null
) {
    val lockedModelId: String = ""
    val isActive: Boolean = false
    internal fun isStreamingAllowed(): Boolean = false

    fun stop() { /* Retired no-op: no hardware or socket is ever opened. */ }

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
            return normalizedList.firstOrNull {
                val l = it.lowercase()
                (l.contains("native-audio") || l.contains("live")) && !l.contains("tts")
            } ?: DEFAULT_GEMINI_LIVE_MODEL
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
            val spokenMs = lastSpeechAtMs - speechStartedAtMs
            val silenceMs = nowMs - lastSpeechAtMs
            return spokenMs >= minSpeechMs && silenceMs >= silenceCommitMs
        }

        internal fun buildGeminiLiveSetupPayload(
            modelId: String,
            voiceName: String = "Kore",
            systemInstruction: String = DEFAULT_SYSTEM_INSTRUCTION
        ): JSONObject {
            val cleanModel = com.example.core.voice.GeminiLiveWebSocketTransport.normalizeGeminiModel(modelId)
            val cfg = com.example.core.voice.TransportSessionConfig(
                providerLabel = "Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                protocol = "gemini",
                modelId = cleanModel,
                apiKey = "",
                voiceName = voiceName,
                systemInstruction = systemInstruction,
                serverVadSilenceMs = SERVER_VAD_SILENCE_MS,
                tools = com.example.core.voice.LiveToolCatalog.coreDeclarations()
            )
            return com.example.core.voice.GeminiLiveWebSocketTransport.buildSetupPayload(cfg)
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
    }
}
