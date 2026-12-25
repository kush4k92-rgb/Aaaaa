package com.example.core

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.example.data.db.ProviderProfileEntity
import com.example.service.JarvisOverlayService
import com.example.service.JarvisSessionService
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class VoiceOption(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String, // "MALE" or "FEMALE"
    val isApiVoice: Boolean = true
)

/**
 * Result of resolving which provider handles AI Voice I/O (STT/Live/TTS) vs Chat reasoning.
 */
sealed class VoiceBridgeResolution {
    data class Direct(
        val provider: ProviderProfileEntity,
        val apiKey: String
    ) : VoiceBridgeResolution()

    data class Bridged(
        val voiceProvider: ProviderProfileEntity,
        val voiceApiKey: String,
        val chatProvider: ProviderProfileEntity,
        val chatApiKey: String
    ) : VoiceBridgeResolution()

    data class Unavailable(val reason: String) : VoiceBridgeResolution()
}

/**
 * 100% User AI API SpeechSessionController (ZERO Android system TextToSpeech / SpeechRecognizer).
 * - Voice-to-Voice Primary: Native Live Audio WebSocket (Gemini Live / OpenAI Realtime)
 *   streaming 16kHz PCM16 AudioRecord (+ AcousticEchoCanceler) -> 24kHz PCM16 AudioTrack with barge-in.
 * - Voice-to-Voice Secondary (HTTP-only providers) & Voice-to-Text: 16kHz PCM16 AudioRecord with
 *   RMS VAD silence detection -> proper RIFF/WAVE (.wav) -> Provider STT / Gemini inline_data.
 * - Text-to-Voice: strictly Provider TTS (/audio/speech) or Gemini Native Audio (24kHz PCM).
 */
