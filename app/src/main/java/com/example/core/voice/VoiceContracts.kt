package com.example.core.voice

import com.example.data.db.ProviderProfileEntity
import com.example.ui.components.SessionVisualState
import org.json.JSONObject

/**
 * User-selectable real-time voice execution pipeline (Route A).
 * No automatic cross-pipeline fallback is ever performed.
 */
enum class VoicePipelineMode(val shortLabel: String) {
    NATIVE_SPEECH_TO_SPEECH("Native Live"),
    STREAMING_STT_BRAIN_TTS("STT → Brain → TTS");

    companion object {
        fun fromName(raw: String?): VoicePipelineMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: NATIVE_SPEECH_TO_SPEECH
    }
}

/**
 * The 4 independently selectable, permanently locked model slots.
 */
enum class VoiceSlotType(val displayTitle: String, val slotNumber: Int) {
    LIVE_VOICE("Live Voice Model", 1),
    STT("Speech-to-Text Model", 2),
    AI_BRAIN("AI Brain Model", 3),
    TTS("Text-to-Speech Model", 4)
}

/**
 * Honest verification/lifecycle status tracked independently for each locked slot.
 */
enum class SlotVerificationStatus(val label: String) {
    UNCONFIGURED("Not Set"),
    CONFIGURED("Configured"),
    VERIFIED("Verified"),
    CONNECTED("Connected"),
    WORKING("Working"),
    FAILED("Failed");

    companion object {
        fun fromName(raw: String?): SlotVerificationStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: UNCONFIGURED
    }
}

/**
 * Permanent binding linking a slot to an exact saved ProviderProfile ID, Model ID,
 * optional provider-specific Voice ID, and honest streaming capability flag.
 */
data class LockedModelSlot(
    val providerId: String = "",
    val modelId: String = "",
    val voiceId: String = "",
    val isStreamingCapable: Boolean = false
) {
    val isConfigured: Boolean
        get() = providerId.isNotBlank() && modelId.isNotBlank()

    fun normalizedModel(): String = modelId.trim()
}

/**
 * Runtime status snapshot for a single slot (persisted or live).
 */
data class SlotHealthState(
    val status: SlotVerificationStatus = SlotVerificationStatus.UNCONFIGURED,
    val detail: String = "",
    val lastCheckedAtMs: Long = 0L
)

/**
 * Resolved runtime slot holding the exact provider profile, locked model/voice, and Keystore secret.
 * Never mutated or rotated during an active session or on failure.
 */
data class ResolvedModelSlot(
    val slotType: VoiceSlotType,
    val provider: ProviderProfileEntity,
    val modelId: String,
    val apiKey: String,
    val voiceId: String = "",
    val isStreamingCapable: Boolean = false
)

/**
 * Full 11-state finite state machine for VoiceSessionOrchestrator.
 */
enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    READY,
    LISTENING,
    TRANSCRIBING,
    THINKING,
    SPEAKING,
    RECONNECTING,
    PAUSED,
    ERROR,
    STOPPED;

    fun toSessionVisualState(): SessionVisualState = when (this) {
        IDLE -> SessionVisualState.IDLE
        CONNECTING -> SessionVisualState.CONNECTING
        READY -> SessionVisualState.READY
        LISTENING -> SessionVisualState.LISTENING
        TRANSCRIBING -> SessionVisualState.TRANSCRIBING
        THINKING -> SessionVisualState.THINKING
        SPEAKING -> SessionVisualState.SPEAKING
        RECONNECTING -> SessionVisualState.RECONNECTING
        PAUSED -> SessionVisualState.PAUSED
        ERROR -> SessionVisualState.ERROR
        STOPPED -> SessionVisualState.STOPPED
    }

    fun notificationLabel(): String = when (this) {
        IDLE -> "Ready"
        CONNECTING -> "Connecting..."
        READY -> "Connected & Ready"
        LISTENING -> "Listening..."
        TRANSCRIBING -> "Transcribing..."
        THINKING -> "Thinking..."
        SPEAKING -> "Speaking..."
        RECONNECTING -> "Reconnecting..."
        PAUSED -> "Paused"
        ERROR -> "Error"
        STOPPED -> "Stopped"
    }
}

