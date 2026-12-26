package com.example.core.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pipeline 1: Native Speech-to-Speech over a transport-agnostic [AudioTransport].
 * - Uses ONLY the locked `liveVoiceSlot` (zero cross-model or cross-pipeline fallback).
 * - Waits strictly for BOTH `TransportEvent.Connected` (`setupComplete`/`session.updated`)
 *   AND verified `AudioRecord` readiness BEFORE entering `READY` -> `LISTENING`.
 * - Keeps the Live WebSocket + `AudioRecord` continuously open across all turns (zero per-turn reconnects).
 * - Uses a SINGLE bounded `Channel(capacity = 32, DROP_OLDEST)` drained by one dedicated sender
 *   coroutine (zero per-frame coroutine allocation, ordered FIFO frames, backpressure-safe).
 * - Uses monotonic `sessionGenerationId` and `turnGenerationId` so stale callbacks from a stopped
 *   session or interrupted turn can NEVER overwrite newer state.
 * - Integrates 350ms pre-roll PCM, sustained barge-in, slow-provider >5s stage hints, and monotonic
 *   [VoiceLatencyTracker] telemetry.
 */
class NativeSpeechToSpeechPipeline(
    private val transport: AudioTransport,
    private val audioEngine: AudioCapturePlaybackEngine? = null,
    private val vad: VoiceActivityDetector = VoiceActivityDetector(),
    private val latencyTracker: VoiceLatencyTracker = VoiceLatencyTracker(),
    private val onStateChanged: (VoiceSessionState) -> Unit = {},
    private val onAudioLevel: (Float) -> Unit = {},
    private val onStageHint: (String?) -> Unit = {},
    private val onUserTranscript: (text: String, isFinal: Boolean) -> Unit = { _, _ -> },
    private val onAssistantTranscript: (text: String, isFinal: Boolean) -> Unit = { _, _ -> },
    private val toolCallHandler: VoiceToolCallHandler? = null,
    private val onResumptionHandle: (handle: String) -> Unit = {},
    private val onError: (VoiceError) -> Unit = {},
    private val onDisconnected: (code: Int, reason: String) -> Unit = { _, _ -> }
) {
    private var eventJob: Job? = null
    private var audioSenderJob: Job? = null
    private var slowResponseHintJob: Job? = null
    private var audioSendChannel: Channel<ByteArray>? = null

    private val active = AtomicBoolean(false)
    private val assistantSpeaking = AtomicBoolean(false)
    private val sessionGenerationId = AtomicLong(0L)
    private val turnGenerationId = AtomicLong(0L)

    @Volatile
    private var activeLatencyTurnId: Long = 0L
    @Volatile
    private var serverVadEnabled: Boolean = true

    @Volatile
    var latestResumptionHandle: String? = null
        private set

    val isActive: Boolean get() = active.get()
    internal val currentSessionGeneration: Long get() = sessionGenerationId.get()
    internal val currentTurnGeneration: Long get() = turnGenerationId.get()
    internal val isServerVadEnabled: Boolean get() = serverVadEnabled

    suspend fun start(
        config: TransportSessionConfig,
        scope: CoroutineScope,
        skipAudioHardware: Boolean = false,
        preserveMute: Boolean = false,
        serverVadEnabled: Boolean = true
    ) {
        stop()
        val mySessionGen = sessionGenerationId.incrementAndGet()
        val myTurnGen = turnGenerationId.incrementAndGet()
        this.serverVadEnabled = serverVadEnabled
        active.set(true)
        assistantSpeaking.set(false)
        activeLatencyTurnId = 0L
        vad.reset()
        onStageHint(null)
        onStateChanged(VoiceSessionState.CONNECTING)

        // Single dedicated bounded audio-send channel & FIFO consumer (capacity = 32, DROP_OLDEST)
        val channel = Channel<ByteArray>(capacity = AUDIO_SEND_CHANNEL_CAPACITY, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        audioSendChannel = channel
        audioSenderJob = scope.launch(Dispatchers.IO) {
            for (pcm in channel) {
                if (!active.get() || sessionGenerationId.get() != mySessionGen) break
                if (pcm.isNotEmpty()) {
                    transport.sendAudioChunk(pcm, config.inputSampleRateHz)
                }
            }
        }

        eventJob = scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                if (!active.get() || sessionGenerationId.get() != mySessionGen) return@collect
                when (event) {
                    TransportEvent.Connected -> {
                        if (!skipAudioHardware && audioEngine != null) {
                            audioEngine.requestAudioFocus()
                            val micErr = audioEngine.startCapture(
                                scope = scope,
                                sampleRateHz = config.inputSampleRateHz,
                                resetMute = !preserveMute,
                                onCaptureError = { err ->
                                    if (active.get() && sessionGenerationId.get() == mySessionGen) {
                                        onError(err)
                                    }
                                }
                            ) { chunk, length, rms ->
                                if (!active.get() || sessionGenerationId.get() != mySessionGen) return@startCapture
                                onAudioLevel(rms)
                                if (chunk.isEmpty() || length <= 0) return@startCapture

                                if (!vad.isSpeechActive && !assistantSpeaking.get()) {
                                    vad.pushPreRollFrame(chunk, length)
                                }

                                val signals = vad.processFrame(
                                    rmsLevel = rms,
                                    nowMs = System.currentTimeMillis(),
                                    isAssistantSpeaking = assistantSpeaking.get()
                                )

                                if (VadSignal.BargeInDetected in signals) {
                                    val newTurnGen = turnGenerationId.incrementAndGet()
                                    slowResponseHintJob?.cancel()
                                    onStageHint(null)
                                    assistantSpeaking.set(false)
                                    activeLatencyTurnId = 0L
                                    audioEngine.flushPlayback()
                                    scope.launch(Dispatchers.IO) {
                                        if (sessionGenerationId.get() == mySessionGen && turnGenerationId.get() == newTurnGen) {
                                            transport.cancelCurrentResponse()
                                        }
                                    }
                                    onStateChanged(VoiceSessionState.LISTENING)
                                    val preRoll = vad.drainPreRoll()
                                    if (preRoll.isNotEmpty()) {
                                        channel.trySend(preRoll)
                                    }
                                } else if (VadSignal.SpeechStart in signals) {
                                    val preRoll = vad.drainPreRoll()
                                    if (preRoll.isNotEmpty()) {
                                        channel.trySend(preRoll)
                                    }
                                }

                                channel.trySend(if (length == chunk.size) chunk else chunk.copyOf(length))

                                if (VadSignal.SpeechEnd in signals) {
                                    // Local RMS is used strictly for barge-in, pre-roll, and latency telemetry
                                    // when server-side VAD is active; only commit turn client-side if server VAD is disabled.
                                    if (!this@NativeSpeechToSpeechPipeline.serverVadEnabled) {
                                        scope.launch(Dispatchers.IO) {
                                            if (active.get() && sessionGenerationId.get() == mySessionGen) {
                                                transport.signalEndOfUserTurn()
                                            }
                                        }
                                    }
                                    val turnId = latencyTracker.startTurn(
                                        pipelineMode = VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH.name,
                                        providerLabel = config.providerLabel,
                                        modelId = config.modelId,
                                        speechEndDetectionMs = vad.lastCommitSilenceMs
                                    )
                                    activeLatencyTurnId = turnId
                                    scheduleSlowResponseHint(
                                        scope = scope,
                                        expectedSessionGen = mySessionGen,
                                        expectedTurnGen = turnGenerationId.get(),
                                        providerLabel = config.providerLabel,
                                        targetSec = config.responseTimeLimitSec
                                    )
                                }
                            }
                            if (micErr != null) {
                                onError(micErr)
                                return@collect
                            }
                        }
                        if (sessionGenerationId.get() == mySessionGen) {
                            onStateChanged(VoiceSessionState.READY)
                            onStateChanged(VoiceSessionState.LISTENING)
                        }
                    }
                    is TransportEvent.AudioChunk -> {
                        if (sessionGenerationId.get() != mySessionGen) return@collect
                        slowResponseHintJob?.cancel()
                        onStageHint(null)
                        val chunkTurnGen = turnGenerationId.get()
                        if (activeLatencyTurnId == 0L) {
                            activeLatencyTurnId = latencyTracker.startTurn(
                                pipelineMode = VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH.name,
                                providerLabel = config.providerLabel,
                                modelId = config.modelId
                            )
                        }
                        val trackedTurnId = activeLatencyTurnId
                        latencyTracker.markTtsFirstAudioByte(trackedTurnId)
                        assistantSpeaking.set(true)
                        onStateChanged(VoiceSessionState.SPEAKING)
                        if (audioEngine != null) {
                            audioEngine.enqueuePlayback(
                                pcm16 = event.pcm16,
                                sampleRateHz = event.sampleRateHz,
                                scope = scope,
                                onFirstAudible = {
                                    latencyTracker.markFirstAudibleFrame(trackedTurnId)
                                }
                            ) { playing ->
                                if (!playing && active.get() &&
                                    sessionGenerationId.get() == mySessionGen &&
                                    turnGenerationId.get() == chunkTurnGen &&
                                    assistantSpeaking.get()
                                ) {
                                    assistantSpeaking.set(false)
                                    vad.resetAfterAssistantTurn()
                                    onStateChanged(VoiceSessionState.LISTENING)
                                }
                            }
                        } else {
                            latencyTracker.markFirstAudibleFrame(trackedTurnId)
                        }
                    }
                    is TransportEvent.UserTranscript -> {
                        onUserTranscript(event.text, event.isFinal)
                    }
                    is TransportEvent.AssistantTranscript -> {
                        if (activeLatencyTurnId > 0L) {
                            latencyTracker.markAiFirstToken(activeLatencyTurnId)
                        }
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
                        val callTurnGen = turnGenerationId.get()
                        scope.launch(Dispatchers.IO) {
                            if (!active.get() || sessionGenerationId.get() != mySessionGen || turnGenerationId.get() != callTurnGen) {
                                return@launch
                            }
                            val resultText = runCatching {
                                toolCallHandler?.invoke(event.callId, event.name, event.args)
                                    ?: "No tool handler registered for ${event.name}."
                            }.getOrElse { e ->
                                "Tool error (${event.name}): ${sanitizePlainText(e.localizedMessage ?: "failed")}"
                            }
                            if (!active.get() || sessionGenerationId.get() != mySessionGen || turnGenerationId.get() != callTurnGen) {
                                return@launch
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
                        turnGenerationId.incrementAndGet()
                        slowResponseHintJob?.cancel()
                        onStageHint(null)
                        assistantSpeaking.set(false)
                        activeLatencyTurnId = 0L
                        audioEngine?.flushPlayback()
                        vad.resetAfterAssistantTurn()
                        onStateChanged(VoiceSessionState.LISTENING)
                    }
                    TransportEvent.TurnComplete -> {
                        slowResponseHintJob?.cancel()
                        onStageHint(null)
                        activeLatencyTurnId = 0L
                        val expectedGen = turnGenerationId.get()
                        if (audioEngine?.playing != true) {
                            assistantSpeaking.set(false)
                            vad.resetAfterAssistantTurn()
                            onStateChanged(VoiceSessionState.LISTENING)
                        } else {
                            // Ensure Turn 2 capture unlocks cleanly after AudioTrack drains even if callback races TurnComplete
                            scope.launch(Dispatchers.IO) {
                                val start = System.currentTimeMillis()
                                while (active.get() &&
                                    sessionGenerationId.get() == mySessionGen &&
                                    turnGenerationId.get() == expectedGen &&
                                    audioEngine.playing &&
                                    (System.currentTimeMillis() - start) < 3_500L
                                ) {
                                    delay(30L)
                                }
                                if (active.get() &&
                                    sessionGenerationId.get() == mySessionGen &&
                                    turnGenerationId.get() == expectedGen &&
                                    assistantSpeaking.getAndSet(false)
                                ) {
                                    vad.resetAfterAssistantTurn()
                                    onStateChanged(VoiceSessionState.LISTENING)
                                }
                            }
                        }
                    }
                    is TransportEvent.Error -> {
                        slowResponseHintJob?.cancel()
                        onStageHint(null)
                        onError(event.error)
                    }
                    is TransportEvent.Disconnected -> {
                        slowResponseHintJob?.cancel()
                        onStageHint(null)
                        assistantSpeaking.set(false)
                        if (sessionGenerationId.get() == mySessionGen) {
                            onDisconnected(event.code, event.reason)
                        }
                    }
                }
            }
        }

        transport.connect(config)
        if (myTurnGen < 0L) return // unreachable; keeps turnGen referenced cleanly
    }

    private fun scheduleSlowResponseHint(
        scope: CoroutineScope,
        expectedSessionGen: Long,
        expectedTurnGen: Long,
        @Suppress("UNUSED_PARAMETER") providerLabel: String,
        targetSec: Int = 3
    ) {
        slowResponseHintJob?.cancel()
        val hintDelayMs = targetSec.coerceIn(1, 15) * 1000L
        slowResponseHintJob = scope.launch(Dispatchers.IO) {
            delay(hintDelayMs)
            if (active.get() &&
                sessionGenerationId.get() == expectedSessionGen &&
                turnGenerationId.get() == expectedTurnGen &&
                !assistantSpeaking.get()
            ) {
                onStageHint("Generating...")
            }
        }
    }

    suspend fun sendTypedText(text: String) {
        if (!active.get() || text.isBlank()) return
        onStateChanged(VoiceSessionState.THINKING)
        transport.sendTextMessage(text)
    }

    suspend fun bargeInInterrupt() {
        turnGenerationId.incrementAndGet()
        slowResponseHintJob?.cancel()
        onStageHint(null)
        assistantSpeaking.set(false)
        activeLatencyTurnId = 0L
        audioEngine?.flushPlayback()
        vad.resetAfterAssistantTurn()
        transport.cancelCurrentResponse()
        if (active.get()) {
            onStateChanged(VoiceSessionState.LISTENING)
        }
    }

    fun setMuted(muted: Boolean) {
        audioEngine?.setMuted(muted)
    }

    suspend fun stop() {
        sessionGenerationId.incrementAndGet()
        turnGenerationId.incrementAndGet()
        active.set(false)
        assistantSpeaking.set(false)
        activeLatencyTurnId = 0L
        slowResponseHintJob?.cancel()
        slowResponseHintJob = null
        onStageHint(null)
        audioSendChannel?.close()
        audioSendChannel = null
        audioSenderJob?.cancel()
        audioSenderJob = null
        eventJob?.cancel()
        eventJob = null
        audioEngine?.stopCapture()
        audioEngine?.releasePlayback()
        audioEngine?.abandonAudioFocus()
        onAudioLevel(0f)
        runCatching { transport.disconnect() }
    }

    companion object {
        const val AUDIO_SEND_CHANNEL_CAPACITY = 32
    }
}
