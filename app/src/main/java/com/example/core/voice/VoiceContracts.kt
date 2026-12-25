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
 * Permanent binding linking a slot to an exact saved ProviderProfile ID and Model ID.
 */
data class LockedModelSlot(
    val providerId: String = "",
    val modelId: String = ""
) {
    val isConfigured: Boolean
        get() = providerId.isNotBlank() && modelId.isNotBlank()

    fun normalizedModel(): String = modelId.trim()
}

/**
 * Resolved runtime slot holding the exact provider profile and Keystore secret.
 * Never mutated or rotated during an active session or on failure.
 */
data class ResolvedModelSlot(
    val slotType: VoiceSlotType,
    val provider: ProviderProfileEntity,
    val modelId: String,
    val apiKey: String
)

/**
 * Clean finite state machine for VoiceSessionOrchestrator.
 */
enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    RECONNECTING,
    ERROR;

    fun toSessionVisualState(): SessionVisualState = when (this) {
        IDLE -> SessionVisualState.IDLE
        CONNECTING -> SessionVisualState.THINKING
        LISTENING -> SessionVisualState.LISTENING
        THINKING -> SessionVisualState.THINKING
        SPEAKING -> SessionVisualState.SPEAKING
        RECONNECTING -> SessionVisualState.THINKING
        ERROR -> SessionVisualState.ERROR
    }

    fun notificationLabel(): String = when (this) {
        IDLE -> "Ready"
        CONNECTING -> "Connecting..."
        LISTENING -> "Listening..."
        THINKING -> "Thinking..."
        SPEAKING -> "Speaking..."
        RECONNECTING -> "Reconnecting..."
        ERROR -> "Error"
    }
}

/**
 * Structured, human-readable voice errors (ZERO raw JSON).
 * Only [NetworkDisconnected] is eligible for same-model reconnection backoff.
 */
sealed interface VoiceError {
    val userMessage: String
    val shortLabel: String
    val isRecoverable: Boolean

    data class SlotNotConfigured(val slotName: String) : VoiceError {
        override val userMessage: String =
            "$slotName is not locked yet. Open Settings → AI Providers → Voice & Intelligence Slots."
        override val shortLabel: String = "Slot not set"
        override val isRecoverable: Boolean = false
    }

    data object MicPermissionDenied : VoiceError {
        override val userMessage: String =
            "Microphone permission denied. Enable Microphone access to use Voice."
        override val shortLabel: String = "Mic denied"
        override val isRecoverable: Boolean = false
    }

    data class AudioHardwareFailure(val detail: String) : VoiceError {
        override val userMessage: String =
            "Audio hardware error: ${sanitizePlainText(detail).ifBlank { "could not initialize mic/speaker" }}."
        override val shortLabel: String = "Audio error"
        override val isRecoverable: Boolean = false
    }

    data class AuthenticationFailed(val provider: String, val code: Int) : VoiceError {
        override val userMessage: String =
            "Authentication failed for $provider (HTTP $code). Verify your saved API key."
        override val shortLabel: String = "Auth failed ($code)"
        override val isRecoverable: Boolean = false
    }

    data class QuotaExceeded(val provider: String, val retryAfterSec: Int? = null) : VoiceError {
        override val userMessage: String = buildString {
            append("Rate limit / quota reached on $provider (HTTP 429).")
            if (retryAfterSec != null && retryAfterSec > 0) {
                append(" Try again in ${retryAfterSec}s.")
            }
            append(" Locked model was not changed.")
        }
        override val shortLabel: String = "Quota limit (429)"
        override val isRecoverable: Boolean = false
    }

    data class ModelOverloaded(val provider: String, val modelId: String) : VoiceError {
        override val userMessage: String =
            "$provider model \"$modelId\" is temporarily overloaded (HTTP 503). Locked model was not changed."
        override val shortLabel: String = "Overloaded (503)"
        override val isRecoverable: Boolean = false
    }

    data class EndpointIncompatible(
        val slotName: String,
        val modelId: String,
        val detail: String
    ) : VoiceError {
        override val userMessage: String =
            "$slotName \"$modelId\" is incompatible with this endpoint: ${sanitizePlainText(detail)}."
        override val shortLabel: String = "Incompatible model"
        override val isRecoverable: Boolean = false
    }

    data class NetworkDisconnected(val detail: String) : VoiceError {
        override val userMessage: String =
            "Network interrupted: ${sanitizePlainText(detail).ifBlank { "connection lost" }}."
        override val shortLabel: String = "Reconnecting..."
        override val isRecoverable: Boolean = true
    }

    data class ProtocolError(val code: Int, val detail: String) : VoiceError {
        override val userMessage: String =
            "Provider protocol error (code $code): ${sanitizePlainText(detail).ifBlank { "unexpected response" }}."
        override val shortLabel: String = "Error ($code)"
        override val isRecoverable: Boolean = false
    }
}

typealias VoiceToolCallHandler = suspend (
    callId: String,
    toolName: String,
    args: Map<String, String>
) -> String

fun sanitizePlainText(raw: String, maxLen: Int = 140): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val extracted = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message").orEmpty()
                .ifBlank { obj.optString("message").orEmpty() }
                .ifBlank { "unexpected provider error" }
        }.getOrDefault("unexpected provider error")
    } else {
        trimmed
    }
    return extracted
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
            401, 403 -> VoiceError.AuthenticationFailed(providerLabel, code)
            429 -> VoiceError.QuotaExceeded(providerLabel, retryAfterSec)
            503 -> VoiceError.ModelOverloaded(providerLabel, modelId)
            400, 404, 422 -> VoiceError.EndpointIncompatible(
                slotName = slotType.displayTitle,
                modelId = modelId,
                detail = cleanMsg.ifBlank { "HTTP $code" }
            )
            else -> VoiceError.ProtocolError(code, cleanMsg.ifBlank { "HTTP $code" })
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
            closeCode == 1008 || lower.contains("not found") || lower.contains("not supported") ->
                VoiceError.EndpointIncompatible(
                    slotName = slotType.displayTitle,
                    modelId = modelId,
                    detail = clean.ifBlank { "model rejected by endpoint (WS $closeCode)" }
                )
            lower.contains("api key") || lower.contains("unauthorized") || lower.contains("permission") || closeCode == 1002 ->
                VoiceError.AuthenticationFailed(providerLabel, closeCode)
            lower.contains("quota") || lower.contains("429") || lower.contains("rate limit") ->
                VoiceError.QuotaExceeded(providerLabel)
            lower.contains("overload") || lower.contains("503") || lower.contains("high demand") ->
                VoiceError.ModelOverloaded(providerLabel, modelId)
            closeCode == 1006 || closeCode == 1001 || closeCode == 1011 || closeCode == 1012 || closeCode == 1013 ->
                VoiceError.NetworkDisconnected(clean.ifBlank { "socket closed ($closeCode)" })
            else -> VoiceError.ProtocolError(closeCode, clean.ifBlank { "socket closed" })
        }
    }

    fun fromThrowable(
        t: Throwable,
        providerLabel: String
    ): VoiceError {
        val detail = sanitizePlainText(t.localizedMessage ?: t::class.java.simpleName)
        return when (t) {
            is SecurityException -> VoiceError.MicPermissionDenied
            is java.net.SocketTimeoutException,
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is java.io.EOFException,
            is java.io.IOException -> VoiceError.NetworkDisconnected(detail)
            else -> VoiceError.ProtocolError(0, "$providerLabel: $detail")
        }
    }
}
