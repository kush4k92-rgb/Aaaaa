package com.example.core

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.example.core.voice.AudioCapturePlaybackEngine
import com.example.core.voice.AudioTransport
import com.example.core.voice.GeminiLiveWebSocketTransport
import com.example.core.voice.LiveToolCatalog
import com.example.core.voice.NativeSpeechToSpeechPipeline
import com.example.core.voice.OpenAiRealtimeWebSocketTransport
import com.example.core.voice.ResolvedModelSlot
import com.example.core.voice.SlotResult
import com.example.core.voice.StreamingVoicePipeline
import com.example.core.voice.TransportSessionConfig
import com.example.core.voice.VadSignal
import com.example.core.voice.VoiceActivityDetector
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceLatencySummary
import com.example.core.voice.VoiceLatencyTracker
import com.example.core.voice.VoiceSessionOrchestrator
import com.example.core.voice.VoiceSessionState
import com.example.core.voice.VoiceSlotType
import com.example.core.voice.VoiceSanitizer
import com.example.core.voice.VoiceToolCallHandler
import com.example.core.voice.SentenceChunker
import com.example.data.db.ProviderProfileEntity
import com.example.service.JarvisSessionService
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class VoiceOption(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String, // "MALE" or "FEMALE"
    val isApiVoice: Boolean = true
)

/**
 * Resolution result for strict slot checks (ZERO cross-provider fallback or silent bridging).
 */
sealed class VoiceBridgeResolution {
    data class Direct(
        val provider: ProviderProfileEntity,
        val apiKey: String
    ) : VoiceBridgeResolution()

    data class Unavailable(val reason: String) : VoiceBridgeResolution()
}