class SpeechSessionController(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            _lastError.value = throwable.localizedMessage ?: "Audio operation failed."
            _state.value = SessionVisualState.ERROR
            _audioLevel.value = 0f
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(SessionVisualState.IDLE)
    val state: StateFlow<SessionVisualState> = _state.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _voiceFallbackBanner = MutableStateFlow<String?>(null)
    val voiceFallbackBanner: StateFlow<String?> = _voiceFallbackBanner.asStateFlow()

    private val _transientStatusMessage = MutableStateFlow<String?>(null)
    val transientStatusMessage: StateFlow<String?> = _transientStatusMessage.asStateFlow()

    private val _ttsProgress = MutableStateFlow<String?>(null)
    val ttsProgress: StateFlow<String?> = _ttsProgress.asStateFlow()

    private val apiVoices = listOf(
        VoiceOption("api_alloy", "Provider Voice • Alloy (Neutral)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_nova", "Provider Voice • Nova (Warm)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_shimmer", "Provider Voice • Shimmer (Soft)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_onyx", "Provider Voice • Onyx (Deep)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_echo", "Provider Voice • Echo (Clear)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_Kore", "Gemini Voice • Kore (Clear)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_Aoede", "Gemini Voice • Aoede (Expressive)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_Charon", "Gemini Voice • Charon (Deep)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_Puck", "Gemini Voice • Puck (Crisp)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_Fenrir", "Gemini Voice • Fenrir (Bold)", "en-US", "MALE", isApiVoice = true)
    )

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(apiVoices)
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _audioApiReady = MutableStateFlow(true)
    val audioApiReady: StateFlow<Boolean> = _audioApiReady.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isRecordingAudio = MutableStateFlow(false)
    val isRecordingAudio: StateFlow<Boolean> = _isRecordingAudio.asStateFlow()

    /**
     * Explicit user-controlled Voice-to-Voice lock:
     * True once user taps the Reactor to start Voice-to-Voice, stays true across silence timeouts,
     * HTTP 503 fallbacks, and HTTP 429 cooldowns until the user explicitly stops it.
     */
    private val _isUserVoiceSessionActive = MutableStateFlow(false)
    val isUserVoiceSessionActive: StateFlow<Boolean> = _isUserVoiceSessionActive.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var pcmRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var recordJob: Job? = null
    private var watchdogJob: Job? = null
    private var transientStatusJob: Job? = null
    private var pcmBufferStream: ByteArrayOutputStream? = null
    private var manualRecordingActive = false
    private var vadListeningActive = false
    private var activeUseFgs = false
    private var focusRequest: AudioFocusRequest? = null
    private var liveVoiceClient: GeminiLiveVoiceClient? = null
    private var activeUserTranscriptListener: ((String) -> Unit)? = null
    internal var watchdogTimeoutMs: Long = WATCHDOG_TIMEOUT_MS
    internal var listeningWatchdogTimeoutMs: Long = LISTENING_NO_SPEECH_TIMEOUT_MS
    internal var speakingWatchdogTimeoutMs: Long = SPEAKING_WATCHDOG_MS
    @Volatile
    var liveConversationEnabled: Boolean = false
    @Volatile
    private var serviceScope: CoroutineScope? = null
    private val effectiveScope: CoroutineScope
        get() = serviceScope ?: scope

    val isLiveVoiceActive: Boolean
        get() = liveVoiceClient?.isActive == true

    @Volatile
    private var playbackCancelled = false
    @Volatile
    private var lastTtsFinishedAtMs: Long = 0L
    @Volatile
    internal var rateLimitedUntilMs: Long = 0L
    @Volatile
    private var configuredVoiceProvider: ProviderProfileEntity? = null
    @Volatile
    private var configuredVoiceApiKey: String? = null
    @Volatile
    private var configuredVoiceModelId: String = ""
    @Volatile
    private var configuredVoiceVerified: Boolean = false
    @Volatile
    private var savedProvidersList: List<ProviderProfileEntity> = emptyList()
    @Volatile
    private var savedProviderKeyLookup: ((ProviderProfileEntity) -> String?)? = null
    @Volatile
    private var discoveredGeminiModels: List<String> = emptyList()
    @Volatile
    private var lastFastAudioFallbackProvider: ProviderProfileEntity? = null
    @Volatile
    private var lastFastAudioFallbackKey: String? = null
    @Volatile
    private var lastFastAudioVoiceId: String = ""
    @Volatile
    private var activeFastAudioResultListener: ((String) -> Unit)? = null
    @Volatile
    private var fastAudioTurnActive = false
    private val wsFallbackUsedForSession = AtomicBoolean(false)
    private var fastAudioTurnJob: Job? = null
    private var rateLimitResumeJob: Job? = null
    private val conversationHistoryLock = Any()
    private val recentConversationTurns = ArrayDeque<Pair<String, String>>()
    @Volatile
    private var lastVoiceLanguageTag: String = "en-US"

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                mainHandler.post { pauseSession() }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                mainHandler.post { stopAudioPlayback() }
            }
        }
    }

    init {
        _availableVoices.value = apiVoices
    }

    fun setAudioApiReady(ready: Boolean) {
        _audioApiReady.value = ready
    }

    fun clearVoiceFallbackBanner() {
        _voiceFallbackBanner.value = null
    }

    internal fun showTransientStatus(message: String, durationMs: Long = TRANSIENT_STATUS_DURATION_MS) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        transientStatusJob?.cancel()
        _transientStatusMessage.value = clean
        transientStatusJob = scope.launch {
            delay(durationMs)
            mainHandler.post {
                if (_transientStatusMessage.value == clean) {
                    _transientStatusMessage.value = null
                }
            }
        }
    }

    internal fun isInRateLimitCooldown(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < rateLimitedUntilMs

    internal fun remainingCooldownSeconds(nowMs: Long = System.currentTimeMillis()): Long =
        ((rateLimitedUntilMs - nowMs).coerceAtLeast(0L) + 999L) / 1000L

    internal fun triggerRateLimitCooldown(nowMs: Long = System.currentTimeMillis()) {
        rateLimitedUntilMs = nowMs + RATE_LIMIT_COOLDOWN_MS
    }

    internal fun setUserVoiceSessionActiveForTest(active: Boolean) {
        _isUserVoiceSessionActive.value = active
    }

    fun updateConversationMemory(turns: List<Pair<String, String>>) {
        synchronized(conversationHistoryLock) {
            recentConversationTurns.clear()
            turns.takeLast(MAX_MEMORY_TURNS).forEach { (role, content) ->
                val clean = content.trim()
                if (clean.isNotEmpty()) {
                    recentConversationTurns.addLast(role to clean.take(600))
                }
            }
        }
    }

    fun appendConversationTurn(role: String, content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        synchronized(conversationHistoryLock) {
            recentConversationTurns.addLast(role to clean.take(600))
            while (recentConversationTurns.size > MAX_MEMORY_TURNS) {
                recentConversationTurns.removeFirst()
            }
        }
    }

    internal fun getConversationMemorySnapshot(): List<Pair<String, String>> =
        synchronized(conversationHistoryLock) { recentConversationTurns.toList() }

    internal fun buildConversationMemoryPromptBlock(): String {
        val turns = getConversationMemorySnapshot()
        if (turns.isEmpty()) return ""
        return buildString {
            append("\nRecent conversation memory (maintain continuity seamlessly):\n")
            turns.takeLast(MAX_MEMORY_TURNS).forEach { (role, text) ->
                val speaker = if (role.equals("assistant", ignoreCase = true) || role.equals("model", ignoreCase = true)) {
                    "JARVIS"
                } else {
                    "User"
                }
                append("$speaker: ").append(text.replace(Regex("\\s+"), " ").take(260)).append("\n")
            }
        }
    }

    internal fun findAlternateVoiceKey(excludeApiKey: String): Pair<ProviderProfileEntity, String>? {
        val lookup = savedProviderKeyLookup ?: return null
        val excluded = excludeApiKey.trim()
        for (p in savedProvidersList) {
            val k = lookup(p)?.trim().orEmpty()
            if (k.isNotBlank() && k != excluded && isVoiceCapableProvider(p, k)) {
                return p to k
            }
        }
        return null
    }

    fun attachServiceScope(scope: CoroutineScope?) {
        serviceScope = scope
    }

    /**
     * Immediately binds the active verified voice model, provider profile, API key, saved provider list
     * (for Cross-Provider Voice Bridge), and Live Conversation Loop toggle so Voice-to-Voice and TTS
     * never read stale/empty settings after saving/editing a provider or app restart.
     */
    fun updateSavedProvidersForVoiceBridge(
        activeProvider: ProviderProfileEntity?,
        activeApiKey: String?,
        allProviders: List<ProviderProfileEntity>,
        keyLookup: (ProviderProfileEntity) -> String?,
        voiceModelId: String,
        verified: Boolean,
        liveConversation: Boolean
    ) {
        savedProvidersList = allProviders
        savedProviderKeyLookup = keyLookup
        liveConversationEnabled = liveConversation
        updateActiveVoiceConfig(
            provider = activeProvider,
            apiKey = activeApiKey,
            voiceModelId = voiceModelId,
            verified = verified
        )
    }

    fun updateActiveVoiceConfig(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        voiceModelId: String,
        verified: Boolean
    ) {
        val cleanModel = voiceModelId.trim()
        configuredVoiceProvider = if (provider != null && cleanModel.isNotBlank()) {
            provider.copy(modelId = cleanModel)
        } else {
            provider
        }
        configuredVoiceApiKey = apiKey?.trim()?.takeIf { it.isNotBlank() }
        configuredVoiceModelId = cleanModel
        configuredVoiceVerified = verified
        val bridgeReady = resolveActiveVoiceBridge() !is VoiceBridgeResolution.Unavailable
        _audioApiReady.value = verified || bridgeReady || (provider != null && cleanModel.isNotBlank() && (!apiKey.isNullOrBlank() || isLoopback(provider.baseUrl)))
        if (verified && cleanModel.isNotBlank()) {
            _voiceFallbackBanner.value = null
        }
    }

    /**
     * Resolves the voice provider using the Smart Cross-Provider Voice Bridge:
     * - Active provider is Gemini or OpenAI -> Direct.
     * - Active provider is Text-Only (OpenRouter, DeepSeek, Claude, custom proxy) -> Bridged to saved Gemini/OpenAI key.
     * - No voice-capable key saved -> Unavailable with exact user-facing message.
     */
    fun resolveActiveVoiceBridge(
        explicitActiveProvider: ProviderProfileEntity? = null,
        explicitActiveKey: String? = null
    ): VoiceBridgeResolution {
        val activeProv = explicitActiveProvider ?: configuredVoiceProvider
        val activeKey = explicitActiveKey?.trim()?.takeIf { it.isNotBlank() } ?: configuredVoiceApiKey
        val lookup = savedProviderKeyLookup ?: { p ->
            if (activeProv != null && p.id == activeProv.id) activeKey else null
        }
        return resolveVoiceBridge(
            activeProvider = activeProv,
            activeApiKey = activeKey,
            savedProviders = savedProvidersList,
            keyLookup = lookup
        )
    }

    internal fun resolveEffectiveVoiceTarget(
        explicitProvider: ProviderProfileEntity?,
        explicitApiKey: String?
    ): Pair<ProviderProfileEntity?, String?> {
        val savedProv = configuredVoiceProvider
        val savedKey = configuredVoiceApiKey
        val savedModel = configuredVoiceModelId

        val baseProv = explicitProvider ?: savedProv ?: return null to null
        val effectiveModel = when {
            savedModel.isNotBlank() && (configuredVoiceVerified || explicitProvider == null || !isVoiceCapableModelId(baseProv.modelId)) -> savedModel
            baseProv.modelId.isNotBlank() -> baseProv.modelId
            else -> savedModel
        }
        val effectiveProv = if (effectiveModel.isNotBlank()) baseProv.copy(modelId = effectiveModel) else baseProv
        val effectiveKey = explicitApiKey?.trim()?.takeIf { it.isNotBlank() } ?: savedKey
        return effectiveProv to effectiveKey
    }

    private fun isVoiceCapableModelId(modelId: String): Boolean {
        val l = modelId.lowercase(Locale.ROOT)
        return l.contains("native-audio") || l.contains("live") || l.contains("realtime") || l.contains("tts") || l.contains("audio")
    }

    internal fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun scheduleWatchdog(expectedState: SessionVisualState) {
        cancelWatchdog()
        val timeout = when (expectedState) {
            SessionVisualState.LISTENING -> listeningWatchdogTimeoutMs.coerceAtLeast(100L)
            SessionVisualState.TRANSCRIBING,
            SessionVisualState.THINKING -> watchdogTimeoutMs.coerceAtLeast(100L)
            SessionVisualState.SPEAKING -> speakingWatchdogTimeoutMs.coerceAtLeast(100L)
            else -> return
        }
        watchdogJob = effectiveScope.launch {
            delay(timeout)
            mainHandler.post {
                if (_state.value == expectedState) {
                    recoverFromStalledState(expectedState)
                }
            }
        }
    }

    internal fun recoverFromStalledState(stalledState: SessionVisualState) {
        cancelWatchdog()
        stopPcmCaptureInternal()
        if (stalledState == SessionVisualState.SPEAKING) {
            stopAudioPlayback()
        }
        _ttsProgress.value = null
        _audioLevel.value = 0f
        when (stalledState) {
            SessionVisualState.LISTENING -> {
                if (_isUserVoiceSessionActive.value) {
                    // Never drop an always-on user voice session on silence timeout — stay silently in LISTENING.
                    _lastError.value = null
                    _state.value = SessionVisualState.LISTENING
                    notifyStatusIfRunning("Listening...")
                    scheduleWatchdog(SessionVisualState.LISTENING)
                } else {
                    _lastError.value = NO_SPEECH_MESSAGE
                    showTransientStatus(NO_SPEECH_MESSAGE)
                    if (liveConversationEnabled && isLiveVoiceActive) {
                        _state.value = SessionVisualState.LISTENING
                        notifyStatusIfRunning("Listening...")
                        scheduleWatchdog(SessionVisualState.LISTENING)
                    } else {
                        liveVoiceClient?.stop()
                        _state.value = SessionVisualState.IDLE
                        notifyStatusIfRunning("Ready")
                    }
                }
            }
            SessionVisualState.SPEAKING -> {
                if (_isUserVoiceSessionActive.value || liveConversationEnabled) {
                    _state.value = SessionVisualState.IDLE
                    notifyStatusIfRunning("Ready")
                    effectiveScope.launch {
                        delay(ECHO_COOLDOWN_MS)
                        mainHandler.post {
                            if ((_isUserVoiceSessionActive.value || liveConversationEnabled) && _state.value == SessionVisualState.IDLE) {
                                _state.value = SessionVisualState.LISTENING
                                notifyStatusIfRunning("Listening...")
                                scheduleWatchdog(SessionVisualState.LISTENING)
                            }
                        }
                    }
                } else {
                    _state.value = SessionVisualState.IDLE
                    notifyStatusIfRunning("Ready")
                }
            }
            else -> {
                if (_isUserVoiceSessionActive.value) {
                    // Recover cleanly back to LISTENING instead of killing the user's session.
                    showTransientStatus("${stalledState.statusPill} busy — resuming...")
                    _state.value = SessionVisualState.LISTENING
                    notifyStatusIfRunning("Listening...")
                    scheduleWatchdog(SessionVisualState.LISTENING)
                } else {
                    val msg = "${stalledState.statusPill} timed out — tap reactor to retry."
                    _lastError.value = msg
                    showTransientStatus("${stalledState.statusPill} timed out")
                    _state.value = SessionVisualState.IDLE
                    notifyStatusIfRunning("Ready")
                }
            }
        }
    }

    /**
     * Fatal error latch: transitions ONCE to ERROR, stops listening/recording/playback,
     * shows the short reason on Home StatusPill for 3s, and never substitutes Android system TTS.
     */
    internal fun latchFatalVoiceError(message: String, showActionBanner: Boolean = false) {
        cancelWatchdog()
        rateLimitResumeJob?.cancel()
        rateLimitResumeJob = null
        fastAudioTurnJob?.cancel()
        fastAudioTurnJob = null
        fastAudioTurnActive = false
        _isUserVoiceSessionActive.value = false
        stopPcmCaptureInternal()
        stopAudioPlayback()
        _audioLevel.value = 0f
        val cleanMsg = message.replace(Regex("\\s+"), " ").trim().ifBlank { "Voice connection failed." }
        _lastError.value = cleanMsg
        val short = shortStatusLabel(cleanMsg)
        showTransientStatus(short)
        if (showActionBanner) {
            _voiceFallbackBanner.value = cleanMsg
        }
        _state.value = SessionVisualState.ERROR
        notifyStatusIfRunning("Error: $short")
    }

    /**
     * Graceful HTTP 429 cooldown that keeps isUserVoiceSessionActive = true, displays a calm amber
     * pill ("API busy — resuming in 15s..."), and automatically resumes LISTENING afterward.
     */
    internal fun handleRateLimitCooldownAndResume(
        provider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        voiceId: String = "",
        cooldownMs: Long = RATE_LIMIT_COOLDOWN_MS,
        onResume: (() -> Unit)? = null
    ) {
        rateLimitedUntilMs = System.currentTimeMillis() + cooldownMs
        val totalSec = ((cooldownMs + 999L) / 1000L).coerceAtLeast(1L)
        if (!_isUserVoiceSessionActive.value) {
            val msg = "API busy — resuming in ${totalSec}s..."
            _lastError.value = RATE_LIMIT_429_MESSAGE
            _voiceFallbackBanner.value = RATE_LIMIT_429_MESSAGE
            showTransientStatus(msg, durationMs = cooldownMs.coerceAtLeast(1500L))
            _state.value = SessionVisualState.IDLE
            notifyStatusIfRunning(msg)
            return
        }
        cancelWatchdog()
        fastAudioTurnJob?.cancel()
        fastAudioTurnJob = null
        fastAudioTurnActive = false
        stopPcmCaptureInternal()
        _audioLevel.value = 0f
        _lastError.value = null
        _voiceFallbackBanner.value = null
        rateLimitResumeJob?.cancel()
        val initialMsg = "API busy — resuming in ${totalSec}s..."
        _ttsProgress.value = initialMsg
        showTransientStatus(initialMsg, durationMs = cooldownMs + 500L)
        _state.value = SessionVisualState.PAUSED
        notifyStatusIfRunning(initialMsg)

        rateLimitResumeJob = effectiveScope.launch {
            var remainingMs = cooldownMs
            while (remainingMs > 0L && _isUserVoiceSessionActive.value) {
                val secLeft = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
                val label = "API busy — resuming in ${secLeft}s..."
                mainHandler.post {
                    if (_isUserVoiceSessionActive.value) {
                        _ttsProgress.value = label
                        _transientStatusMessage.value = label
                        notifyStatusIfRunning(label)
                    }
                }
                val step = minOf(1000L, remainingMs)
                delay(step)
                remainingMs -= step
            }
            if (!_isUserVoiceSessionActive.value) return@launch
            mainHandler.post {
                _transientStatusMessage.value = null
                _ttsProgress.value = null
                if (onResume != null) {
                    onResume.invoke()
                } else if (provider != null && !apiKey.isNullOrBlank()) {
                    startFastAudioTurnFallback(provider, apiKey, voiceId, "Resuming after cooldown")
                } else {
                    _state.value = SessionVisualState.LISTENING
                    scheduleWatchdog(SessionVisualState.LISTENING)
                    notifyStatusIfRunning("Listening...")
                }
            }
        }
    }

    /**
     * Cancels any stalled Voice THINKING/TRANSCRIBING state immediately without blocking
     * so typed Chat messages never deadlock behind an active Voice session.
     */
    fun cancelThinkingForTextChat() {
        val current = _state.value
        if (current == SessionVisualState.THINKING || current == SessionVisualState.TRANSCRIBING) {
            cancelWatchdog()
            fastAudioTurnJob?.cancel()
            fastAudioTurnJob = null
            fastAudioTurnActive = false
            _ttsProgress.value = null
            _audioLevel.value = 0f
            _state.value = SessionVisualState.IDLE
            notifyStatusIfRunning("Ready")
        }
    }

    fun setState(newState: SessionVisualState, error: String? = null) {
        _state.value = newState
        _lastError.value = error
        when (newState) {
            SessionVisualState.IDLE -> {
                _audioLevel.value = 0f
                notifyStatusIfRunning("Ready")
            }
            SessionVisualState.PAUSED, SessionVisualState.ENDED -> {
                _audioLevel.value = 0f
                notifyStatusIfRunning(newState.statusPill)
            }
            SessionVisualState.LISTENING -> notifyStatusIfRunning("Listening...")
            SessionVisualState.THINKING -> notifyStatusIfRunning("Thinking...")
            SessionVisualState.SPEAKING -> notifyStatusIfRunning("Speaking...")
            SessionVisualState.ERROR -> {
                _audioLevel.value = 0f
                val reason = shortStatusLabel(error.orEmpty().ifBlank { "Voice error" })
                notifyStatusIfRunning("Error: $reason")
            }
            else -> Unit
        }
        scheduleWatchdog(newState)
    }

    fun toggleMute() {
        val next = !_isMuted.value
        _isMuted.value = next
        runCatching { audioManager.isMicrophoneMute = next }
        if (next && _state.value == SessionVisualState.LISTENING) {
            stopListening()
            _state.value = SessionVisualState.PAUSED
        }
    }

    @Suppress("DEPRECATION")
    fun toggleSpeaker() {
        val next = !_isSpeakerOn.value
        _isSpeakerOn.value = next
        runCatching {
            audioManager.mode = if (next) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            audioManager.isSpeakerphoneOn = next
        }
    }

    fun pauseSession() {
        cancelWatchdog()
        stopPcmCaptureInternal()
        stopAudioPlayback()
        _state.value = SessionVisualState.PAUSED
        _audioLevel.value = 0f
        notifyStatusIfRunning("Paused")
    }

    fun endSession(stopService: Boolean = true) {
        _isUserVoiceSessionActive.value = false
        rateLimitResumeJob?.cancel()
        rateLimitResumeJob = null
        cancelWatchdog()
        playbackCancelled = true
        wsFallbackUsedForSession.set(false)
        liveVoiceClient?.stop()
        fastAudioTurnJob?.cancel()
        fastAudioTurnJob = null
        fastAudioTurnActive = false
        stopPcmCaptureInternal()
        stopAudioPlayback()
        abandonAudioFocus()
        runCatching { audioManager.isMicrophoneMute = false }
        _isMuted.value = false
        _partialTranscript.value = ""
        _ttsProgress.value = null
        _transientStatusMessage.value = null
        _audioLevel.value = 0f
        _state.value = SessionVisualState.ENDED
        activeUseFgs = false
        if (stopService) {
            JarvisSessionService.stopSession(context)
        }
    }

    fun startLiveVoiceSession(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        voiceId: String,
        systemInstruction: String = "You are JARVIS 2.0, a calm, deeply experienced multilingual human-like voice assistant fluent in Hindi, English, Hinglish, and mixed speech.",
        discoveredModelsCsv: String = "",
        fallbackChatModelId: String = "",
        onUserTranscript: ((String) -> Unit)? = null,
        onAssistantReply: ((String) -> Unit)? = null
    ): Boolean {
        val (effectiveProv, effectiveKey) = resolveEffectiveVoiceTarget(provider, apiKey)
        if (effectiveProv == null || effectiveKey.isNullOrBlank()) return false

        val parsedModels = discoveredModelsCsv.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (parsedModels.isNotEmpty()) {
            discoveredGeminiModels = parsedModels
        }

        val resolvedModel = when (effectiveProv.protocol) {
            "gemini" -> GeminiLiveVoiceClient.resolvePreferredGeminiLiveModel(
                requestedModel = effectiveProv.modelId,
                discoveredModels = discoveredGeminiModels
            )
            "openai_compat" -> {
                val m = effectiveProv.modelId.trim()
                if (isLiveVoiceModel(m)) m else return false
            }
            else -> return false
        }
        val liveProv = effectiveProv.copy(modelId = resolvedModel)
        val fallbackModel = fallbackChatModelId.ifBlank {
            if (effectiveProv.protocol == "gemini") "gemini-2.5-flash" else effectiveProv.modelId
        }
        lastFastAudioFallbackProvider = effectiveProv.copy(modelId = fallbackModel)
        lastFastAudioFallbackKey = effectiveKey
        lastFastAudioVoiceId = voiceId
        activeFastAudioResultListener = onAssistantReply

        activeUserTranscriptListener = onUserTranscript
        wsFallbackUsedForSession.set(false)
        rateLimitResumeJob?.cancel()
        rateLimitResumeJob = null
        playbackCancelled = false
        _isUserVoiceSessionActive.value = true
        fastAudioTurnJob?.cancel()
        fastAudioTurnJob = null
        fastAudioTurnActive = false
        stopPcmCaptureInternal()
        stopAudioPlayback()
        _lastError.value = null
        _voiceFallbackBanner.value = null
        _transientStatusMessage.value = null
        requestAudioFocus()
        activeUseFgs = true
        JarvisSessionService.startVoiceSession(context, "Listening...")

        val client = liveVoiceClient ?: GeminiLiveVoiceClient(
            onStateChanged = { status, isSpeaking, isError ->
                mainHandler.post {
                    if (!isError && status.equals(NO_SPEECH_MESSAGE, ignoreCase = true)) {
                        if (_isUserVoiceSessionActive.value || liveConversationEnabled) {
                            // Stay silently in LISTENING until user speaks or explicitly taps STOP.
                            _lastError.value = null
                            _ttsProgress.value = "Listening..."
                            _state.value = SessionVisualState.LISTENING
                            scheduleWatchdog(SessionVisualState.LISTENING)
                            notifyStatusIfRunning("Listening...")
                        } else {
                            _lastError.value = NO_SPEECH_MESSAGE
                            showTransientStatus(NO_SPEECH_MESSAGE)
                            liveVoiceClient?.stop()
                            cancelWatchdog()
                            _ttsProgress.value = null
                            _audioLevel.value = 0f
                            _state.value = SessionVisualState.IDLE
                            notifyStatusIfRunning("Ready")
                        }
                        return@post
                    }
                    if (isError && status.contains("429")) {
                        val alt = lastFastAudioFallbackKey?.let { findAlternateVoiceKey(it) }
                        if (alt != null && _isUserVoiceSessionActive.value) {
                            lastFastAudioFallbackProvider = alt.first
                            lastFastAudioFallbackKey = alt.second
                            showTransientStatus("Switching API key...")
                            startFastAudioTurnFallback(alt.first, alt.second, lastFastAudioVoiceId, "Switched API key")
                        } else {
                            handleRateLimitCooldownAndResume(
                                provider = lastFastAudioFallbackProvider,
                                apiKey = lastFastAudioFallbackKey,
                                voiceId = lastFastAudioVoiceId
                            )
                        }
                        return@post
                    }
                    _ttsProgress.value = status
                    val mapped = when {
                        isError -> SessionVisualState.ERROR
                        isSpeaking -> SessionVisualState.SPEAKING
                        status.startsWith("Thinking", ignoreCase = true) -> SessionVisualState.THINKING
                        status.startsWith("Live Audio ended", ignoreCase = true) -> {
                            if (_isUserVoiceSessionActive.value) SessionVisualState.LISTENING else SessionVisualState.IDLE
                        }
                        else -> SessionVisualState.LISTENING
                    }
                    _state.value = mapped
                    when (mapped) {
                        SessionVisualState.THINKING,
                        SessionVisualState.LISTENING,
                        SessionVisualState.SPEAKING -> scheduleWatchdog(mapped)
                        else -> cancelWatchdog()
                    }
                    if (isError) {
                        if (_isUserVoiceSessionActive.value && lastFastAudioFallbackProvider != null && !lastFastAudioFallbackKey.isNullOrBlank()) {
                            handleLiveWebSocketFallback(status)
                        } else {
                            val short = shortStatusLabel(status)
                            _lastError.value = status
                            _voiceFallbackBanner.value = status
                            showTransientStatus(short)
                            notifyStatusIfRunning("Error: $short")
                        }
                    } else {
                        _lastError.value = null
                        _voiceFallbackBanner.value = null
                        notifyStatusIfRunning(if (mapped == SessionVisualState.IDLE) "Ready" else status)
                    }
                }
            },
            onTranscript = { text ->
                mainHandler.post { _partialTranscript.value = text }
            },
            onUserTranscript = { userText ->
                mainHandler.post {
                    _partialTranscript.value = userText
                    activeUserTranscriptListener?.invoke(userText)
                }
            },
            onAudioLevel = { level ->
                _audioLevel.value = level
            },
            onLiveUnavailable = { reason ->
                mainHandler.post {
                    handleLiveWebSocketFallback(reason)
                }
            }
        ).also { liveVoiceClient = it }

        val cleanVoice = voiceId.removePrefix("api_").ifBlank {
            if (liveProv.protocol == "gemini") "Kore" else "nova"
        }
        val memoryBlock = buildConversationMemoryPromptBlock()
        val enrichedInstruction = if (memoryBlock.isNotBlank()) {
            systemInstruction + memoryBlock
        } else {
            systemInstruction
        }
        if (liveProv.protocol == "gemini") {
            client.startGeminiLive(liveProv.modelId, effectiveKey, cleanVoice, enrichedInstruction)
        } else {
            client.startOpenAiRealtime(liveProv.modelId, effectiveKey, cleanVoice)
        }
        return true
    }

    /**
     * Automatically falls back ONCE per session from Gemini Live WebSocket failure to a fast
     * turn-based Direct API Audio Pipeline (PCM16 -> WAV -> inline_data audio/wav -> spoken reply).
     */
    internal fun handleLiveWebSocketFallback(reason: String) {
        val fallbackProv = lastFastAudioFallbackProvider
        val fallbackKey = lastFastAudioFallbackKey
        if (
            fallbackProv == null ||
            fallbackKey.isNullOrBlank() ||
            fallbackProv.protocol != "gemini" ||
            !wsFallbackUsedForSession.compareAndSet(false, true)
        ) {
            latchFatalVoiceError("Live Voice unavailable: $reason", showActionBanner = true)
            return
        }
        startFastAudioTurnFallback(
            provider = fallbackProv,
            apiKey = fallbackKey,
            voiceId = lastFastAudioVoiceId,
            reason = reason
        )
    }

    fun startFastAudioTurnFallback(
        provider: ProviderProfileEntity,
        apiKey: String,
        voiceId: String,
        reason: String = "Switching to fast audio mode"
    ) {
        if (fastAudioTurnActive) return
        fastAudioTurnActive = true
        fastAudioTurnJob?.cancel()
        stopPcmCaptureInternal()
        stopAudioPlayback()
        _lastError.value = null
        _ttsProgress.value = "Fast Audio Mode"
        showTransientStatus("Fast Audio Mode")
        _state.value = SessionVisualState.LISTENING
        scheduleWatchdog(SessionVisualState.LISTENING)
        vadListeningActive = true
        notifyStatusIfRunning("Listening...")

        fastAudioTurnJob = effectiveScope.launch {
            try {
                if (isInRateLimitCooldown() && _isUserVoiceSessionActive.value) {
                    val alt = findAlternateVoiceKey(apiKey)
                    if (alt != null) {
                        fastAudioTurnActive = false
                        mainHandler.post {
                            startFastAudioTurnFallback(alt.first, alt.second, voiceId, "Switched API key")
                        }
                        return@launch
                    }
                    val remaining = (rateLimitedUntilMs - System.currentTimeMillis()).coerceAtLeast(1000L)
                    mainHandler.post {
                        handleRateLimitCooldownAndResume(provider, apiKey, voiceId, cooldownMs = remaining)
                    }
                    return@launch
                }
                val wavFile = recordPcmToWavWithVad(
                    maxDurationMs = LISTENING_MAX_UTTERANCE_MS,
                    trailingSilenceMs = GeminiLiveVoiceClient.SILENCE_COMMIT_MS
                )
                vadListeningActive = false
                if (wavFile == null) {
                    if (_isUserVoiceSessionActive.value) {
                        // Never drop the always-on session on silence — silently stay in LISTENING.
                        delay(ECHO_COOLDOWN_MS)
                        fastAudioTurnActive = false
                        if (_isUserVoiceSessionActive.value) {
                            mainHandler.post {
                                startFastAudioTurnFallback(provider, apiKey, voiceId, reason)
                            }
                        }
                        return@launch
                    }
                    mainHandler.post {
                        cancelWatchdog()
                        _audioLevel.value = 0f
                        _ttsProgress.value = null
                        _state.value = SessionVisualState.IDLE
                        _lastError.value = NO_SPEECH_MESSAGE
                        showTransientStatus(NO_SPEECH_MESSAGE)
                        notifyStatusIfRunning("Ready")
                    }
                    return@launch
                }
                mainHandler.post {
                    _audioLevel.value = 0f
                    _ttsProgress.value = "Thinking..."
                    _state.value = SessionVisualState.THINKING
                    scheduleWatchdog(SessionVisualState.THINKING)
                    notifyStatusIfRunning("Thinking...")
                }
                val replyResult = withTimeoutOrNull(watchdogTimeoutMs) {
                    generateAudioReplyViaGeminiWithFallback(provider, apiKey, wavFile)
                }
                runCatching { wavFile.delete() }
                if (replyResult == null) {
                    if (_isUserVoiceSessionActive.value) {
                        delay(ECHO_COOLDOWN_MS)
                        fastAudioTurnActive = false
                        if (_isUserVoiceSessionActive.value) {
                            mainHandler.post {
                                startFastAudioTurnFallback(provider, apiKey, voiceId, reason)
                            }
                        }
                    } else {
                        mainHandler.post {
                            recoverFromStalledState(SessionVisualState.THINKING)
                        }
                    }
                    return@launch
                }
                val (ok, replyText) = replyResult
                mainHandler.post { cancelWatchdog() }
                if (!ok || replyText.isBlank()) {
                    val is429 = replyText.contains("429") || replyText.contains("quota", ignoreCase = true)
                    val is503 = replyText.contains("503") || replyText.contains("high demand", ignoreCase = true)
                    if (_isUserVoiceSessionActive.value && (is429 || is503)) {
                        if (is429) {
                            val alt = findAlternateVoiceKey(apiKey)
                            if (alt != null) {
                                fastAudioTurnActive = false
                                mainHandler.post {
                                    startFastAudioTurnFallback(alt.first, alt.second, voiceId, "Switched API key")
                                }
                                return@launch
                            }
                            mainHandler.post {
                                handleRateLimitCooldownAndResume(provider, apiKey, voiceId)
                            }
                        } else {
                            // Transient 503 after full chain — calm retry instead of Red ERROR.
                            mainHandler.post {
                                showTransientStatus("API busy — retrying...")
                            }
                            delay(1000L)
                            fastAudioTurnActive = false
                            if (_isUserVoiceSessionActive.value) {
                                mainHandler.post {
                                    startFastAudioTurnFallback(provider, apiKey, voiceId, reason)
                                }
                            }
                        }
                        return@launch
                    }
                    mainHandler.post {
                        latchFatalVoiceError(replyText.ifBlank { reason }, showActionBanner = true)
                    }
                    return@launch
                }
                appendConversationTurn("assistant", replyText)
                mainHandler.post {
                    _partialTranscript.value = replyText
                    activeFastAudioResultListener?.invoke(replyText)
                    _ttsProgress.value = "Speaking..."
                    _state.value = SessionVisualState.SPEAKING
                    scheduleWatchdog(SessionVisualState.SPEAKING)
                    notifyStatusIfRunning("Speaking...")
                }
                val geminiVoice = voiceId.removePrefix("api_").takeIf {
                    it in setOf("Kore", "Charon", "Aoede", "Puck", "Fenrir")
                } ?: "Kore"
                val (ttsOk, ttsMsg) = playGeminiNativeAudioTts(
                    baseUrl = provider.baseUrl,
                    modelId = DEFAULT_GEMINI_REST_TTS_MODEL,
                    apiKey = apiKey,
                    voiceName = geminiVoice,
                    text = replyText
                )
                val ttsWas429 = !ttsOk && (ttsMsg.contains("429") || ttsMsg.contains("quota", ignoreCase = true))
                if (ttsWas429 && _isUserVoiceSessionActive.value) {
                    val alt = findAlternateVoiceKey(apiKey)
                    if (alt != null) {
                        fastAudioTurnActive = false
                        mainHandler.post {
                            startFastAudioTurnFallback(alt.first, alt.second, voiceId, "Switched API key")
                        }
                    } else {
                        mainHandler.post {
                            handleRateLimitCooldownAndResume(provider, apiKey, voiceId)
                        }
                    }
                    return@launch
                }
                mainHandler.post {
                    cancelWatchdog()
                    _ttsProgress.value = null
                    if (ttsOk) {
                        _state.value = if (_isUserVoiceSessionActive.value) SessionVisualState.LISTENING else SessionVisualState.IDLE
                        notifyStatusIfRunning(if (_isUserVoiceSessionActive.value) "Listening..." else "Ready")
                    } else {
                        val short = shortStatusLabel(ttsMsg)
                        _lastError.value = ttsMsg
                        showTransientStatus(short)
                        _state.value = if (_isUserVoiceSessionActive.value) SessionVisualState.LISTENING else SessionVisualState.IDLE
                        notifyStatusIfRunning(if (_isUserVoiceSessionActive.value) "Listening..." else "Ready")
                    }
                }
                if ((_isUserVoiceSessionActive.value || (ttsOk && liveConversationEnabled)) && !playbackCancelled) {
                    delay(ECHO_COOLDOWN_MS)
                    fastAudioTurnActive = false
                    if (_isUserVoiceSessionActive.value || (liveConversationEnabled && _state.value == SessionVisualState.IDLE)) {
                        mainHandler.post {
                            startFastAudioTurnFallback(provider, apiKey, voiceId, reason)
                        }
                    }
                }
            } finally {
                fastAudioTurnActive = false
                vadListeningActive = false
            }
        }
    }

    /**
     * Sends the recorded audio turn with recent multi-turn conversation history and automatically
     * retries across the Gemini fallback model chain on HTTP 503 (model overloaded) within 1 second.
     */
    internal suspend fun generateAudioReplyViaGeminiWithFallback(
        provider: ProviderProfileEntity,
        apiKey: String,
        wavFile: File,
        attemptFn: (suspend (modelId: String) -> Pair<Int, String>)? = null
    ): Pair<Boolean, String> {
        val candidates = AiProviderClient.buildGeminiFallbackModelChain(provider.modelId)
        var lastCode = 0
        var lastBody = ""
        for ((idx, candidateModel) in candidates.withIndex()) {
            val (code, bodyOrText) = if (attemptFn != null) {
                attemptFn(candidateModel)
            } else {
                executeSingleGeminiAudioTurn(provider.copy(modelId = candidateModel), apiKey, wavFile)
            }
            if (code in 200..299) {
                return if (bodyOrText.isNotBlank()) true to bodyOrText else false to "Empty audio reply."
            }
            lastCode = code
            lastBody = bodyOrText
            if (code == 503 && idx < candidates.lastIndex) {
                delay(250L)
                continue
            }
            break
        }
        if (lastCode == 429) {
            triggerRateLimitCooldown()
            return false to RATE_LIMIT_429_MESSAGE
        }
        return false to formatTtsError(lastCode, lastBody, modelId = candidates.last(), providerLabel = "Fast Audio")
    }

    private fun executeSingleGeminiAudioTurn(
        provider: ProviderProfileEntity,
        apiKey: String,
        wavFile: File
    ): Pair<Int, String> = runCatching {
        val base = provider.baseUrl.trim().trimEnd('/')
        val cleanModel = AiProviderClient.normalizeModelIdStatic(provider.modelId, "gemini")
            .ifBlank { "gemini-2.5-flash" }
        val b64 = Base64.encodeToString(wavFile.readBytes(), Base64.NO_WRAP)
        val contents = JSONArray()
        getConversationMemorySnapshot().takeLast(MAX_MEMORY_TURNS).forEach { (role, text) ->
            val geminiRole = if (role.equals("assistant", ignoreCase = true) || role.equals("model", ignoreCase = true)) {
                "model"
            } else {
                "user"
            }
            contents.put(
                JSONObject()
                    .put("role", geminiRole)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put(
                    "parts",
                    JSONArray()
                        .put(JSONObject().put("text", "Reply naturally to what I just said."))
                        .put(
                            JSONObject().put(
                                "inline_data",
                                JSONObject()
                                    .put("mime_type", "audio/wav")
                                    .put("data", b64)
                            )
                        )
                )
        )
        val payload = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            "You are JARVIS 2.0, a warm, human-like voice assistant fluent in Hindi, Hinglish, and English. Listen to the user's audio and reply directly in 1-3 natural conversational sentences."
                        )
                    )
                )
            )
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("maxOutputTokens", 384).put("temperature", 0.5))
        val req = Request.Builder()
            .url("$base/models/$cleanModel:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@use resp.code to raw
            }
            val parts = JSONObject(raw).optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        append(parts.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
            }.trim()
            resp.code to text
        }
    }.getOrElse { e ->
        599 to (e.localizedMessage ?: "network error")
    }

    fun stopLiveVoiceSession(userInitiated: Boolean = true) {
        if (userInitiated) {
            _isUserVoiceSessionActive.value = false
            rateLimitResumeJob?.cancel()
            rateLimitResumeJob = null
        }
        liveVoiceClient?.stop()
        fastAudioTurnJob?.cancel()
        fastAudioTurnJob = null
        fastAudioTurnActive = false
        vadListeningActive = false
        _ttsProgress.value = null
        if (_state.value == SessionVisualState.LISTENING || _state.value == SessionVisualState.SPEAKING) {
            _state.value = SessionVisualState.IDLE
            notifyStatusIfRunning("Ready")
        }
    }

    fun onPermissionRevoked() {
        endSession()
        _state.value = SessionVisualState.ERROR
        _lastError.value = "Microphone permission was revoked."
    }

    /**
     * Secondary Voice-to-Voice / Voice-to-Text capture via AudioRecord (16kHz PCM16 + AEC)
     * with RMS Voice Activity Detection (VAD) silence cutoff -> WAV -> user's AI Provider STT.
     */
    fun startApiVoiceListening(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        languageTag: String,
        useForegroundService: Boolean = false,
        onResult: (String) -> Unit
    ) {
        if (liveVoiceClient?.isActive == true) {
            liveVoiceClient?.bargeInInterrupt()
            return
        }
        if (_isMuted.value) {
            _state.value = SessionVisualState.PAUSED
            _lastError.value = "Microphone is muted. Unmute to listen."
            return
        }
        if (provider == null || (apiKey.isNullOrBlank() && !isLoopback(provider.baseUrl))) {
            latchFatalVoiceError(
                "No AI Voice/STT provider configured. Add an API key or tap Auto-Verify & Select Voice Model.",
                showActionBanner = true
            )
            return
        }

        val wasSpeaking = _state.value == SessionVisualState.SPEAKING || mediaPlayer?.isPlaying == true || audioTrack != null
        if (wasSpeaking) {
            playbackCancelled = true
            stopAudioPlayback()
        }

        stopPcmCaptureInternal()
        requestAudioFocus()
        activeUseFgs = useForegroundService
        if (useForegroundService) {
            _isUserVoiceSessionActive.value = true
            lastVoiceLanguageTag = languageTag
            JarvisSessionService.startVoiceSession(context, "Listening...")
        }

        _lastError.value = null
        _voiceFallbackBanner.value = null
        _partialTranscript.value = ""
        _state.value = SessionVisualState.LISTENING
        scheduleWatchdog(SessionVisualState.LISTENING)
        vadListeningActive = true
        notifyStatusIfRunning("Listening...")

        recordJob = effectiveScope.launch {
            val wavFile = recordPcmToWavWithVad(
                maxDurationMs = LISTENING_MAX_UTTERANCE_MS,
                trailingSilenceMs = GeminiLiveVoiceClient.SILENCE_COMMIT_MS
            )
            vadListeningActive = false
            if (wavFile == null) {
                if (_isUserVoiceSessionActive.value) {
                    delay(ECHO_COOLDOWN_MS)
                    if (_isUserVoiceSessionActive.value) {
                        mainHandler.post {
                            startApiVoiceListening(provider, apiKey, languageTag, useForegroundService, onResult)
                        }
                    }
                    return@launch
                }
                mainHandler.post {
                    cancelWatchdog()
                    _audioLevel.value = 0f
                    if (_state.value == SessionVisualState.LISTENING) {
                        _state.value = SessionVisualState.IDLE
                        _lastError.value = NO_SPEECH_MESSAGE
                        showTransientStatus(NO_SPEECH_MESSAGE)
                    }
                    notifyStatusIfRunning("Ready")
                }
                return@launch
            }
            mainHandler.post {
                _audioLevel.value = 0f
                _state.value = SessionVisualState.TRANSCRIBING
                _ttsProgress.value = "Transcribing via ${provider.name}..."
                scheduleWatchdog(SessionVisualState.TRANSCRIBING)
                notifyStatusIfRunning("Transcribing...")
            }
            val timedResult = withTimeoutOrNull(watchdogTimeoutMs) {
                transcribeAudioWithProvider(provider, apiKey, wavFile, languageTag)
            }
            mainHandler.post {
                cancelWatchdog()
                _ttsProgress.value = null
                if (timedResult == null) {
                    runCatching { wavFile.delete() }
                    recoverFromStalledState(SessionVisualState.TRANSCRIBING)
                } else if (timedResult.first && timedResult.second.isNotBlank()) {
                    _partialTranscript.value = timedResult.second
                    _state.value = SessionVisualState.UNDERSTANDING
                    onResult(timedResult.second)
                } else {
                    latchFatalVoiceError(timedResult.second, showActionBanner = true)
                }
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            stopPcmCaptureInternal()
            if (_state.value == SessionVisualState.LISTENING) {
                _state.value = SessionVisualState.IDLE
            }
            _audioLevel.value = 0f
            notifyStatusIfRunning("Ready")
        }
    }

    /**
     * Manual AudioRecord (.wav) capture for Audio Studio Transcribe mode.
     */
    @SuppressLint("MissingPermission")
    fun startAudioRecording(): Pair<Boolean, String> {
        return runCatching {
            stopAudioPlayback()
            stopPcmCaptureInternal()
            requestAudioFocus()

            val sampleRate = SAMPLE_RATE_IN
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return false to "Microphone failed to initialize."
            }
            attachAec(recorder.audioSessionId)
            val bufferStream = ByteArrayOutputStream()
            pcmRecord = recorder
            pcmBufferStream = bufferStream
            manualRecordingActive = true
            _isRecordingAudio.value = true
            _state.value = SessionVisualState.LISTENING
            _lastError.value = null

            recorder.startRecording()
            recordJob = scope.launch {
                val chunk = ByteArray(3200)
                while (isActive && manualRecordingActive) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        bufferStream.write(chunk, 0, read)
                        val level = computeNormalizedRms(chunk, read)
                        _audioLevel.value = level
                    }
                }
            }
            true to "Recording 16kHz audio..."
        }.getOrElse { e ->
            stopPcmCaptureInternal()
            val msg = "Recording failed: ${e.localizedMessage ?: "microphone busy"}"
            _state.value = SessionVisualState.ERROR
            _lastError.value = msg
            false to msg
        }
    }

    fun stopAudioRecording(): File? {
        manualRecordingActive = false
        val rawStream = pcmBufferStream
        val job = recordJob
        recordJob = null
        runCatching { job?.cancel() }
        val pcmBytes = rawStream?.toByteArray() ?: ByteArray(0)
        stopPcmCaptureInternal()
        if (_state.value == SessionVisualState.LISTENING) {
            _state.value = SessionVisualState.TRANSCRIBING
            scheduleWatchdog(SessionVisualState.TRANSCRIBING)
        }
        if (pcmBytes.size < 3200) return null // < 0.1s
        return writeWavFile(pcmBytes, SAMPLE_RATE_IN)
    }

    @SuppressLint("MissingPermission")
    private suspend fun recordPcmToWavWithVad(
        maxDurationMs: Long,
        trailingSilenceMs: Long
    ): File? = withContext(Dispatchers.IO) {
        val sampleRate = SAMPLE_RATE_IN
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull() ?: return@withContext null

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }

        attachAec(recorder.audioSessionId)
        pcmRecord = recorder
        val out = ByteArrayOutputStream()
        val buf = ByteArray(3200) // ~100ms
        val startedAt = System.currentTimeMillis()
        var heardSpeech = false
        var lastVoiceAt = startedAt

        try {
            recorder.startRecording()
            while (isActive && vadListeningActive) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    out.write(buf, 0, read)
                    val level = computeNormalizedRms(buf, read)
                    _audioLevel.value = level
                    val now = System.currentTimeMillis()
                    if (level >= 0.08f) {
                        heardSpeech = true
                        lastVoiceAt = now
                    }
                    if (heardSpeech && (now - lastVoiceAt) >= trailingSilenceMs) {
                        break
                    }
                    if (!heardSpeech && (now - startedAt) >= LISTENING_NO_SPEECH_TIMEOUT_MS) {
                        break
                    }
                    if ((now - startedAt) >= maxDurationMs) {
                        break
                    }
                }
            }
        } finally {
            runCatching { echoCanceler?.release() }
            echoCanceler = null
            runCatching {
                recorder.stop()
                recorder.release()
            }
            if (pcmRecord === recorder) pcmRecord = null
        }

        if (!heardSpeech) return@withContext null
        val bytes = out.toByteArray()
        if (bytes.size < 6400) return@withContext null
        writeWavFile(bytes, sampleRate)
    }

    private fun attachAec(audioSessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
    }

    private fun stopPcmCaptureInternal() {
        manualRecordingActive = false
        vadListeningActive = false
        recordJob?.cancel()
        recordJob = null
        pcmBufferStream = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching {
            pcmRecord?.stop()
            pcmRecord?.release()
        }
        pcmRecord = null
        _isRecordingAudio.value = false
    }

    internal fun computeNormalizedRms(pcm16: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        return (rms * 4.5).toFloat().coerceIn(0f, 1f)
    }

    internal fun buildWavBytes(pcmData: ByteArray, sampleRate: Int = SAMPLE_RATE_IN): ByteArray {
        val byteRate = sampleRate * 2 // mono 16-bit
        val totalDataLen = pcmData.size + 36
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        return header + pcmData
    }

    private fun writeWavFile(pcmData: ByteArray, sampleRate: Int): File {
        val outFile = File(context.cacheDir, "jarvis_rec_${System.currentTimeMillis()}.wav")
        outFile.writeBytes(buildWavBytes(pcmData, sampleRate))
        return outFile
    }

    /**
     * Transcribes a recorded WAV audio file strictly using the user's configured AI provider API.
     */
    suspend fun transcribeAudioWithProvider(
        provider: ProviderProfileEntity,
        apiKey: String?,
        audioFile: File,
        languageTag: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!audioFile.exists() || audioFile.length() == 0L) {
            return@withContext false to "No recorded audio found."
        }
        val base = provider.baseUrl.trim().trimEnd('/')
        val langCode = languageTag.substringBefore("-").takeIf { it.length in 2..3 }
        val mime = if (audioFile.extension.equals("wav", ignoreCase = true)) "audio/wav" else "audio/mp4"

        val result = runCatching {
            when (provider.protocol) {
                "gemini" -> transcribeViaGemini(base, provider.modelId, apiKey.orEmpty(), audioFile, mime, langCode)
                "openai_compat" -> transcribeViaOpenAiCompat(base, apiKey, audioFile, mime, langCode)
                else -> false to "Provider protocol \"${provider.protocol}\" does not support audio transcription. Use Gemini or OpenAI/Groq/Custom."
            }
        }.getOrElse { e ->
            false to "Transcription failed: ${e.localizedMessage ?: "network error"}"
        }
        runCatching { audioFile.delete() }
        mainHandler.post {
            cancelWatchdog()
            if (result.first) {
                _partialTranscript.value = result.second
                _state.value = SessionVisualState.IDLE
            } else {
                _lastError.value = result.second
                _state.value = SessionVisualState.ERROR
            }
        }
        result
    }

    private fun transcribeViaOpenAiCompat(
        base: String,
        apiKey: String?,
        audioFile: File,
        mime: String,
        langCode: String?
    ): Pair<Boolean, String> {
        val model = if (base.contains("groq.com", ignoreCase = true)) "whisper-large-v3-turbo" else "whisper-1"
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody(mime.toMediaType()))
        if (!langCode.isNullOrBlank()) {
            bodyBuilder.addFormDataPart("language", langCode)
        }
        val req = Request.Builder()
            .url("$base/audio/transcriptions")
            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
            .post(bodyBuilder.build())
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) triggerRateLimitCooldown()
                return false to formatTtsError(resp.code, raw, modelId = model, providerLabel = "STT")
            }
            val text = JSONObject(raw).optString("text").trim()
            return if (text.isNotBlank()) true to text else false to "Transcription returned empty text."
        }
    }

    private fun transcribeViaGemini(
        base: String,
        model: String,
        apiKey: String,
        audioFile: File,
        mime: String,
        langCode: String?
    ): Pair<Boolean, String> {
        val cleanModel = AiProviderClient.normalizeModelIdStatic(model, "gemini")
        val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
        val prompt = buildString {
            append("Transcribe the spoken audio accurately with proper punctuation. Return ONLY the transcript.")
            if (!langCode.isNullOrBlank()) append(" Preferred language hint: $langCode.")
        }
        val payload = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", mime)
                                        .put("data", b64)
                                )
                            )
                    )
            )
        )
        val req = Request.Builder()
            .url("$base/models/$cleanModel:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) triggerRateLimitCooldown()
                return false to formatTtsError(resp.code, raw, modelId = cleanModel, providerLabel = "Gemini STT")
            }
            val parts = JSONObject(raw).optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        append(parts.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
            }.trim()
            return if (text.isNotBlank()) true to text else false to "Gemini returned no transcript."
        }
    }

    internal fun splitIntoTtsChunks(text: String, maxChunkChars: Int = 380): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChunkChars) return listOf(clean)

        val sentences = clean.split(Regex("(?<=[.!?।\\n])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        val buf = StringBuilder()

        for (sentence in sentences) {
            if (sentence.length > maxChunkChars) {
                if (buf.isNotEmpty()) {
                    chunks.add(buf.toString().trim())
                    buf.clear()
                }
                var start = 0
                while (start < sentence.length) {
                    val end = (start + maxChunkChars).coerceAtMost(sentence.length)
                    chunks.add(sentence.substring(start, end).trim())
                    start = end
                }
            } else if (buf.length + sentence.length + 1 > maxChunkChars) {
                if (buf.isNotEmpty()) {
                    chunks.add(buf.toString().trim())
                    buf.clear()
                }
                buf.append(sentence)
            } else {
                if (buf.isNotEmpty()) buf.append(' ')
                buf.append(sentence)
            }
        }
        if (buf.isNotEmpty()) chunks.add(buf.toString().trim())
        return chunks
    }

    /**
     * Speaks text 100% through the user's configured AI API Voice/TTS model.
     * ZERO Android system TTS fallback under any circumstance.
     */
    suspend fun speakWithResult(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        onProgress: ((String) -> Unit)? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext false to "Enter text to speak."

        if (isInRateLimitCooldown()) {
            val waitSec = remainingCooldownSeconds()
            val msg = "$RATE_LIMIT_429_MESSAGE (Retry paused for ${waitSec}s.)"
            mainHandler.post {
                _lastError.value = msg
                _voiceFallbackBanner.value = msg
                showTransientStatus("API Quota Reached (429)")
            }
            return@withContext false to msg
        }

        playbackCancelled = false
        mainHandler.post { stopPcmCaptureInternal() }

        val (resolvedProvider, resolvedKey) = resolveEffectiveVoiceTarget(activeProvider, apiKey)
        if (resolvedProvider == null) {
            val msg = "No AI Voice provider configured. Tap Auto-Verify & Select Voice Model in AI Providers."
            mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
            return@withContext false to msg
        }

        val cleanKey = resolvedKey.orEmpty().trim()
        if (cleanKey.isEmpty() && !isLoopback(resolvedProvider.baseUrl)) {
            val msg = "API key missing for ${resolvedProvider.name}. Add your key in Settings → AI Providers."
            mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
            return@withContext false to msg
        }
        val effectiveProvider = resolvedProvider

        val max429Retries = 2
        val chunks = splitIntoTtsChunks(clean, maxChunkChars = 600)
        var lastResult: Pair<Boolean, String> = true to "Done"
        for ((idx, chunk) in chunks.withIndex()) {
            if (playbackCancelled) {
                _ttsProgress.value = null
                return@withContext false to "Playback stopped."
            }
            if (chunks.size > 1) {
                val p = "Chunk ${idx + 1}/${chunks.size}..."
                _ttsProgress.value = p
                onProgress?.invoke(p)
                notifyStatusIfRunning("Speaking ($p)")
            } else {
                _ttsProgress.value = null
                notifyStatusIfRunning("Speaking...")
            }

            var attempt = 0
            while (true) {
                if (playbackCancelled) {
                    _ttsProgress.value = null
                    return@withContext false to "Playback stopped."
                }
                lastResult = when (effectiveProvider.protocol) {
                    "openai_compat" -> {
                        val apiVoice = voiceId.removePrefix("api_").takeIf {
                            it in setOf("alloy", "nova", "onyx", "echo", "shimmer", "fable")
                        } ?: "nova"
                        playOpenAiCompatTts(effectiveProvider.baseUrl, effectiveProvider.modelId, cleanKey, apiVoice, chunk, rate)
                    }
                    "gemini" -> {
                        val geminiVoice = voiceId.removePrefix("api_").takeIf {
                            it in setOf("Kore", "Charon", "Aoede", "Puck", "Fenrir")
                        } ?: "Kore"
                        playGeminiNativeAudioTts(effectiveProvider.baseUrl, effectiveProvider.modelId, cleanKey, geminiVoice, chunk)
                    }
                    else -> {
                        val msg = "${effectiveProvider.vendor} does not support direct AI Voice output. Tap Auto-Verify & Select Voice Model to pick a supported provider."
                        mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
                        false to msg
                    }
                }
                val isRateLimit = !lastResult.first && (lastResult.second.contains("429") || lastResult.second.contains("busy", ignoreCase = true) || lastResult.second.contains("quota", ignoreCase = true))
                if (isRateLimit && attempt < max429Retries && !playbackCancelled) {
                    attempt++
                    val retryMsg = if (chunks.size > 1) {
                        "Chunk ${idx + 1}/${chunks.size} — retrying ($attempt/$max429Retries)..."
                    } else {
                        "API busy — retrying ($attempt/$max429Retries)..."
                    }
                    _ttsProgress.value = retryMsg
                    onProgress?.invoke(retryMsg)
                    notifyStatusIfRunning(retryMsg)
                    delay(1200L * attempt)
                    continue
                }
                break
            }
            if (!lastResult.first) break
            if (idx < chunks.lastIndex && !playbackCancelled) {
                delay(180L)
            }
        }
        _ttsProgress.value = null
        notifyStatusIfRunning("Ready")
        return@withContext if (lastResult.first && chunks.size > 1) {
            true to "Finished speaking ${chunks.size} audio chunks."
        } else lastResult
    }

    fun speak(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (isInRateLimitCooldown()) {
            val waitSec = remainingCooldownSeconds()
            val msg = "$RATE_LIMIT_429_MESSAGE (Retry paused for ${waitSec}s.)"
            mainHandler.post {
                _lastError.value = msg
                _voiceFallbackBanner.value = msg
                showTransientStatus("API Quota Reached (429)")
            }
            return
        }

        mainHandler.post { stopPcmCaptureInternal() }

        val (resolvedProvider, resolvedKey) = resolveEffectiveVoiceTarget(activeProvider, apiKey)
        val shouldUseProvider = resolvedProvider != null &&
            (resolvedProvider.protocol == "openai_compat" || resolvedProvider.protocol == "gemini") &&
            (!resolvedKey.isNullOrBlank() || isLoopback(resolvedProvider.baseUrl))

        if (!shouldUseProvider) {
            val msg = "AI Voice API not configured for this provider. Tap Auto-Verify & Select Voice Model."
            mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
            return
        }

        scope.launch {
            val (ok, msg) = speakWithResult(
                text = clean,
                voiceId = voiceId,
                rate = rate,
                activeProvider = resolvedProvider,
                apiKey = resolvedKey
            )
            if (!ok) _lastError.value = msg
        }
    }

    private fun playOpenAiCompatTts(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        voice: String,
        text: String,
        rate: Float
    ): Pair<Boolean, String> {
        return runCatching {
            val url = "${baseUrl.trim().trimEnd('/')}/audio/speech"
            val ttsModel = if (modelId.lowercase(Locale.ROOT).contains("tts")) modelId else "tts-1"
            val payload = JSONObject()
                .put("model", ttsModel)
                .put("input", text.take(1000))
                .put("voice", voice)
                .put("speed", rate.coerceIn(0.6f, 1.8f).toDouble())
                .toString()
            val req = Request.Builder()
                .url(url)
                .apply { if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer $apiKey") }
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 429) triggerRateLimitCooldown()
                    val msg = formatTtsError(resp.code, raw, modelId = ttsModel, providerLabel = "Provider TTS")
                    mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
                    return@runCatching false to msg
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.isEmpty()) {
                    val msg = "Provider TTS returned empty audio."
                    mainHandler.post { latchFatalVoiceError(msg) }
                    return@runCatching false to msg
                }
                val tempAudio = File(context.cacheDir, "jarvis_tts_${System.currentTimeMillis()}.mp3")
                tempAudio.writeBytes(bytes)
                val doneLatch = CountDownLatch(1)
                var playError: String? = null
                mainHandler.post {
                    runCatching {
                        stopAudioPlayback()
                        _voiceFallbackBanner.value = null
                        _state.value = SessionVisualState.SPEAKING
                        mediaPlayer = MediaPlayer().apply {
                            setDataSource(tempAudio.absolutePath)
                            setOnCompletionListener {
                                lastTtsFinishedAtMs = System.currentTimeMillis()
                                runCatching { tempAudio.delete() }
                                if (_state.value == SessionVisualState.SPEAKING) _state.value = SessionVisualState.IDLE
                                doneLatch.countDown()
                            }
                            setOnErrorListener { _, _, _ ->
                                runCatching { tempAudio.delete() }
                                playError = "Failed to play TTS audio."
                                latchFatalVoiceError("Failed to play TTS audio.")
                                doneLatch.countDown()
                                true
                            }
                            prepare()
                            start()
                        }
                    }.onFailure { e ->
                        runCatching { tempAudio.delete() }
                        val errMsg = e.localizedMessage ?: "Audio playback failed."
                        playError = errMsg
                        latchFatalVoiceError(errMsg)
                        doneLatch.countDown()
                    }
                }
                var waitedMs = 0L
                while (waitedMs < 30_000L && !playbackCancelled) {
                    if (doneLatch.await(200L, TimeUnit.MILLISECONDS)) break
                    waitedMs += 200L
                }
                val finalErr = playError
                if (finalErr != null) false to finalErr
                else true to "Played AI voice ($voice)."
            }
        }.getOrElse { e ->
            val msg = "Provider TTS failed: ${e.localizedMessage ?: "network error"}"
            mainHandler.post { latchFatalVoiceError(msg) }
            false to msg
        }
    }

    private fun playGeminiNativeAudioTts(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        voiceName: String,
        text: String
    ): Pair<Boolean, String> {
        return runCatching {
            val base = baseUrl.trim().trimEnd('/')
            val ttsModel = resolveGeminiRestTtsModel(modelId)
            val url = "$base/models/$ttsModel:generateContent?key=$apiKey"
            val payload = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text.take(1000))))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", voiceName)
                                )
                            )
                        )
                )
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (resp.code == 429) triggerRateLimitCooldown()
                    val msg = formatTtsError(resp.code, raw, modelId = ttsModel, providerLabel = "Gemini TTS")
                    mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
                    return@runCatching false to msg
                }
                val parts = JSONObject(raw)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: JSONArray()
                var pcmB64 = ""
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData")
                        ?: parts.optJSONObject(i)?.optJSONObject("inline_data")
                    val d = inline?.optString("data").orEmpty()
                    if (d.isNotBlank()) {
                        pcmB64 = d
                        break
                    }
                }
                if (pcmB64.isBlank()) {
                    val msg = "Model ($ttsModel) returned no audio data. Tap Auto-Verify & Select Voice Model."
                    mainHandler.post { latchFatalVoiceError(msg, showActionBanner = true) }
                    return@runCatching false to msg
                }
                _voiceFallbackBanner.value = null
                val pcmBytes = Base64.decode(pcmB64, Base64.DEFAULT)
                playPcm24kMono(pcmBytes)
                true to "Played Gemini AI voice ($voiceName)."
            }
        }.getOrElse { e ->
            val msg = "Gemini TTS failed: ${e.localizedMessage ?: "network error"}"
            mainHandler.post { latchFatalVoiceError(msg) }
            false to msg
        }
    }

    private fun playPcm24kMono(pcmBytes: ByteArray) {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcmBytes.size.coerceAtMost(48000))

        mainHandler.post {
            stopAudioPlayback()
            _state.value = SessionVisualState.SPEAKING
        }
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            track.play()
            track.write(pcmBytes, 0, pcmBytes.size)
            track.stop()
            track.release()
            if (audioTrack === track) audioTrack = null
            lastTtsFinishedAtMs = System.currentTimeMillis()
            mainHandler.post {
                if (_state.value == SessionVisualState.SPEAKING) {
                    _state.value = SessionVisualState.IDLE
                }
            }
        }.onFailure { e ->
            mainHandler.post {
                stopAudioPlayback()
                setState(SessionVisualState.ERROR, "AudioTrack failed: ${e.localizedMessage}")
            }
        }
    }

    private fun stopAudioPlayback() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null
        }
    }

    fun stopSpeaking() {
        cancelWatchdog()
        playbackCancelled = true
        mainHandler.post {
            liveVoiceClient?.bargeInInterrupt()
            stopAudioPlayback()
            _ttsProgress.value = null
            if (_state.value == SessionVisualState.SPEAKING) {
                _state.value = SessionVisualState.INTERRUPTED
            }
            _audioLevel.value = 0f
        }
    }

    fun interrupt() {
        cancelWatchdog()
        playbackCancelled = true
        mainHandler.post {
            liveVoiceClient?.bargeInInterrupt()
            stopPcmCaptureInternal()
            stopAudioPlayback()
            _ttsProgress.value = null
            _state.value = SessionVisualState.INTERRUPTED
            _audioLevel.value = 0f
        }
    }

    fun release() {
        cancelWatchdog()
        playbackCancelled = true
        mainHandler.post {
            liveVoiceClient?.stop()
            liveVoiceClient = null
            stopPcmCaptureInternal()
            stopAudioPlayback()
            abandonAudioFocus()
        }
    }

    private fun notifyStatusIfRunning(status: String) {
        if (activeUseFgs) {
            JarvisSessionService.updateStatus(context, status)
        }
        if (JarvisOverlayService.isRunning) {
            JarvisOverlayService.updateStatus(context, status, showConfirm = false)
        }
    }

    private fun isLoopback(baseUrl: String): Boolean {
        val l = baseUrl.lowercase(Locale.ROOT)
        return l.contains("localhost") || l.contains("127.0.0.1") || l.contains("10.0.2.2")
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            focusRequest = req
            runCatching { audioManager.requestAudioFocus(req) }
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { req -> runCatching { audioManager.abandonAudioFocusRequest(req) } }
            focusRequest = null
        }
    }

    companion object {
        const val SAMPLE_RATE_IN = 16000
        const val WATCHDOG_TIMEOUT_MS = 15_000L
        const val LISTENING_NO_SPEECH_TIMEOUT_MS = 10_000L
        const val LISTENING_MAX_UTTERANCE_MS = 30_000L
        const val SPEAKING_WATCHDOG_MS = 35_000L
        const val ECHO_COOLDOWN_MS = 200L
        const val MAX_MEMORY_TURNS = 16
        const val FAST_AUDIO_MAX_DURATION_MS = 30_000L
        const val RATE_LIMIT_COOLDOWN_MS = 15_000L
        const val TRANSIENT_STATUS_DURATION_MS = 3_000L
        const val NO_SPEECH_MESSAGE = "Didn't hear anything"
        const val TEXT_ONLY_NO_VOICE_BRIDGE_MESSAGE = "Active provider is text-only. Add a Gemini or OpenAI key for AI Voice."
        const val RATE_LIMIT_429_MESSAGE = "API busy — resuming in 15s..."
        const val DEFAULT_GEMINI_REST_TTS_MODEL = "gemini-2.5-flash-preview-tts"

        fun isVoiceCapableProvider(provider: ProviderProfileEntity, apiKey: String?): Boolean {
            val cleanKey = apiKey?.trim().orEmpty()
            val url = provider.baseUrl.lowercase(Locale.ROOT)
            val isLoopbackUrl = url.contains("localhost") || url.contains("127.0.0.1") || url.contains("10.0.2.2")
            if (cleanKey.isEmpty() && !isLoopbackUrl) return false
            val proto = provider.protocol.lowercase(Locale.ROOT)
            return when {
                proto == "gemini" || url.contains("generativelanguage.googleapis.com") -> true
                proto == "openai_compat" && url.contains("api.openai.com") -> true
                else -> false
            }
        }

        fun resolveVoiceBridge(
            activeProvider: ProviderProfileEntity?,
            activeApiKey: String?,
            savedProviders: List<ProviderProfileEntity>,
            keyLookup: (ProviderProfileEntity) -> String?
        ): VoiceBridgeResolution {
            if (activeProvider != null && isVoiceCapableProvider(activeProvider, activeApiKey)) {
                return VoiceBridgeResolution.Direct(
                    provider = activeProvider,
                    apiKey = activeApiKey?.trim().orEmpty()
                )
            }
            val bridgedCandidate = savedProviders.firstNotNullOfOrNull { p ->
                val k = keyLookup(p)?.trim().orEmpty()
                if (isVoiceCapableProvider(p, k)) p to k else null
            }
            if (activeProvider != null && bridgedCandidate != null) {
                return VoiceBridgeResolution.Bridged(
                    voiceProvider = bridgedCandidate.first,
                    voiceApiKey = bridgedCandidate.second,
                    chatProvider = activeProvider,
                    chatApiKey = activeApiKey?.trim().orEmpty()
                )
            }
            if (activeProvider == null && bridgedCandidate != null) {
                return VoiceBridgeResolution.Direct(
                    provider = bridgedCandidate.first,
                    apiKey = bridgedCandidate.second
                )
            }
            return VoiceBridgeResolution.Unavailable(TEXT_ONLY_NO_VOICE_BRIDGE_MESSAGE)
        }

        fun isLiveVoiceModel(modelId: String): Boolean {
            val l = modelId.lowercase(Locale.ROOT)
            return l.contains("native-audio") || l.contains("live") || l.contains("realtime")
        }

        /**
         * Resolves a safe Gemini REST generateContent TTS model.
         * NEVER sends bidirectional WebSocket models (*-native-audio* / *-live*) to REST TTS (prevents HTTP 400).
         */
        fun resolveGeminiRestTtsModel(modelId: String): String {
            val clean = AiProviderClient.normalizeModelIdStatic(modelId, "gemini")
            val l = clean.lowercase(Locale.ROOT)
            return if (l.contains("tts") && !isLiveVoiceModel(l)) {
                clean
            } else {
                DEFAULT_GEMINI_REST_TTS_MODEL
            }
        }

        /**
         * Formats HTTP errors from TTS/STT/Voice APIs cleanly so users never see raw JSON dumps.
         */
        fun formatTtsError(
            code: Int,
            rawBody: String,
            modelId: String = "",
            providerLabel: String = "AI Voice"
        ): String {
            if (code == 429) return RATE_LIMIT_429_MESSAGE
            if (code == 404 || code == 400) {
                val modelPart = if (modelId.isNotBlank()) " ($modelId)" else ""
                return "Active model$modelPart does not support AI Voice output (HTTP $code). Tap Auto-Verify & Select Voice Model."
            }
            val parsedMsg = runCatching {
                val root = JSONObject(rawBody)
                val errObj = root.optJSONObject("error")
                val msg = errObj?.optString("message").orEmpty().ifBlank { root.optString("message").orEmpty() }
                msg.trim()
            }.getOrDefault("")
            val cleanMsg = parsedMsg.replace(Regex("\\s+"), " ").take(140)
            return if (cleanMsg.isNotBlank()) {
                "$providerLabel HTTP $code: $cleanMsg"
            } else {
                "$providerLabel failed (HTTP $code). Please retry."
            }
        }

        /**
         * Short single-line reason suitable for the Home Screen StatusPill.
         */
        fun shortStatusLabel(message: String): String {
            val l = message.lowercase(Locale.ROOT)
            return when {
                l.contains("api busy") || l.contains("resuming") -> message.replace(Regex("\\s+"), " ").trim().take(34)
                l.contains("429") || l.contains("quota") -> "API Quota Reached (429)"
                l.contains("timed out") -> "Voice timed out"
                l.contains("no speech") -> "No speech detected"
                l.contains("api key missing") -> "API key missing"
                l.contains("not configured") -> "Voice not configured"
                l.contains("permission") -> "Mic permission needed"
                l.contains("does not support") -> "Voice model unsupported"
                l.contains("empty") -> "No audio returned"
                else -> message.replace(Regex("\\s+"), " ").trim().take(34)
            }
        }
    }
}
