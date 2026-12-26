package com.example.core.voice

import kotlinx.coroutines.flow.Flow

/**
 * Tool declaration passed into real-time Speech-to-Speech transports.
 */
data class TransportToolDeclaration(
    val name: String,
    val description: String,
    val parametersJson: String
)

/**
 * Exact session configuration locked to ONE provider, ONE model, and ONE voice ID.
 * No fallback arrays or alternate keys are permitted in this contract.
 */
data class TransportSessionConfig(
    val providerLabel: String,
    val baseUrl: String,
    val protocol: String,
    val modelId: String,
    val apiKey: String,
    val voiceName: String,
    val systemInstruction: String,
    val inputSampleRateHz: Int = 16000,
    val outputSampleRateHz: Int = 24000,
    val serverVadSilenceMs: Int = 850,
    val responseTimeLimitSec: Int = 3,
    val tools: List<TransportToolDeclaration> = emptyList(),
    val resumptionHandle: String? = null
)

/**
 * Normalized events emitted by any [AudioTransport] (WebSocket today, WebRTC tomorrow).
 */
sealed interface TransportEvent {
    data object Connected : TransportEvent
    data class AudioChunk(val pcm16: ByteArray, val sampleRateHz: Int = 24000) : TransportEvent
    data class UserTranscript(val text: String, val isFinal: Boolean) : TransportEvent
    data class AssistantTranscript(val text: String, val isFinal: Boolean) : TransportEvent
    data class ToolCall(
        val callId: String,
        val name: String,
        val args: Map<String, String>
    ) : TransportEvent
    data class ResumptionHandle(val handle: String, val resumable: Boolean) : TransportEvent
    data object TurnComplete : TransportEvent
    data object Interrupted : TransportEvent
    data class Disconnected(val code: Int, val reason: String) : TransportEvent
    data class Error(val error: VoiceError) : TransportEvent
}

/**
 * WebRTC-ready transport-agnostic real-time audio boundary.
 * Route A uses WebSocket implementations (`GeminiLiveWebSocketTransport`,
 * `OpenAiRealtimeWebSocketTransport`). A future `WebRtcAudioTransport` (e.g., LiveKit/Pipecat)
 * can drop in here with zero changes to orchestrators, UI, NLU, or tools.
 */
interface AudioTransport {
    val events: Flow<TransportEvent>
    suspend fun connect(config: TransportSessionConfig)
    suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int)
    suspend fun sendTextMessage(text: String) {}
    suspend fun signalEndOfUserTurn()
    suspend fun sendToolResult(callId: String, name: String, resultJson: String)
    suspend fun cancelCurrentResponse()
    suspend fun disconnect()
}