/**
 * Structured, human-readable voice errors carrying explicit stage, locked model,
 * and actionable reason (ZERO raw JSON dumps).
 */
sealed interface VoiceError {
    val failedStage: String
    val lockedModelId: String
    val actionableReason: String
    val userMessage: String
    val shortLabel: String
    val isRecoverable: Boolean
    val retryAfterSeconds: Int?
        get() = null

    data class SlotNotConfigured(
        val slotName: String,
        override val failedStage: String = slotName
    ) : VoiceError {
        override val lockedModelId: String = ""
        override val actionableReason: String =
            "Select and lock a provider + model in Settings → AI Providers → Voice & Intelligence Slots."
        override val userMessage: String = "$slotName is not locked yet. $actionableReason"
        override val shortLabel: String = "Slot not set"
        override val isRecoverable: Boolean = false
    }

    data object MicPermissionDenied : VoiceError {
        override val failedStage: String = "Mic"
        override val lockedModelId: String = ""
        override val actionableReason: String =
            "Grant Microphone permission in Android App Settings and tap the reactor again."
        override val userMessage: String = "[Mic] Permission denied. $actionableReason"
        override val shortLabel: String = "Mic denied"
        override val isRecoverable: Boolean = false
    }

    data class AudioHardwareFailure(
        val detail: String,
        override val failedStage: String = "Mic"
    ) : VoiceError {
        override val lockedModelId: String = ""
        override val actionableReason: String =
            sanitizePlainText(detail).ifBlank { "Check if another app is holding the microphone and retry." }
        override val userMessage: String = "[$failedStage] $actionableReason"
        override val shortLabel: String = "Audio error"
        override val isRecoverable: Boolean = false
    }

    data class AuthenticationFailed(
        val provider: String,
        val code: Int,
        override val failedStage: String = "Auth",
        override val lockedModelId: String = ""
    ) : VoiceError {
        override val actionableReason: String =
            "HTTP $code from $provider. Verify your saved API key and account permissions."
        override val userMessage: String = buildString {
            append("[$failedStage] Authentication failed for $provider (HTTP $code)")
            if (lockedModelId.isNotBlank()) append(" • Model: $lockedModelId")
            append(". Verify your saved API key.")
        }
        override val shortLabel: String = "Auth failed ($code)"
        override val isRecoverable: Boolean = false
    }

    data class QuotaExceeded(
        val provider: String,
        val retryAfterSec: Int? = null,
        override val failedStage: String = "Rate Limit",
        override val lockedModelId: String = ""
    ) : VoiceError {
        override val retryAfterSeconds: Int? = retryAfterSec
        override val actionableReason: String = buildString {
            append("Rate limit or quota reached on $provider (HTTP 429)")
            if (retryAfterSec != null && retryAfterSec > 0) append(" — wait ${retryAfterSec}s before retrying")
            append(". Locked model was not changed.")
        }
        override val userMessage: String = buildString {
            append("Rate limit / quota reached on $provider (HTTP 429).")
            if (retryAfterSec != null && retryAfterSec > 0) append(" Try again in ${retryAfterSec}s.")
            if (lockedModelId.isNotBlank()) append(" Model: $lockedModelId.")
            append(" Locked model was not changed.")
        }
        override val shortLabel: String = "Quota limit (429)"
        override val isRecoverable: Boolean = false
    }

