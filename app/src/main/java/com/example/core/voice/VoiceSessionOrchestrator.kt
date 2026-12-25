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

/**
 * Clean finite state machine orchestrating Route A Voice-to-Voice sessions:
 * `IDLE -> CONNECTING -> LISTENING -> THINKING -> SPEAKING -> RECONNECTING -> ERROR`
 *
 * Non-negotiable invariants:
 * - ZERO automatic model switching.
 * - ZERO automatic provider switching.
 * - ZERO automatic API key rotation.
 * - ZERO silent downgrade between Native Live and Streaming STT -> Brain -> TTS.
 * - On transient [VoiceError.NetworkDisconnected] while user session is active, reconnects
 *   with capped exponential backoff (`1s, 2s, 4s, 8s`) using the EXACT SAME locked slots.
 * - On non-recoverable errors (401, 429, 503, EndpointIncompatible, SlotNotConfigured,
 *   MicPermissionDenied, AudioHardwareFailure, ProtocolError), stops retries immediately and
 *   surfaces the typed [VoiceError] without altering any locked slot.
 */
class VoiceSessionOrchestrator(
    private val ownScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val reconnectBackoffMs: List<Long> = DEFAULT_RECONNECT_BACKOFF_MS,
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

    private val reconnectAttempt = AtomicInteger(0)
    private var reconnectJob: Job? = null
    private var currentStarter: (suspend (attempt: Int) -> Unit)? = null
    private var currentStopper: (suspend () -> Unit)? = null
    private var currentMuteSetter: ((Boolean) -> Unit)? = null
    private var currentBargeInHandler: (suspend () -> Unit)? = null

    fun attachServiceScope(scope: CoroutineScope?) {
        serviceScope = scope
    }

    /**
     * Starts a voice session bound to a single locked configuration lambda (`starter`).
     * Reconnection invokes the EXACT SAME `starter` without mutating provider, model, or key.
     */
    fun startSession(
        starter: suspend (attempt: Int) -> Unit,
        stopper: suspend () -> Unit,
        onMuteChanged: (Boolean) -> Unit = {},
        onBargeIn: suspend () -> Unit = {}
    ) {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.set(0)
        _lastVoiceError.value = null
        _isUserVoiceSessionActive.value = true
        _state.value = VoiceSessionState.CONNECTING
        currentStarter = starter
        currentStopper = stopper
        currentMuteSetter = onMuteChanged
        currentBargeInHandler = onBargeIn

        activeScope.launch {
            runCatching { stopper() }
            if (!_isUserVoiceSessionActive.value) return@launch
            starter(0)
        }
    }

    fun onStateUpdate(newState: VoiceSessionState) {
        if (!_isUserVoiceSessionActive.value && newState != VoiceSessionState.IDLE && newState != VoiceSessionState.ERROR) {
            return
        }
        if (newState == VoiceSessionState.LISTENING || newState == VoiceSessionState.SPEAKING) {
            reconnectAttempt.set(0)
            _lastVoiceError.value = null
        }
        _state.value = newState
    }

    fun onAudioLevel(level: Float) {
        _audioLevel.value = level.coerceIn(0f, 1f)
    }

    /**
     * Handles any typed [VoiceError].
     * - Recoverable `NetworkDisconnected`: retries with `1s, 2s, 4s, 8s` backoff using the EXACT same locked slot.
     * - All other errors (including `401`, `429`, `503`, `EndpointIncompatible`, `SlotNotConfigured`):
     *   halts retries immediately and exposes the error cleanly without modifying any locked slot.
     */
    fun onError(error: VoiceError) {
        _lastVoiceError.value = error
        if (!_isUserVoiceSessionActive.value || !error.isRecoverable) {
            reconnectJob?.cancel()
            reconnectJob = null
            _audioLevel.value = 0f
            _state.value = VoiceSessionState.ERROR
            if (!error.isRecoverable) {
                val stopper = currentStopper
                _isUserVoiceSessionActive.value = false
                if (stopper != null) {
                    activeScope.launch { runCatching { stopper() } }
                }
            }
            return
        }

        scheduleSameModelReconnect(error)
    }

    private fun scheduleSameModelReconnect(error: VoiceError) {
        val starter = currentStarter ?: return
        if (reconnectJob?.isActive == true) return
        val attemptIdx = reconnectAttempt.getAndIncrement()
        val waitMs = reconnectBackoffMs.getOrElse(attemptIdx) { reconnectBackoffMs.last() }
        _lastVoiceError.value = error
        _state.value = VoiceSessionState.RECONNECTING
        _audioLevel.value = 0f

        reconnectJob = activeScope.launch {
            delayFn(waitMs)
            reconnectJob = null
            if (!_isUserVoiceSessionActive.value) return@launch
            _state.value = VoiceSessionState.CONNECTING
            starter(attemptIdx + 1)
        }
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
        _isUserVoiceSessionActive.value = false
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt.set(0)
        val stopper = currentStopper
        currentStarter = null
        currentStopper = null
        currentMuteSetter = null
        currentBargeInHandler = null
        _audioLevel.value = 0f
        _isMuted.value = false
        _state.value = VoiceSessionState.IDLE
        if (stopper != null) {
            activeScope.launch { runCatching { stopper() } }
        }
    }

    companion object {
        val DEFAULT_RECONNECT_BACKOFF_MS: List<Long> = listOf(1000L, 2000L, 4000L, 8000L)
    }
}
