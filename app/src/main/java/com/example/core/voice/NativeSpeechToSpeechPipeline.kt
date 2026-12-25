package com.example.core.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pipeline 1: Native Speech-to-Speech over a transport-agnostic [AudioTransport].
 * - Uses ONLY the locked `liveVoiceSlot` (zero cross-model or cross-pipeline fallback).
 * - Waits strictly for BOTH `TransportEvent.Connected` (`setupComplete`/`session.updated`)
 *   AND verified `AudioRecord` readiness BEFORE entering `READY` -> `LISTENING`.
 * - Surfaces sustained silent/zero-PCM capture failures (>2.5s) as `AudioHardwareFailure`.
 * - Routes `TransportEvent.ToolCall` directly to [toolCallHandler] and replies via `sendToolResult`.
 * - Supports typed user text input inside an active live voice session and `sessionResumption` handles.
 * - Supports instant barge-in flush via [AudioCapturePlaybackEngine] + [VoiceActivityDetector].
 */
class NativeSpeechToSpeechPipeline(
    private val transport: AudioTransport,
    private val audioEngine: AudioCapturePlaybackEngine? = null,
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val onStateChanged: (VoiceSessionState) -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onUserTranscript: (text: String, isFinal: Boolean) -> Unit = { _, _ -> },
    private val onAssistantTranscript: (text: String, isFinal: Boolean) -> Unit = { _, _ -> },
    private val toolCallHandler: VoiceToolCallHandler? = null,
    private val onResumptionHandle: (handle: String) -> Unit = {},
    private val onError: (VoiceError) -> Unit = {},
    private val onDisconnected: (code: Int, reason: String) -> Unit = { _, _ -> }
) {
    private var eventJob: Job? = null
    private val active = AtomicBoolean(false)
    private val assistantSpeaking = AtomicBoolean(false)

    @Volatile
    var latestResumptionHandle: String? = null
        private set

    val isActive: Boolean get() = active.get()

    suspend fun start(
        config: TransportSessionConfig,
        scope: CoroutineScope,
        skipAudioHardware: Boolean = false
    ) {
        stop()
        active.set(true)
        assistantSpeaking.set(false)
        vad.reset()
        onStateChanged(VoiceSessionState.CONNECTING)

        eventJob = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                if (!active.get()) return@collect
                when (event) {
                    TransportEvent.Connected -> {
                        if (!skipAudioHardware && audioEngine != null) {
                            audioEngine.requestAudioFocus()
                            val micErr = audioEngine.startCapture(
                                scope = scope,
                                sampleRateHz = config.inputSampleRateHz,
                                resetMute = true,
                                onCaptureError = { err ->
                                    if (active.get()) onError(err)
                                }
                            ) { chunk, _, rms ->
                                onAudioLevel(rms)
                                if (chunk.isEmpty()) return@startCapture
                                val signals = vad.processFrame(
                                    rmsLevel = rms,
                                    nowMs = System.currentTimeMillis(),
                                    isAssistantSpeaking = assistantSpeaking.get()
                                )
                                if (VadSignal.BargeInDetected in signals) {
                                    assistantSpeaking.set(false)
                                    audioEngine.flushPlayback()
                                    scope.launch(Dispatchers.IO) { transport.cancelCurrentResponse() }
                                    onStateChanged(VoiceSessionState.LISTENING)
                                }
                                scope.launch(Dispatchers.IO) {
                                    transport.sendAudioChunk(chunk, config.inputSampleRateHz)
                                }
                            }
                            if (micErr != null) {
                                onError(micErr)
                                return@collect
                            }
                        }
                        onStateChanged(VoiceSessionState.READY)
                        onStateChanged(VoiceSessionState.LISTENING)
                    }
                    is TransportEvent.AudioChunk -> {
                        assistantSpeaking.set(true)
                        onStateChanged(VoiceSessionState.SPEAKING)
                        audioEngine?.enqueuePlayback(
                            pcm16 = event.pcm16,
                            sampleRateHz = event.sampleRateHz,
                            scope = scope
                        ) { playing ->
                            if (!playing && active.get() && assistantSpeaking.get()) {
                                assistantSpeaking.set(false)
                                onStateChanged(VoiceSessionState.LISTENING)
                            }
                        }
                    }
                    is TransportEvent.UserTranscript -> {
                        onUserTranscript(event.text, event.isFinal)
                    }
                    is TransportEvent.AssistantTranscript -> {
                        onAssistantTranscript(event.text, event.isFinal)
                    }
                    is TransportEvent.ResumptionHandle -> {
                        if (event.resumable && event.handle.isNotBlank()) {
                            latestResumptionHandle = event.handle
                            onResumptionHandle(event.handle)
                        }
                    }
                    is TransportEvent.ToolCall -> {
                        onStateChanged(VoiceSessionState.THINKING)
                        scope.launch(Dispatchers.IO) {
                            val resultText = runCatching {
                                toolCallHandler?.invoke(event.callId, event.name, event.args)
                                    ?: "No tool handler registered for ${event.name}."
                            }.getOrElse { e ->
                                "Tool error (${event.name}): ${sanitizePlainText(e.localizedMessage ?: "failed")}"
                            }
                            val escaped = resultText
                                .replace("\\", "\\\\")
                                .replace("\"", "\\\"")
                                .replace("\n", "\\n")
                                .replace("\r", "\\r")
                                .replace("\t", "\\t")
                            val resultJson = "{\"result\":\"$escaped\"}"
                            transport.sendToolResult(event.callId, event.name, resultJson)
                        }
                    }
                    TransportEvent.Interrupted -> {
                        assistantSpeaking.set(false)
                        audioEngine?.flushPlayback()
                        onStateChanged(VoiceSessionState.LISTENING)
                    }
                    TransportEvent.TurnComplete -> {
                        if (audioEngine?.playing != true) {
                            assistantSpeaking.set(false)
                            onStateChanged(VoiceSessionState.LISTENING)
                        }
                    }
                    is TransportEvent.Error -> {
                        onError(event.error)
                    }
                    is TransportEvent.Disconnected -> {
                        assistantSpeaking.set(false)
                        onDisconnected(event.code, event.reason)
                    }
                }
            }
        }

        transport.connect(config)
    }

    suspend fun sendTypedText(text: String) {
        if (!active.get() || text.isBlank()) return
        onStateChanged(VoiceSessionState.THINKING)
        transport.sendTextMessage(text)
    }

    suspend fun bargeInInterrupt() {
        assistantSpeaking.set(false)
        audioEngine?.flushPlayback()
        transport.cancelCurrentResponse()
        if (active.get()) {
            onStateChanged(VoiceSessionState.LISTENING)
        }
    }

    fun setMuted(muted: Boolean) {
        audioEngine?.setMuted(muted)
    }

    suspend fun stop() {
        active.set(false)
        assistantSpeaking.set(false)
        eventJob?.cancel()
        eventJob = null
        audioEngine?.stopCapture()
        audioEngine?.releasePlayback()
        audioEngine?.abandonAudioFocus()
        onAudioLevel(0f)
        runCatching { transport.disconnect() }
    }
}
