package com.example.core.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Full 11-state finite state machine orchestrating Route A Voice-to-Voice sessions:
 * `IDLE -> CONNECTING -> READY -> LISTENING -> TRANSCRIBING -> THINKING -> SPEAKING -> RECONNECTING -> PAUSED -> ERROR -> STOPPED`
 *
 * Non-negotiable invariants:
 * - ZERO automatic model switching, provider switching, voice switching, or API key rotation.
 * - ZERO silent downgrade between Native Live and Streaming STT -> Brain -> TTS.
 * - On recoverable network disconnects / timeouts while active, reconnects with bounded
 *   exponential backoff (`1s, 2s, 4s`, max **3 retries**) using the EXACT SAME locked slots.
 * - On non-recoverable errors (400, 401, 403, 404, 429, 503, SlotNotConfigured,
 *   MicPermissionDenied, AudioHardwareFailure, ProtocolError), stops retries immediately and
 *   exposes the structured [VoiceError] (failedStage, lockedModelId, actionableReason).
 * - Stage watchdogs prevent indefinite hangs in `CONNECTING`, `TRANSCRIBING`, and `THINKING`
 *   without cutting off valid ongoing speech in `LISTENING` or `SPEAKING`.
 */
class VoiceSessionOrchestrator(
    private val ownScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val reconnectBackoffMs: List<Long> = DEFAULT_RECONNECT_BACKOFF_MS,
    private val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
    private val connectingTimeoutMs: Long = DEFAULT_CONNECTING_TIMEOUT_MS,
    private val transcribingTimeoutMs: Long = DEFAULT_TRANSCRIBING_TIMEOUT_MS,
    private val thinkingTimeoutMs: Long = DEFAULT_THINKING_TIMEOUT_MS,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) }
) {
    private val _state = MutableStateFlow(VoiceSessionState.IDLE)
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    private val _lastVoiceError = MutableStateFlow<VoiceError?>(null)
    val lastVoiceError: StateFlow<VoiceError?> = _lastVoiceError.asStateFlow()

    private val _isUserVoiceSessionActive = MutableStateFlow(false)
    val isUserVoiceSessionActive: StateFlow<Boolean> = _isUserVoiceSessionActive.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    @Volatile
    private var serviceScope: CoroutineScope? = null
    private val activeScope: CoroutineScope get() = serviceScope ?: ownScope

    private val sessionSeq = AtomicLong(0L)
    @Volatile
    private var activeSessionId: Long = 0L

    private val reconnectAttempt = AtomicInteger(0)
    private var reconnectJob: Job? = null
    private var stageWatchdogJob: Job? = null
    private var currentStarter: (suspend (attempt: Int) -> Unit)? = null
    private var currentStopper: (suspend () -> Unit)? = null
    private var currentMuteSetter: ((Boolean) -> Unit)? = null
    private var currentBargeInHandler: (suspend () -> Unit)? = null

    val isReconnecting: Boolean get() = _state.value == VoiceSessionState.RECONNECTING
    val lastReconnectAttempt: Int get() = reconnectAttempt.get()

    fun currentSessionId(): Long = sessionSeq.get()

    fun attachServiceScope(scope: CoroutineScope?) {
        serviceScope = scope
    }

    fun startSession(
        starter: suspend (attempt: Int) -> Unit,
        stopper: suspend () -> Unit,
        onMuteChanged: (Boolean) -> Unit = {},
        onBargeIn: suspend () -> Unit = {},
        initialMuted: Boolean = false
    ) {
        val mySessionId = sessionSeq.incrementAndGet()
        activeSessionId = mySessionId
        reconnectJob?.cancel()
        reconnectJob = null
        cancelStageWatchdog()
        reconnectAttempt.set(0)
        _lastVoiceError.value = null
        _isMuted.value = initialMuted
        _isUserVoiceSessionActive.value = true
        _state.value = VoiceSessionState.CONNECTING
        currentStarter = starter
        currentStopper = stopper
        currentMuteSetter = onMuteChanged
        currentBargeInHandler = onBargeIn
        scheduleStageWatchdog(VoiceSessionState.CONNECTING, connectingTimeoutMs, mySessionId)

        activeScope.launch {
            runCatching { stopper() }
            if (sessionSeq.get() != mySessionId || !_isUserVoiceSessionActive.value) return@launch
            if (initialMuted) {
                currentMuteSetter?.invoke(true)
            }
            starter(0)
        }
    }

    fun onStateUpdate(newState: VoiceSessionState, sessionId: Long = activeSessionId) {
        if (sessionId != sessionSeq.get()) return
        if (!_isUserVoiceSessionActive.value &&
            newState != VoiceSessionState.IDLE &&
            newState != VoiceSessionState.STOPPED &&
            newState != VoiceSessionState.ERROR
        ) {
            return
        }
        if (newState == VoiceSessionState.READY ||
            newState == VoiceSessionState.LISTENING ||
            newState == VoiceSessionState.SPEAKING
        ) {
            reconnectAttempt.set(0)
            _lastVoiceError.value = null
        }
        _state.value = newState
        when (newState) {
            VoiceSessionState.CONNECTING -> scheduleStageWatchdog(newState, connectingTimeoutMs, sessionId)
            VoiceSessionState.TRANSCRIBING -> scheduleStageWatchdog(newState, transcribingTimeoutMs, sessionId)
            VoiceSessionState.THINKING -> scheduleStageWatchdog(newState, thinkingTimeoutMs, sessionId)
            else -> cancelStageWatchdog()
        }
    }

    fun onAudioLevel(level: Float) {
        _audioLevel.value = level.coerceIn(0f, 1f)
    }

    fun pause() {
        if (!_isUserVoiceSessionActive.value) return
        cancelStageWatchdog()
        setMuted(true)
        _audioLevel.value = 0f
        _state.value = VoiceSessionState.PAUSED
    }

    fun resume() {
        if (!_isUserVoiceSessionActive.value) return
        setMuted(false)
        _state.value = VoiceSessionState.LISTENING
    }

    /**
     * Handles any typed [VoiceError]:
     * - Recoverable (`NetworkDisconnected` / `RequestTimeout`): retries with bounded
     *   exponential backoff (`1s, 2s, 4s`, max 3 retries) using the EXACT same locked slot.
     * - Exhausted retries or non-recoverable errors (400, 401, 403, 404, 429, 503,
     *   SlotNotConfigured, MicPermissionDenied, AudioHardwareFailure, ProtocolError):
     *   halts retries immediately and exposes the structured error without changing any slot.
     */
    fun onError(error: VoiceError, sessionId: Long = activeSessionId) {
        if (sessionId != sessionSeq.get()) return
        cancelStageWatchdog()
        _lastVoiceError.value = error
        if (!_isUserVoiceSessionActive.value || !error.isRecoverable) {
            haltWithError(error, sessionId)
            return
        }

        val nextAttempt = reconnectAttempt.get()
        if (nextAttempt >= maxReconnectAttempts) {
            haltWithError(
                VoiceError.NetworkDisconnected(
                    detail = "Reconnect exhausted after $maxReconnectAttempts attempts: ${error.actionableReason}",
                    failedStage = error.failedStage,
                    lockedModelId = error.lockedModelId
                ),
                sessionId
            )
            return
        }

        scheduleSameModelReconnect(error, sessionId)
    }

    private fun haltWithError(error: VoiceError, sessionId: Long) {
        if (sessionId != sessionSeq.get()) return
        reconnectJob?.cancel()
        reconnectJob = null
        _lastVoiceError.value = error
        _audioLevel.value = 0f
        _state.value = VoiceSessionState.ERROR
        val stopper = currentStopper
        _isUserVoiceSessionActive.value = false
        if (stopper != null) {
            activeScope.launch { runCatching { stopper() } }
        }
    }

    private fun scheduleSameModelReconnect(error: VoiceError, sessionId: Long) {
        if (sessionId != sessionSeq.get() || !_isUserVoiceSessionActive.value) return
        val starter = currentStarter ?: return
        if (reconnectJob?.isActive == true) return
        val attemptIdx = reconnectAttempt.getAndIncrement()
        val waitMs = reconnectBackoffMs.getOrElse(attemptIdx) { reconnectBackoffMs.last() }
        val preservedMuted = _isMuted.value
        _lastVoiceError.value = error
        _state.value = VoiceSessionState.RECONNECTING
        _audioLevel.value = 0f

        reconnectJob = activeScope.launch {
            delayFn(waitMs)
            reconnectJob = null
            if (sessionSeq.get() != sessionId || !_isUserVoiceSessionActive.value) return@launch
            _state.value = VoiceSessionState.CONNECTING
            scheduleStageWatchdog(VoiceSessionState.CONNECTING, connectingTimeoutMs, sessionId)
            // Never auto-unmute across transient reconnects
            val keepMuted = _isMuted.value || preservedMuted
            if (keepMuted) {
                _isMuted.value = true
                currentMuteSetter?.invoke(true)
            }
            starter(attemptIdx + 1)
            if (keepMuted && sessionSeq.get() == sessionId && _isUserVoiceSessionActive.value) {
                _isMuted.value = true
                currentMuteSetter?.invoke(true)
            }
        }
    }

    private fun scheduleStageWatchdog(
        expectedState: VoiceSessionState,
        timeoutMs: Long,
        sessionId: Long = activeSessionId
    ) {
        cancelStageWatchdog()
        if (timeoutMs <= 0L) return
        stageWatchdogJob = activeScope.launch {
            delayFn(timeoutMs)
            if (sessionSeq.get() == sessionId && _isUserVoiceSessionActive.value && _state.value == expectedState) {
                onError(
                    VoiceError.RequestTimeout(
                        provider = "Active Provider",
                        failedStage = expectedState.notificationLabel(),
                        lockedModelId = "",
                        detail = "${expectedState.notificationLabel()} exceeded ${timeoutMs / 1000}s without a response"
                    ),
                    sessionId = sessionId
                )
            }
        }
    }

    private fun cancelStageWatchdog() {
        stageWatchdogJob?.cancel()
        stageWatchdogJob = null
    }

    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
        currentMuteSetter?.invoke(muted)
    }

    fun toggleMute(): Boolean {
        val next = !_isMuted.value
        setMuted(next)
        return next
    }

    fun interrupt() {
        val handler = currentBargeInHandler ?: return
        activeScope.launch {
            runCatching { handler() }
        }
    }

    fun stop() {
        activeSessionId = sessionSeq.incrementAndGet()
        _isUserVoiceSessionActive.value = false
        reconnectJob?.cancel()
        reconnectJob = null
        cancelStageWatchdog()
        reconnectAttempt.set(0)
        val stopper = currentStopper
        currentStarter = null
        currentStopper = null
        currentMuteSetter = null
        currentBargeInHandler = null
        _audioLevel.value = 0f
        _isMuted.value = false
        _state.value = VoiceSessionState.STOPPED
        if (stopper != null) {
            activeScope.launch { runCatching { stopper() } }
        }
    }

    companion object {
        val DEFAULT_RECONNECT_BACKOFF_MS: List<Long> = listOf(1000L, 2000L, 4000L)
        const val DEFAULT_MAX_RECONNECT_ATTEMPTS: Int = 3
        const val DEFAULT_CONNECTING_TIMEOUT_MS: Long = 15_000L
        const val DEFAULT_TRANSCRIBING_TIMEOUT_MS: Long = 25_000L
        const val DEFAULT_THINKING_TIMEOUT_MS: Long = 35_000L
    }
}