/**
 * Thin compatibility facade delegating all real-time audio, state management,
 * and endpoint execution to the modular `com.example.core.voice` package.
 *
 * Non-negotiable invariants enforced:
 * - ZERO automatic model switching.
 * - ZERO automatic provider switching.
 * - ZERO automatic API key rotation.
 * - ZERO silent downgrade between Native Speech-to-Speech and Streaming STT -> Brain -> TTS.
 * - ZERO Android system TextToSpeech or SpeechRecognizer.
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

    val audioEngine = AudioCapturePlaybackEngine(context)
    val orchestrator = VoiceSessionOrchestrator(ownScope = scope)
    val latencyTracker = VoiceLatencyTracker()
    val latencySummary: StateFlow<VoiceLatencySummary> = latencyTracker.summary

    @Volatile
    private var fastStreamingToolHandler: (suspend (NluIntent) -> String?)? = null

    val streamingPipeline = StreamingVoicePipeline(
        audioEngine = audioEngine,
        latencyTracker = latencyTracker,
        onStateChanged = { st -> onVoiceStateTransition(st) },
        onAudioLevel = { lvl -> _audioLevel.value = lvl },
        onStageHint = { hint ->
            if (!hint.isNullOrBlank()) showTransientStatus(hint, 6_000L)
        },
        onUserPartialTranscript = { partial ->
            mainHandler.post { _partialTranscript.value = partial }
        },
        onUserTranscript = { txt ->
            mainHandler.post {
                _partialTranscript.value = txt
                activeUserTranscriptListener?.invoke(txt)
            }
        },
        onAssistantTranscript = { txt ->
            mainHandler.post {
                activeAssistantTranscriptListener?.invoke(txt)
            }
        },
        onError = { err -> orchestrator.onError(err) },
        historyProvider = { getConversationMemorySnapshot() },
        fastToolActionHandler = { intent -> fastStreamingToolHandler?.invoke(intent) },
        responseTimeLimitSecProvider = { responseTimeLimitSec }
    )

    @Volatile
    private var nativePipeline: NativeSpeechToSpeechPipeline? = null
    private val nativeSessionGen = AtomicLong(0L)
    private var orchestratorSyncJob: Job? = null
    private var transientStatusJob: Job? = null
    private var watchdogJob: Job? = null
    private var oneShotSttJob: Job? = null
    private var oneShotTtsJob: Job? = null
    private var manualPcmStream: ByteArrayOutputStream? = null
    private val manualRecordingFlag = AtomicBoolean(false)

    private val _state = MutableStateFlow(SessionVisualState.IDLE)
    val state: StateFlow<SessionVisualState> = _state.asStateFlow()

    val voiceState: StateFlow<VoiceSessionState> = orchestrator.state
    val lastVoiceError: StateFlow<VoiceError?> = orchestrator.lastVoiceError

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

    private data class VoicePreviewKey(
        val providerId: String,
        val modelId: String,
        val voiceId: String,
        val languageTag: String
    )

    private data class LastLiveSessionRequest(
        val provider: ProviderProfileEntity,
        val apiKey: String,
        val systemInstruction: String,
        val onUserTranscript: ((String) -> Unit)?,
        val onAssistantReply: ((String) -> Unit)?,
        val onToolCall: VoiceToolCallHandler?
    )

    private val previewCacheLock = Any()
    private val previewAudioCache = object : LinkedHashMap<VoicePreviewKey, com.example.core.voice.SynthesizedAudio>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<VoicePreviewKey, com.example.core.voice.SynthesizedAudio>?): Boolean =
            size > 24
    }

    @Volatile
    private var responseTimeLimitSec: Int = 3
    @Volatile
    private var activeVad: VoiceActivityDetector? = null
    @Volatile
    private var lastLiveSessionRequest: LastLiveSessionRequest? = null
    @Volatile
    private var activeLiveVoiceName: String? = null
    @Volatile
    private var wasMutedBeforeFocusLoss: Boolean = false

    private fun buildVoiceOptionsForProtocol(protocol: String, vendor: String = "", baseUrl: String = ""): List<VoiceOption> {
        val adapter = com.example.core.voice.adapters.VoiceProviderAdapterRegistry.resolve(
            ProviderProfileEntity(
                id = "roster_probe",
                name = vendor,
                tabType = "DIRECT",
                vendor = vendor,
                baseUrl = baseUrl,
                protocol = protocol,
                modelId = ""
            )
        )
        val presets = adapter.capabilities.defaultVoices.ifEmpty {
            com.example.core.voice.adapters.GeminiVoiceAdapter().capabilities.defaultVoices
        }
        return presets.map { p ->
            VoiceOption(
                id = p.id,
                displayName = p.label,
                locale = "en-US",
                gender = p.gender,
                isApiVoice = true
            )
        }
    }

    private val _availableVoices = MutableStateFlow(buildVoiceOptionsForProtocol("gemini", "Gemini"))
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _audioApiReady = MutableStateFlow(true)
    val audioApiReady: StateFlow<Boolean> = _audioApiReady.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isRecordingAudio = MutableStateFlow(false)
    val isRecordingAudio: StateFlow<Boolean> = _isRecordingAudio.asStateFlow()

    val isUserVoiceSessionActive: StateFlow<Boolean> = orchestrator.isUserVoiceSessionActive

    val isLiveVoiceActive: Boolean
        get() = nativePipeline?.isActive == true || streamingPipeline.isActive

    @Volatile
    private var serviceScope: CoroutineScope? = null
    private val effectiveScope: CoroutineScope get() = serviceScope ?: scope

    @Volatile
    var liveConversationEnabled: Boolean = false
    internal var watchdogTimeoutMs: Long = WATCHDOG_TIMEOUT_MS
    internal var listeningWatchdogTimeoutMs: Long = LISTENING_NO_SPEECH_TIMEOUT_MS
    internal var speakingWatchdogTimeoutMs: Long = SPEAKING_WATCHDOG_MS

    @Volatile
    private var configuredVoiceProvider: ProviderProfileEntity? = null
    @Volatile
    private var configuredVoiceApiKey: String? = null
    @Volatile
    private var configuredVoiceModelId: String = ""
    @Volatile
    private var activeUserTranscriptListener: ((String) -> Unit)? = null
    @Volatile
    private var activeAssistantTranscriptListener: ((String) -> Unit)? = null

    private val conversationMemory = ArrayDeque<Pair<String, String>>()

    init {
        audioEngine.setOnFocusChange { pausedByFocusLoss ->
            if (pausedByFocusLoss && orchestrator.isUserVoiceSessionActive.value) {
                wasMutedBeforeFocusLoss = _isMuted.value || orchestrator.isMuted.value
                orchestrator.pause()
                _isMuted.value = true
                showTransientStatus("Paused during call")
            } else if (!pausedByFocusLoss && orchestrator.isUserVoiceSessionActive.value &&
                orchestrator.state.value == VoiceSessionState.PAUSED
            ) {
                val restoreMuted = wasMutedBeforeFocusLoss
                wasMutedBeforeFocusLoss = false
                if (restoreMuted) {
                    orchestrator.setMuted(true)
                    _isMuted.value = true
                    orchestrator.onStateUpdate(VoiceSessionState.LISTENING)
                } else {
                    orchestrator.resume()
                    _isMuted.value = false
                }
            }
        }
        orchestratorSyncJob = scope.launch {
            var sawNonIdle = false
            orchestrator.state.collect { vState ->
                if (vState != VoiceSessionState.IDLE) {
                    sawNonIdle = true
                } else if (!sawNonIdle) {
                    return@collect
                }
                mainHandler.post {
                    if (vState != VoiceSessionState.IDLE || _state.value != SessionVisualState.ENDED) {
                        _state.value = vState.toSessionVisualState()
                    }
                    when (vState) {
                        VoiceSessionState.ERROR -> {
                            val err = orchestrator.lastVoiceError.value
                            val msg = err?.userMessage ?: "Voice error"
                            _lastError.value = msg
                            _voiceFallbackBanner.value = msg
                            _ttsProgress.value = null
                            showTransientStatus(err?.shortLabel ?: "Voice error")
                        }
                        VoiceSessionState.RECONNECTING -> {
                            val msg = "Reconnecting..."
                            _ttsProgress.value = msg
                            showTransientStatus(msg)
                        }
                        VoiceSessionState.CONNECTING -> {
                            _ttsProgress.value = "Connecting..."
                            _lastError.value = null
                            _voiceFallbackBanner.value = null
                        }
                        VoiceSessionState.READY -> {
                            _ttsProgress.value = "Ready"
                            _lastError.value = null
                            _voiceFallbackBanner.value = null
                        }
                        VoiceSessionState.LISTENING -> {
                            _ttsProgress.value = "Listening..."
                            _lastError.value = null
                            _voiceFallbackBanner.value = null
                        }
                        VoiceSessionState.TRANSCRIBING -> {
                            _ttsProgress.value = "Transcribing..."
                        }
                        VoiceSessionState.THINKING -> {
                            _ttsProgress.value = "Thinking..."
                        }
                        VoiceSessionState.SPEAKING -> {
                            _ttsProgress.value = "Speaking..."
                        }
                        VoiceSessionState.PAUSED -> {
                            _ttsProgress.value = "Paused"
                        }
                        VoiceSessionState.STOPPED,
                        VoiceSessionState.IDLE -> {
                            _ttsProgress.value = null
                        }
                    }
                }
            }
        }
    }

    fun attachServiceScope(scopeOverride: CoroutineScope?) {
        serviceScope = scopeOverride
        orchestrator.attachServiceScope(scopeOverride)
    }

    fun setResponseTimeLimitSec(limitSec: Int) {
        val clamped = limitSec.coerceIn(1, 15)
        responseTimeLimitSec = clamped
        activeVad?.applyResponseSpeedTarget(clamped)
        streamingPipeline.applyResponseSpeedTarget(clamped)
    }

    fun syncAvailableVoicesForProvider(provider: ProviderProfileEntity?) {
        val target = provider ?: configuredVoiceProvider
        val roster = if (target == null) {
            buildVoiceOptionsForProtocol("gemini", "Gemini")
        } else {
            buildVoiceOptionsForProtocol(target.protocol, target.vendor, target.baseUrl)
        }
        if (_availableVoices.value != roster) {
            _availableVoices.value = roster
        }
    }

    fun onSelectedVoiceChanged(newVoiceId: String) {
        val clean = newVoiceId.trim()
        if (clean.isEmpty()) return
        val activeReq = lastLiveSessionRequest ?: return
        if (!orchestrator.isUserVoiceSessionActive.value || nativePipeline?.isActive != true) return
        val proto = activeReq.provider.protocol.lowercase(Locale.ROOT)
        val resolvedVoice = if (proto == "gemini" || activeReq.provider.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(clean, activeReq.provider.modelId)
        } else {
            VoiceSanitizer.migrateVoiceForProtocol(proto, clean, forRealtime = true, fallbackModel = activeReq.provider.modelId)
        }
        if (resolvedVoice.equals(activeLiveVoiceName, ignoreCase = false)) return
        val keepMuted = _isMuted.value || orchestrator.isMuted.value
        startLiveVoiceSession(
            provider = activeReq.provider,
            apiKey = activeReq.apiKey,
            voiceId = resolvedVoice,
            systemInstruction = activeReq.systemInstruction,
            onUserTranscript = activeReq.onUserTranscript,
            onAssistantReply = activeReq.onAssistantReply,
            onToolCall = activeReq.onToolCall,
            preserveMute = keepMuted
        )
    }

    fun updateActiveVoiceConfig(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        voiceModelId: String = "",
        verified: Boolean = false
    ) {
        configuredVoiceProvider = provider
        configuredVoiceApiKey = apiKey?.trim()?.takeIf { it.isNotBlank() }
        configuredVoiceModelId = voiceModelId.trim().ifBlank { provider?.modelId.orEmpty() }
        syncAvailableVoicesForProvider(provider)
        val ready = provider != null && !configuredVoiceApiKey.isNullOrBlank() && configuredVoiceModelId.isNotBlank()
        _audioApiReady.value = ready
        if (ready) {
            _voiceFallbackBanner.value = null
        }
    }

    fun updateSavedProvidersForVoiceBridge(
        activeProvider: ProviderProfileEntity?,
        activeApiKey: String?,
        @Suppress("UNUSED_PARAMETER") allProviders: List<ProviderProfileEntity>,
        @Suppress("UNUSED_PARAMETER") keyLookup: (ProviderProfileEntity) -> String?,
        voiceModelId: String = "",
        verified: Boolean = false,
        liveConversation: Boolean = false
    ) {
        liveConversationEnabled = liveConversation
        updateActiveVoiceConfig(activeProvider, activeApiKey, voiceModelId, verified)
    }

    fun resolveEffectiveVoiceTarget(
        explicitProvider: ProviderProfileEntity? = null,
        explicitApiKey: String? = null
    ): Pair<ProviderProfileEntity?, String?> {
        val prov = explicitProvider ?: configuredVoiceProvider
        val key = explicitApiKey?.trim()?.takeIf { it.isNotBlank() } ?: configuredVoiceApiKey
        val useConfiguredModel = explicitProvider == null ||
            (configuredVoiceProvider?.id == explicitProvider.id &&
                configuredVoiceProvider?.modelId == explicitProvider.modelId &&
                configuredVoiceModelId.isNotBlank())
        val targetModel = if (useConfiguredModel) {
            configuredVoiceModelId.ifBlank { prov?.modelId.orEmpty() }
        } else {
            explicitProvider.modelId.trim().ifBlank { configuredVoiceModelId }.ifBlank { prov?.modelId.orEmpty() }
        }
        val resolvedProv = if (prov != null && targetModel.isNotBlank()) prov.copy(modelId = targetModel) else prov
        return resolvedProv to key
    }

    // ---- Pipeline 1: Native Speech-to-Speech (STRICTLY locked to liveVoiceSlot) ----

    fun startLiveVoiceSession(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        voiceId: String,
        systemInstruction: String = DEFAULT_SYSTEM_INSTRUCTION,
        @Suppress("UNUSED_PARAMETER") discoveredModelsCsv: String = "",
        @Suppress("UNUSED_PARAMETER") fallbackChatModelId: String = "",
        onUserTranscript: ((String) -> Unit)? = null,
        onAssistantReply: ((String) -> Unit)? = null,
        onToolCall: VoiceToolCallHandler? = null,
        preserveMute: Boolean = false
    ): Boolean {
        val (effectiveProv, effectiveKey) = resolveEffectiveVoiceTarget(provider, apiKey)
        if (effectiveProv == null || effectiveProv.modelId.isBlank()) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.LIVE_VOICE.displayTitle))
            return false
        }
        if (effectiveKey.isNullOrBlank()) {
            latchVoiceError(VoiceError.AuthenticationFailed(effectiveProv.name.ifBlank { effectiveProv.vendor }, 401))
            return false
        }

        val proto = effectiveProv.protocol.lowercase(Locale.ROOT)
        val cleanModel = effectiveProv.modelId.trim()
        val isGemini = proto == "gemini" || effectiveProv.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)
        val transport: AudioTransport = when {
            isGemini -> GeminiLiveWebSocketTransport()
            proto == "openai_compat" -> OpenAiRealtimeWebSocketTransport()
            else -> {
                latchVoiceError(
                    VoiceError.EndpointIncompatible(
                        slotName = VoiceSlotType.LIVE_VOICE.displayTitle,
                        modelId = cleanModel,
                        detail = "Protocol \"$proto\" does not support Native Live WebSocket audio"
                    )
                )
                return false
            }
        }

        val cleanVoice = if (isGemini) {
            GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(voiceId, cleanModel)
        } else {
            VoiceSanitizer.migrateVoiceForProtocol(
                protocol = proto,
                rawVoice = voiceId,
                forRealtime = true,
                fallbackModel = cleanModel
            )
        }
        activeLiveVoiceName = cleanVoice
        val memoryBlock = buildConversationMemoryPromptBlock()
        val enrichedInstruction = if (memoryBlock.isNotBlank()) systemInstruction + memoryBlock else systemInstruction

        activeUserTranscriptListener = onUserTranscript
        activeAssistantTranscriptListener = onAssistantReply
        lastLiveSessionRequest = LastLiveSessionRequest(
            provider = effectiveProv,
            apiKey = effectiveKey,
            systemInstruction = systemInstruction,
            onUserTranscript = onUserTranscript,
            onAssistantReply = onAssistantReply,
            onToolCall = onToolCall
        )

        val vadProfile = VoiceActivityDetector.silenceProfileForTargetSec(responseTimeLimitSec)
        val config = TransportSessionConfig(
            providerLabel = effectiveProv.name.ifBlank { effectiveProv.vendor },
            baseUrl = effectiveProv.baseUrl,
            protocol = proto,
            modelId = cleanModel,
            apiKey = effectiveKey,
            voiceName = cleanVoice,
            systemInstruction = enrichedInstruction,
            serverVadSilenceMs = vadProfile.normalMs.toInt().coerceIn(700, 1800),
            responseTimeLimitSec = responseTimeLimitSec,
            tools = LiveToolCatalog.coreDeclarations()
        )

        streamingPipeline.stop()
        val previousNative = nativePipeline
        val myGen = nativeSessionGen.incrementAndGet()
        var latestResumption: String? = null
        val vad = VoiceActivityDetector(maxUtteranceMs = 30_000L, bargeInHoldMs = 165L).apply {
            applyResponseSpeedTarget(responseTimeLimitSec)
        }
        activeVad = vad
        val pipeline = NativeSpeechToSpeechPipeline(
            transport = transport,
            audioEngine = audioEngine,
            vad = vad,
            latencyTracker = latencyTracker,
            onStateChanged = { st ->
                if (nativeSessionGen.get() == myGen) onVoiceStateTransition(st)
            },
            onAudioLevel = { lvl ->
                if (nativeSessionGen.get() == myGen) _audioLevel.value = lvl
            },
            onStageHint = { hint ->
                if (nativeSessionGen.get() == myGen && !hint.isNullOrBlank()) {
                    showTransientStatus(hint, 6_000L)
                }
            },
            onUserTranscript = { txt, isFinal ->
                if (nativeSessionGen.get() == myGen) {
                    mainHandler.post {
                        _partialTranscript.value = txt
                        if (isFinal) onUserTranscript?.invoke(txt)
                    }
                }
            },
            onAssistantTranscript = { txt, isFinal ->
                if (nativeSessionGen.get() == myGen) {
                    mainHandler.post {
                        if (isFinal) onAssistantReply?.invoke(txt)
                    }
                }
            },
            toolCallHandler = onToolCall,
            onResumptionHandle = { handle -> latestResumption = handle },
            onError = { err ->
                if (nativeSessionGen.get() == myGen) orchestrator.onError(err)
            },
            onDisconnected = { code, reason ->
                if (nativeSessionGen.get() == myGen && code != 1000 && orchestrator.isUserVoiceSessionActive.value) {
                    val err = VoiceError.NetworkDisconnected(reason.ifBlank { "socket closed ($code)" }, "Live WebSocket", cleanModel)
                    orchestrator.onError(err)
                }
            }
        )
        nativePipeline = pipeline

        _lastError.value = null
        _voiceFallbackBanner.value = null
        _transientStatusMessage.value = null
        JarvisSessionService.startVoiceSession(context, "Connecting...")

        orchestrator.startSession(
            starter = { attempt ->
                previousNative?.stop()
                if (nativeSessionGen.get() != myGen) return@startSession
                val cfgWithResume = if (!latestResumption.isNullOrBlank()) {
                    config.copy(resumptionHandle = latestResumption)
                } else config
                val keepMuted = preserveMute || attempt > 0 && (_isMuted.value || orchestrator.isMuted.value)
                pipeline.start(
                    config = cfgWithResume,
                    scope = effectiveScope,
                    preserveMute = keepMuted,
                    serverVadEnabled = isGemini || proto == "openai_compat"
                )
            },
            stopper = {
                pipeline.stop()
                if (nativePipeline === pipeline) nativePipeline = null
            },
            onMuteChanged = { muted ->
                pipeline.setMuted(muted)
                _isMuted.value = muted
            },
            onBargeIn = {
                pipeline.bargeInInterrupt()
            },
            initialMuted = preserveMute
        )
        return true
    }

    /**
     * Sends a typed text message directly into the active Native Live voice session
     * (`clientContent` on Gemini Live / `conversation.item.create` + `response.create` on OpenAI Realtime).
     */
    fun sendLiveTextMessage(text: String): Boolean {
        val active = nativePipeline ?: return false
        if (!active.isActive || text.isBlank()) return false
        effectiveScope.launch {
            active.sendTypedText(text.trim())
        }
        return true
    }

    // ---- Pipeline 2: Streaming STT -> AI Brain -> Streaming TTS (3 STRICTLY LOCKED SLOTS) ----

    fun startStreamingVoiceSession(
        sttSlot: ResolvedModelSlot?,
        brainSlot: ResolvedModelSlot?,
        ttsSlot: ResolvedModelSlot?,
        voiceId: String,
        languageTag: String,
        systemPrompt: String,
        onUserTranscript: ((String) -> Unit)? = null,
        onAssistantReply: ((String) -> Unit)? = null,
        fastToolActionHandler: (suspend (NluIntent) -> String?)? = null
    ): Boolean {
        if (sttSlot == null) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.STT.displayTitle))
            return false
        }
        if (brainSlot == null) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.AI_BRAIN.displayTitle))
            return false
        }
        if (ttsSlot == null) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.TTS.displayTitle))
            return false
        }

        nativeSessionGen.incrementAndGet()
        val previousNative = nativePipeline
        nativePipeline = null
        fastStreamingToolHandler = fastToolActionHandler
        activeUserTranscriptListener = onUserTranscript
        activeAssistantTranscriptListener = onAssistantReply
        _lastError.value = null
        _voiceFallbackBanner.value = null
        _transientStatusMessage.value = null
        JarvisSessionService.startVoiceSession(context, "Listening...")

        val memoryBlock = buildConversationMemoryPromptBlock()
        val enrichedPrompt = if (memoryBlock.isNotBlank()) systemPrompt + memoryBlock else systemPrompt

        orchestrator.startSession(
            starter = {
                previousNative?.stop()
                streamingPipeline.start(
                    sttSlot = sttSlot,
                    brainSlot = brainSlot,
                    ttsSlot = ttsSlot,
                    voiceName = voiceId,
                    languageTag = languageTag,
                    systemPrompt = enrichedPrompt,
                    scope = effectiveScope
                )
            },
            stopper = {
                streamingPipeline.stop()
            },
            onMuteChanged = { muted ->
                streamingPipeline.setMuted(muted)
                _isMuted.value = muted
            },
            onBargeIn = {
                streamingPipeline.cancelActiveTurn()
            }
        )
        return true
    }

    // ---- Single-Shot Voice-to-Text (STRICTLY uses the provided STT slot) ----

    fun startApiVoiceListening(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        languageTag: String,
        useForegroundService: Boolean = false,
        onResult: (String) -> Unit
    ) {
        if (provider == null || provider.modelId.isBlank()) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.STT.displayTitle))
            return
        }
        if (apiKey.isNullOrBlank()) {
            latchVoiceError(VoiceError.AuthenticationFailed(provider.name.ifBlank { provider.vendor }, 401))
            return
        }
        stopListening()
        val sttSlot = ResolvedModelSlot(VoiceSlotType.STT, provider, provider.modelId, apiKey.trim())
        if (useForegroundService) JarvisSessionService.startVoiceSession(context, "Listening...")

        val vad = VoiceActivityDetector(maxUtteranceMs = 30_000L)
        val pcmBuffer = ByteArrayOutputStream()
        var speechStarted = false
        _lastError.value = null
        _partialTranscript.value = ""
        _state.value = SessionVisualState.LISTENING
        scheduleWatchdog(SessionVisualState.LISTENING)

        val err = audioEngine.startCapture(scope = effectiveScope) { chunk, _, rms ->
            _audioLevel.value = rms
            if (chunk.isEmpty()) return@startCapture
            vad.pushPreRollFrame(chunk)
            val signals = vad.processFrame(rms, System.currentTimeMillis(), isAssistantSpeaking = false)
            if (VadSignal.SpeechStart in signals) {
                speechStarted = true
                val preRoll = vad.drainPreRoll()
                if (preRoll.isNotEmpty()) pcmBuffer.write(preRoll)
            }
            if (speechStarted) pcmBuffer.write(chunk)
            if (VadSignal.SpeechEnd in signals) {
                audioEngine.stopCapture()
                cancelWatchdog()
                val raw = pcmBuffer.toByteArray()
                if (raw.size <= 3200) {
                    mainHandler.post {
                        _state.value = SessionVisualState.IDLE
                        _lastError.value = NO_SPEECH_MESSAGE
                    }
                    return@startCapture
                }
                val wavBytes = StreamingVoicePipeline.wrapPcm16AsWav(raw, 16000, 1)
                oneShotSttJob = effectiveScope.launch {
                    mainHandler.post { _state.value = SessionVisualState.TRANSCRIBING }
                    val res = streamingPipeline.transcribeWavWithSlot(sttSlot, wavBytes, languageTag)
                    mainHandler.post {
                        when (res) {
                            is SlotResult.Success -> {
                                _audioLevel.value = 0f
                                if (res.value.isNotBlank()) {
                                    _partialTranscript.value = res.value
                                    _state.value = SessionVisualState.IDLE
                                    onResult(res.value)
                                } else {
                                    _state.value = SessionVisualState.IDLE
                                    _lastError.value = NO_SPEECH_MESSAGE
                                }
                            }
                            is SlotResult.Failure -> latchVoiceError(res.error)
                        }
                    }
                }
            }
        }
        if (err != null) latchVoiceError(err)
    }

    // ---- Audio Studio Manual Recording & Transcription ----

    fun startAudioRecording(): Pair<Boolean, String> {
        stopAudioRecording()?.delete()
        val buf = ByteArrayOutputStream()
        manualPcmStream = buf
        val err = audioEngine.startCapture(scope = effectiveScope) { chunk, _, rms ->
            _audioLevel.value = rms
            if (chunk.isNotEmpty() && manualRecordingFlag.get()) {
                synchronized(buf) { buf.write(chunk) }
            }
        }
        return if (err != null) {
            manualPcmStream = null
            false to err.userMessage
        } else {
            manualRecordingFlag.set(true)
            _isRecordingAudio.value = true
            _state.value = SessionVisualState.LISTENING
            true to "Recording..."
        }
    }

    fun stopAudioRecording(): File? {
        if (!manualRecordingFlag.getAndSet(false)) return null
        _isRecordingAudio.value = false
        audioEngine.stopCapture()
        _audioLevel.value = 0f
        _state.value = SessionVisualState.IDLE
        val buf = manualPcmStream ?: return null
        manualPcmStream = null
        val rawPcm = synchronized(buf) { buf.toByteArray() }
        if (rawPcm.size <= 3200) return null
        val wav = StreamingVoicePipeline.wrapPcm16AsWav(rawPcm, 16000, 1)
        val out = File(context.cacheDir, "studio_rec_${System.currentTimeMillis()}.wav")
        out.writeBytes(wav)
        return out
    }

    suspend fun transcribeAudioWithProvider(
        provider: ProviderProfileEntity,
        apiKey: String?,
        audioFile: File,
        languageTag: String = ""
    ): Pair<Boolean, String> {
        if (provider.modelId.isBlank()) {
            return false to VoiceError.SlotNotConfigured(VoiceSlotType.STT.displayTitle).userMessage
        }
        if (apiKey.isNullOrBlank()) {
            return false to VoiceError.AuthenticationFailed(provider.name.ifBlank { provider.vendor }, 401).userMessage
        }
        val slot = ResolvedModelSlot(VoiceSlotType.STT, provider, provider.modelId, apiKey.trim())
        return when (val res = streamingPipeline.transcribeFileWithSlot(slot, audioFile, languageTag)) {
            is SlotResult.Success -> true to res.value
            is SlotResult.Failure -> false to res.error.userMessage
        }
    }

    // ---- Single-Shot TTS (STRICTLY uses the provided TTS slot) ----

    fun speak(
        text: String,
        voiceId: String,
        @Suppress("UNUSED_PARAMETER") rate: Float = 1.0f,
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        languageTag: String = "",
        usePreviewCache: Boolean = false
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val prov = activeProvider ?: configuredVoiceProvider
        val key = apiKey?.trim()?.takeIf { it.isNotBlank() } ?: configuredVoiceApiKey
        if (prov == null || prov.modelId.isBlank()) {
            latchVoiceError(VoiceError.SlotNotConfigured(VoiceSlotType.TTS.displayTitle))
            return
        }
        if (key.isNullOrBlank()) {
            latchVoiceError(VoiceError.AuthenticationFailed(prov.name.ifBlank { prov.vendor }, 401))
            return
        }
        oneShotTtsJob?.cancel()
        oneShotTtsJob = effectiveScope.launch {
            speakWithResult(
                text = clean,
                voiceId = voiceId,
                rate = rate,
                activeProvider = prov,
                apiKey = key,
                languageTag = languageTag,
                usePreviewCache = usePreviewCache
            )
        }
    }

    suspend fun speakWithResult(
        text: String,
        voiceId: String,
        @Suppress("UNUSED_PARAMETER") rate: Float = 1.0f,
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        languageTag: String = "",
        usePreviewCache: Boolean = false
    ): Pair<Boolean, String> {
        val clean = text.trim()
        if (clean.isEmpty()) return true to "Nothing to speak"
        val prov = activeProvider ?: configuredVoiceProvider
        val key = apiKey?.trim()?.takeIf { it.isNotBlank() } ?: configuredVoiceApiKey
        if (prov == null || prov.modelId.isBlank()) {
            val err = VoiceError.SlotNotConfigured(VoiceSlotType.TTS.displayTitle)
            latchVoiceError(err)
            return false to err.userMessage
        }
        if (key.isNullOrBlank()) {
            val err = VoiceError.AuthenticationFailed(prov.name.ifBlank { prov.vendor }, 401)
            latchVoiceError(err)
            return false to err.userMessage
        }
        val slot = ResolvedModelSlot(VoiceSlotType.TTS, prov, prov.modelId, key)
        val cleanVoice = VoiceSanitizer.migrateVoiceForProtocol(
            protocol = prov.protocol,
            rawVoice = voiceId,
            forRealtime = false,
            fallbackModel = prov.modelId
        )
        val cacheKey = VoicePreviewKey(
            providerId = prov.id,
            modelId = prov.modelId,
            voiceId = cleanVoice,
            languageTag = languageTag.trim().lowercase(Locale.ROOT)
        )
        if (usePreviewCache) {
            val cached = synchronized(previewCacheLock) { previewAudioCache[cacheKey] }
            if (cached != null && cached.pcm16.isNotEmpty()) {
                audioEngine.requestAudioFocus()
                mainHandler.post { _state.value = SessionVisualState.SPEAKING }
                audioEngine.enqueuePlayback(
                    pcm16 = cached.pcm16,
                    sampleRateHz = cached.sampleRateHz,
                    scope = effectiveScope
                ) { playing ->
                    if (!playing && !orchestrator.isUserVoiceSessionActive.value) {
                        mainHandler.post {
                            if (_state.value == SessionVisualState.SPEAKING) {
                                _state.value = SessionVisualState.IDLE
                            }
                        }
                    }
                }
                return true to "Playing (cached)"
            }
        }
        val chunks = if (clean.length > 180) {
            val chunker = SentenceChunker()
            (chunker.append(clean) + chunker.flush()).filter { it.isNotBlank() }.ifEmpty { listOf(clean) }
        } else {
            listOf(clean)
        }
        audioEngine.requestAudioFocus()
        mainHandler.post { _state.value = SessionVisualState.SPEAKING }
        val turnId = latencyTracker.startTurn("TEXT_TO_VOICE", prov.name.ifBlank { prov.vendor }, prov.modelId)
        if (usePreviewCache && chunks.size == 1) {
            when (val synth = streamingPipeline.synthesizeSpeechWithSlot(slot, clean, cleanVoice)) {
                is SlotResult.Failure -> {
                    latchVoiceError(synth.error)
                    return false to synth.error.userMessage
                }
                is SlotResult.Success -> {
                    synchronized(previewCacheLock) { previewAudioCache[cacheKey] = synth.value }
                    audioEngine.enqueuePlayback(
                        pcm16 = synth.value.pcm16,
                        sampleRateHz = synth.value.sampleRateHz,
                        scope = effectiveScope
                    ) { playing ->
                        if (!playing && !orchestrator.isUserVoiceSessionActive.value) {
                            mainHandler.post {
                                if (_state.value == SessionVisualState.SPEAKING) {
                                    _state.value = SessionVisualState.IDLE
                                }
                            }
                        }
                    }
                    return true to "Playing"
                }
            }
        }
        for ((index, phrase) in chunks.withIndex()) {
            currentCoroutineContext().ensureActive()
            val isLast = index == chunks.lastIndex
            val err = streamingPipeline.streamSingleSentenceTts(
                ttsSlot = slot,
                sentence = phrase,
                voiceName = cleanVoice,
                scope = effectiveScope,
                latencyTurnId = turnId,
                onBecameIdle = {
                    if (isLast && !orchestrator.isUserVoiceSessionActive.value) {
                        mainHandler.post {
                            if (_state.value == SessionVisualState.SPEAKING) {
                                _state.value = SessionVisualState.IDLE
                            }
                        }
                    }
                }
            )
            if (err != null) {
                latchVoiceError(err)
                return false to err.userMessage
            }
        }
        return true to "Playing"
    }

    // ---- Session Controls ----

    fun pauseSession() {
        orchestrator.pause()
        _isMuted.value = true
        audioEngine.flushPlayback()
        _state.value = SessionVisualState.PAUSED
    }

    fun toggleMute() {
        val next = orchestrator.toggleMute()
        if (!next && orchestrator.state.value == VoiceSessionState.PAUSED) {
            orchestrator.resume()
        }
        _isMuted.value = next
        runCatching { audioManager.isMicrophoneMute = next }
    }

    fun toggleSpeaker() {
        val next = !_isSpeakerOn.value
        _isSpeakerOn.value = next
        audioEngine.applyOutputRoute(
            if (next) com.example.core.voice.AudioOutputRoute.SPEAKER
            else com.example.core.voice.AudioOutputRoute.EARPIECE
        )
    }

    fun interrupt() {
        oneShotTtsJob?.cancel()
        oneShotSttJob?.cancel()
        audioEngine.flushPlayback()
        orchestrator.interrupt()
        if (!orchestrator.isUserVoiceSessionActive.value) {
            _state.value = SessionVisualState.INTERRUPTED
        }
    }

    fun stopSpeaking() {
        oneShotTtsJob?.cancel()
        audioEngine.flushPlayback()
        if (!orchestrator.isUserVoiceSessionActive.value && _state.value == SessionVisualState.SPEAKING) {
            _state.value = SessionVisualState.IDLE
        }
    }

    fun stopListening() {
        oneShotSttJob?.cancel()
        cancelWatchdog()
        if (!orchestrator.isUserVoiceSessionActive.value) {
            audioEngine.stopCapture()
            _audioLevel.value = 0f
            if (_state.value == SessionVisualState.LISTENING || _state.value == SessionVisualState.TRANSCRIBING) {
                _state.value = SessionVisualState.IDLE
            }
        }
    }

    fun stopLiveVoiceSession(@Suppress("UNUSED_PARAMETER") userInitiated: Boolean = true) {
        endSession(stopService = false)
    }

    fun endSession(stopService: Boolean = true) {
        cancelWatchdog()
        oneShotSttJob?.cancel()
        oneShotTtsJob?.cancel()
        nativeSessionGen.incrementAndGet()
        fastStreamingToolHandler = null
        val prevNative = nativePipeline
        nativePipeline = null
        activeLiveVoiceName = null
        wasMutedBeforeFocusLoss = false
        orchestrator.stop()
        if (prevNative != null) {
            scope.launch(Dispatchers.IO) { runCatching { prevNative.stop() } }
        }
        streamingPipeline.stop()
        audioEngine.releaseAll()
        runCatching { audioManager.isMicrophoneMute = false }
        _isMuted.value = false
        _partialTranscript.value = ""
        _ttsProgress.value = null
        _transientStatusMessage.value = null
        _audioLevel.value = 0f
        _state.value = SessionVisualState.ENDED
        if (stopService) JarvisSessionService.stopSession(context)
    }

    fun cancelThinkingForTextChat() {
        val current = _state.value
        if (!orchestrator.isUserVoiceSessionActive.value &&
            (current == SessionVisualState.THINKING || current == SessionVisualState.TRANSCRIBING)
        ) {
            cancelWatchdog()
            _ttsProgress.value = null
            _audioLevel.value = 0f
            _state.value = SessionVisualState.IDLE
        }
    }

    fun setState(newState: SessionVisualState, error: String? = null) {
        _state.value = newState
        _lastError.value = error
        when (newState) {
            SessionVisualState.LISTENING,
            SessionVisualState.TRANSCRIBING,
            SessionVisualState.THINKING,
            SessionVisualState.SPEAKING -> scheduleWatchdog(newState)
            else -> cancelWatchdog()
        }
    }

    fun latchVoiceError(error: VoiceError) {
        cancelWatchdog()
        _audioLevel.value = 0f
        _ttsProgress.value = null
        _lastError.value = error.userMessage
        _voiceFallbackBanner.value = error.userMessage
        showTransientStatus(error.shortLabel)
        _state.value = SessionVisualState.ERROR
    }

    fun latchFatalVoiceError(message: String, showActionBanner: Boolean = true) {
        cancelWatchdog()
        _audioLevel.value = 0f
        _ttsProgress.value = null
        val clean = SecretRedactor.redactSecrets(message.replace(Regex("\\s+"), " ").trim()).ifBlank { "Voice error." }
        _lastError.value = clean
        if (showActionBanner) _voiceFallbackBanner.value = clean
        showTransientStatus(shortStatusLabel(clean))
        _state.value = SessionVisualState.ERROR
    }

    fun clearVoiceFallbackBanner() {
        _voiceFallbackBanner.value = null
    }

    fun onPermissionRevoked() {
        endSession(stopService = true)
        latchVoiceError(VoiceError.MicPermissionDenied)
    }

    fun isInRateLimitCooldown(@Suppress("UNUSED_PARAMETER") nowMs: Long = System.currentTimeMillis()): Boolean = false

    // ---- Conversation Memory Sync ----

    fun updateConversationMemory(turns: List<Pair<String, String>>) {
        synchronized(conversationMemory) {
            conversationMemory.clear()
            turns.takeLast(MAX_MEMORY_TURNS).forEach { conversationMemory.addLast(it) }
        }
    }

    fun appendConversationTurn(role: String, content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        synchronized(conversationMemory) {
            conversationMemory.addLast(role to clean.take(1500))
            while (conversationMemory.size > MAX_MEMORY_TURNS) {
                conversationMemory.removeFirst()
            }
        }
    }

    fun getConversationMemorySnapshot(): List<Pair<String, String>> =
        synchronized(conversationMemory) { conversationMemory.toList() }

    fun buildConversationMemoryPromptBlock(): String {
        val snap = getConversationMemorySnapshot()
        if (snap.isEmpty()) return ""
        return buildString {
            append("\n\nRecent conversation context:\n")
            for ((role, text) in snap) {
                val speaker = if (role.equals("user", ignoreCase = true)) "User" else "JARVIS"
                append(speaker).append(": ").append(text).append('\n')
            }
        }
    }

    private fun onVoiceStateTransition(newState: VoiceSessionState) {
        orchestrator.onStateUpdate(newState)
    }

    private fun scheduleWatchdog(expectedState: SessionVisualState) {
        cancelWatchdog()
        if (isLiveVoiceActive) return
        val rawTimeout = when (expectedState) {
            SessionVisualState.LISTENING -> listeningWatchdogTimeoutMs
            SessionVisualState.TRANSCRIBING,
            SessionVisualState.THINKING -> watchdogTimeoutMs
            SessionVisualState.SPEAKING -> speakingWatchdogTimeoutMs
            else -> return
        }
        if (rawTimeout <= 0L) return
        val timeout = rawTimeout.coerceAtLeast(100L)
        watchdogJob = effectiveScope.launch {
            delay(timeout)
            mainHandler.post {
                if (_state.value == expectedState && !isLiveVoiceActive) {
                    _audioLevel.value = 0f
                    _ttsProgress.value = null
                    _state.value = SessionVisualState.IDLE
                    _lastError.value = if (expectedState == SessionVisualState.LISTENING) {
                        NO_SPEECH_MESSAGE
                    } else {
                        "Voice request timed out."
                    }
                }
            }
        }
    }

    private fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun showTransientStatus(msg: String, durationMs: Long = TRANSIENT_STATUS_DURATION_MS) {
        transientStatusJob?.cancel()
        _transientStatusMessage.value = msg
        transientStatusJob = scope.launch {
            delay(durationMs)
            mainHandler.post {
                if (_transientStatusMessage.value == msg) _transientStatusMessage.value = null
            }
        }
    }

    fun release() {
        endSession(stopService = false)
        orchestratorSyncJob?.cancel()
        transientStatusJob?.cancel()
        scope.cancel()
    }

    companion object {
        const val SAMPLE_RATE_IN = 16000
        const val WATCHDOG_TIMEOUT_MS = 0L
        const val LISTENING_NO_SPEECH_TIMEOUT_MS = 0L
        const val LISTENING_MAX_UTTERANCE_MS = 30_000L
        const val SPEAKING_WATCHDOG_MS = 0L
        const val RATE_LIMIT_COOLDOWN_MS = 0L
        const val TRANSIENT_STATUS_DURATION_MS = 3_500L
        const val MAX_MEMORY_TURNS = 16
        const val NO_SPEECH_MESSAGE = "Didn't hear anything"
        const val DEFAULT_SYSTEM_INSTRUCTION =
            "You are JARVIS 2.0, a fast, calm multilingual human-like voice assistant fluent in Hindi, English, Hinglish, and mixed speech. " +
                "LANGUAGE CONTINUITY: Automatically detect the user's spoken language each turn (Hindi, English, or Hinglish) and reply naturally in the same language with full context awareness across follow-up commands. " +
                "SPOKEN RESPONSE POLICY: After a verified device/app tool action, confirm in 2 to 5 natural words only (e.g., \"YouTube khol diya.\", \"Settings khol di.\", \"Volume 50% kar diya.\", \"Video pause kar diya.\"). " +
                "For async multi-step automation started now, reply briefly like \"Khol raha hoon.\" or \"Kar raha hoon.\" and never invent fake completion steps. " +
                "For normal spoken chat or questions, answer in 1 to 2 concise sentences. Give long detailed explanations ONLY for study, coding, or explicit detail requests. " +
                "On errors, speak 1 calm short line. Always invoke the matching tool function immediately for app, phone, search, automation, call, or task requests."

        fun buildLiveSystemInstruction(
            customInstructions: String = "",
            speechLanguageName: String = "AUTO"
        ): String {
            val base = customInstructions.trim().ifBlank { DEFAULT_SYSTEM_INSTRUCTION }
            val cleanLang = speechLanguageName.trim().uppercase(Locale.ROOT)
            val langDirective = when (cleanLang) {
                "", "AUTO" -> "\nLanguage mode: Auto-detect Hindi, English, and Hinglish naturally on every turn; keep context across follow-up commands."
                "HINDI" -> "\nLanguage mode: Prefer natural Hindi (Devanagari/Hinglish as spoken) while understanding English app/tech terms."
                "HINGLISH" -> "\nLanguage mode: Reply in natural conversational Hinglish (Roman Hindi + English)."
                "ENGLISH" -> "\nLanguage mode: Reply in clear, natural English while understanding Hindi/Hinglish follow-ups."
                else -> "\nLanguage mode: Respond in $cleanLang while understanding mixed Hindi/English follow-ups."
            }
            return if (customInstructions.isBlank()) base + langDirective else "$DEFAULT_SYSTEM_INSTRUCTION\nUser instructions: $base$langDirective"
        }

        fun isLiveVoiceModel(modelId: String): Boolean {
            val l = modelId.lowercase(Locale.ROOT)
            return l.contains("native-audio") || l.contains("live") || l.contains("realtime")
        }

        /**
         * Strict slot resolver: checks ONLY the provided active provider and key.
         * ZERO cross-provider auto-bridging or key rotation.
         */
        fun resolveVoiceBridge(
            activeProvider: ProviderProfileEntity?,
            activeApiKey: String?,
            @Suppress("UNUSED_PARAMETER") savedProviders: List<ProviderProfileEntity> = emptyList(),
            @Suppress("UNUSED_PARAMETER") keyLookup: (ProviderProfileEntity) -> String? = { null }
        ): VoiceBridgeResolution {
            val key = activeApiKey?.trim().orEmpty()
            if (activeProvider == null || key.isEmpty()) {
                return VoiceBridgeResolution.Unavailable(
                    VoiceError.SlotNotConfigured(VoiceSlotType.LIVE_VOICE.displayTitle).userMessage
                )
            }
            return VoiceBridgeResolution.Direct(activeProvider, key)
        }

        fun resolveGeminiRestTtsModel(modelId: String): String =
            GeminiLiveWebSocketTransport.normalizeGeminiModel(modelId)

        fun formatTtsError(
            code: Int,
            rawBody: String,
            modelId: String = "",
            providerLabel: String = "AI Voice"
        ): String = com.example.core.voice.VoiceErrorParser.fromHttp(
            code = code,
            rawBody = rawBody,
            providerLabel = providerLabel,
            slotType = VoiceSlotType.TTS,
            modelId = modelId
        ).userMessage

        fun shortStatusLabel(message: String): String {
            val clean = message.replace(Regex("\\s+"), " ").trim()
            return when {
                clean.contains("429") || clean.contains("quota", true) || clean.contains("rate limit", true) -> "Quota limit (429)"
                clean.contains("503") || clean.contains("overload", true) -> "Overloaded (503)"
                clean.contains("401") || clean.contains("auth", true) -> "Auth failed"
                clean.contains("not locked", true) || clean.contains("not configured", true) -> "Slot not set"
                clean.contains("reconnecting", true) -> "Reconnecting..."
                clean.length <= 30 -> clean
                else -> clean.take(28).trimEnd() + "…"
            }
        }
    }
}