    data class ModelOverloaded(
        val provider: String,
        val modelId: String,
        override val failedStage: String = "Provider"
    ) : VoiceError {
        override val lockedModelId: String = modelId
        override val actionableReason: String =
            "$provider model \"$modelId\" is temporarily overloaded (HTTP 503). Retry shortly or change the locked slot manually."
        override val userMessage: String =
            "$provider model \"$modelId\" is temporarily overloaded (HTTP 503). Locked model was not changed."
        override val shortLabel: String = "Overloaded (503)"
        override val isRecoverable: Boolean = false
    }

    data class RequestTimeout(
        val provider: String,
        override val failedStage: String,
        override val lockedModelId: String,
        val detail: String = "Stage timed out before receiving a valid response"
    ) : VoiceError {
        override val actionableReason: String = sanitizePlainText(detail).ifBlank {
            "Check network latency and retry."
        }
        override val userMessage: String =
            "[$failedStage] Timed out on $provider ($lockedModelId): $actionableReason"
        override val shortLabel: String = "Timed out"
        override val isRecoverable: Boolean = true
    }

    data class EndpointIncompatible(
        val slotName: String,
        val modelId: String,
        val detail: String,
        override val failedStage: String = slotName
    ) : VoiceError {
        override val lockedModelId: String = modelId
        override val actionableReason: String =
            "${sanitizePlainText(detail).ifBlank { "Endpoint rejected this model or format" }}. Choose a compatible model for this slot."
        override val userMessage: String =
            "$slotName \"$modelId\" is incompatible with this endpoint: ${sanitizePlainText(detail)}."
        override val shortLabel: String = "Incompatible model"
        override val isRecoverable: Boolean = false
    }

    data class NetworkDisconnected(
        val detail: String,
        override val failedStage: String = "Network",
        override val lockedModelId: String = ""
    ) : VoiceError {
        override val actionableReason: String =
            sanitizePlainText(detail).ifBlank { "Connection dropped; check mobile data or Wi-Fi." }
        override val userMessage: String =
            "Network interrupted: $actionableReason."
        override val shortLabel: String = "Reconnecting..."
        override val isRecoverable: Boolean = true
    }

    data class ProtocolError(
        val code: Int,
        val detail: String,
        override val failedStage: String = "Protocol",
        override val lockedModelId: String = ""
    ) : VoiceError {
        override val actionableReason: String =
            sanitizePlainText(detail).ifBlank { "Unexpected response from provider." }
        override val userMessage: String =
            "Provider protocol error (code $code): $actionableReason."
        override val shortLabel: String = if (code > 0) "Error ($code)" else "Protocol error"
        override val isRecoverable: Boolean = false
    }
}

typealias VoiceToolCallHandler = suspend (
    callId: String,
    toolName: String,
    args: Map<String, String>
) -> String

object VoiceSanitizer {
    val GEMINI_ALLOWED_VOICES = listOf("Kore", "Aoede", "Puck", "Charon", "Fenrir", "Leda", "Orus", "Zephyr")
    val OPENAI_REALTIME_ALLOWED_VOICES = listOf("nova", "alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse", "marin", "cedar")
    val OPENAI_TTS_ALLOWED_VOICES = OPENAI_REALTIME_ALLOWED_VOICES + listOf("onyx", "fable")
    val ELEVENLABS_DEFAULT_VOICES = setOf("EXAVITQu4vr4xnSDxMaL", "21m00Tcm4TlvDq8ikWAM", "pNInz6obpgDQGcFmaJgB", "ErXwobaYiN019PkySvjV")

    fun sanitizeGeminiVoice(raw: String?): String {
        val clean = raw.orEmpty().removePrefix("api_").trim()
        return GEMINI_ALLOWED_VOICES.firstOrNull { it.equals(clean, ignoreCase = true) } ?: "Kore"
    }

    fun sanitizeOpenAiVoice(raw: String?, realtimeOnly: Boolean = true): String {
        val clean = raw.orEmpty().removePrefix("api_").trim()
        val allowed = if (realtimeOnly) OPENAI_REALTIME_ALLOWED_VOICES else OPENAI_TTS_ALLOWED_VOICES
        return allowed.firstOrNull { it.equals(clean, ignoreCase = true) } ?: "nova"
    }

    fun sanitizeElevenLabsVoice(raw: String?): String {
        val clean = raw.orEmpty().removePrefix("api_").trim()
        if (clean.isBlank()) return "21m00Tcm4TlvDq8ikWAM"
        val isOtherVendorPreset = GEMINI_ALLOWED_VOICES.any { it.equals(clean, true) } ||
            OPENAI_TTS_ALLOWED_VOICES.any { it.equals(clean, true) } ||
            clean.startsWith("aura-", ignoreCase = true)
        return if (isOtherVendorPreset || clean.length < 10) "21m00Tcm4TlvDq8ikWAM" else clean
    }

    fun sanitizeDeepgramVoice(raw: String?, fallbackModel: String = "aura-asteria-en"): String {
        val clean = raw.orEmpty().removePrefix("api_").trim()
        if (clean.startsWith("aura-", ignoreCase = true)) return clean
        if (fallbackModel.startsWith("aura-", ignoreCase = true)) return fallbackModel
        return "aura-asteria-en"
    }

    fun sanitizeForProtocol(protocol: String, rawVoice: String?, forRealtime: Boolean = true, fallbackModel: String = ""): String =
        when (protocol.lowercase()) {
            "gemini" -> sanitizeGeminiVoice(rawVoice)
            "elevenlabs" -> sanitizeElevenLabsVoice(rawVoice)
            "deepgram" -> sanitizeDeepgramVoice(rawVoice, fallbackModel)
            else -> sanitizeOpenAiVoice(rawVoice, realtimeOnly = forRealtime)
        }
}

fun sanitizePlainText(raw: String, maxLen: Int = 180): String {
    val trimmed = com.example.core.SecretRedactor.redactSecrets(raw.trim())
    if (trimmed.isEmpty()) return ""
    val extracted = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message").orEmpty()
                .ifBlank { obj.optString("message").orEmpty() }
                .ifBlank { obj.optString("detail").orEmpty() }
                .ifBlank { "unexpected provider error" }
        }.getOrDefault("unexpected provider error")
    } else {
        trimmed
    }
    return com.example.core.SecretRedactor.redactSecrets(extracted)
        .replace(Regex("\\s+"), " ")
        .replace("{", "")
        .replace("}", "")
        .trim()
        .take(maxLen)
}

object VoiceErrorParser {
    fun fromHttp(
        code: Int,
        rawBody: String,
        providerLabel: String,
        slotType: VoiceSlotType,
        modelId: String,
        retryAfterHeader: String? = null
    ): VoiceError {
        val cleanMsg = sanitizePlainText(rawBody)
        val retryAfterSec = retryAfterHeader?.trim()?.toIntOrNull()
        return when (code) {
            401, 403 -> VoiceError.AuthenticationFailed(
                provider = providerLabel,
                code = code,
                failedStage = slotType.displayTitle,
                lockedModelId = modelId
            )
            408, 504 -> VoiceError.RequestTimeout(
                provider = providerLabel,
                failedStage = slotType.displayTitle,
                lockedModelId = modelId,
                detail = cleanMsg.ifBlank { "HTTP $code timeout" }
            )
            429 -> VoiceError.QuotaExceeded(
                provider = providerLabel,
                retryAfterSec = retryAfterSec,
                failedStage = slotType.displayTitle,
                lockedModelId = modelId
            )
            503 -> VoiceError.ModelOverloaded(
                provider = providerLabel,
                modelId = modelId,
                failedStage = slotType.displayTitle
            )
            400, 404, 405, 413, 415, 422 -> VoiceError.EndpointIncompatible(
                slotName = slotType.displayTitle,
                modelId = modelId,
                detail = cleanMsg.ifBlank { "HTTP $code" },
                failedStage = slotType.displayTitle
            )
            402 -> VoiceError.QuotaExceeded(
                provider = providerLabel,
                retryAfterSec = retryAfterSec,
                failedStage = slotType.displayTitle,
                lockedModelId = modelId
            )
            500, 502 -> VoiceError.ProtocolError(
                code = code,
                detail = cleanMsg.ifBlank { "Temporary server error ($code)" },
                failedStage = slotType.displayTitle,
                lockedModelId = modelId
            )
            else -> VoiceError.ProtocolError(
                code = code,
                detail = cleanMsg.ifBlank { "HTTP $code" },
                failedStage = slotType.displayTitle,
                lockedModelId = modelId
            )
        }
    }

    fun fromWebSocketClose(
        closeCode: Int,
        reason: String,
        providerLabel: String,
        slotType: VoiceSlotType,
        modelId: String
    ): VoiceError {
        val clean = sanitizePlainText(reason)
        val lower = clean.lowercase()
        return when {
            closeCode == 1007 -> VoiceError.EndpointIncompatible(
                slotName = slotType.displayTitle,
                modelId = modelId,
                detail = clean.ifBlank { "Invalid configuration or voice argument (WS 1007)" },
                failedStage = "Live WebSocket"
            )
            closeCode == 1008 || lower.contains("not found") || lower.contains("not supported") || lower.contains("invalid model") ->
                VoiceError.EndpointIncompatible(
                    slotName = slotType.displayTitle,
                    modelId = modelId,
                    detail = clean.ifBlank { "model rejected by endpoint (WS $closeCode)" },
                    failedStage = "Live WebSocket"
                )
            lower.contains("api key") || lower.contains("unauthorized") || lower.contains("permission") || closeCode == 1002 ->
                VoiceError.AuthenticationFailed(
                    provider = providerLabel,
                    code = closeCode,
                    failedStage = "Live WebSocket",
                    lockedModelId = modelId
                )
            lower.contains("quota") || lower.contains("429") || lower.contains("rate limit") ->
                VoiceError.QuotaExceeded(
                    provider = providerLabel,
                    failedStage = "Live WebSocket",
                    lockedModelId = modelId
                )
            lower.contains("overload") || lower.contains("503") || lower.contains("high demand") ->
                VoiceError.ModelOverloaded(
                    provider = providerLabel,
                    modelId = modelId,
                    failedStage = "Live WebSocket"
                )
            closeCode == 1006 || closeCode == 1001 || closeCode == 1011 || closeCode == 1012 || closeCode == 1013 ->
                VoiceError.NetworkDisconnected(
                    detail = clean.ifBlank { "socket closed ($closeCode)" },
                    failedStage = "Live WebSocket",
                    lockedModelId = modelId
                )
            else -> VoiceError.ProtocolError(
                code = closeCode,
                detail = clean.ifBlank { "socket closed" },
                failedStage = "Live WebSocket",
                lockedModelId = modelId
            )
        }
    }

    fun fromThrowable(
        t: Throwable,
        providerLabel: String,
        failedStage: String = "Network",
        lockedModelId: String = ""
    ): VoiceError {
        val detail = sanitizePlainText(t.localizedMessage ?: t::class.java.simpleName)
        return when (t) {
            is SecurityException -> VoiceError.MicPermissionDenied
            is java.net.SocketTimeoutException -> VoiceError.RequestTimeout(
                provider = providerLabel,
                failedStage = failedStage,
                lockedModelId = lockedModelId,
                detail = detail
            )
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is java.io.EOFException,
            is java.io.IOException -> VoiceError.NetworkDisconnected(
                detail = detail,
                failedStage = failedStage,
                lockedModelId = lockedModelId
            )
            else -> VoiceError.ProtocolError(
                code = 0,
                detail = "$providerLabel: $detail",
                failedStage = failedStage,
                lockedModelId = lockedModelId
            )
        }
    }
}
