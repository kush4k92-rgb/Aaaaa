package com.example.ui.vm

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.JarvisApp
import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.PendingLaunchAction
import com.example.core.VolumeDirection
import com.example.core.tools.PlanStep
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.db.StudioArtifactEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.ExecutionMode
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.data.prefs.SpeechLanguage
import com.example.service.BackupWorker
import com.example.ui.PendingAttachment
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class PreservedPendingRequest(
    val id: String = UUID.randomUUID().toString(),
    val userText: String,
    val sourceMode: String = "TEXT",
    val visionImageBytes: ByteArray? = null,
    val threadId: String = "default_thread",
    val failureReason: String,
    val attemptsSummary: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PreservedPendingRequest) return false
        return id == other.id && userText == other.userText && sourceMode == other.sourceMode && failureReason == other.failureReason
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + userText.hashCode()
        result = 31 * result + sourceMode.hashCode()
        result = 31 * result + failureReason.hashCode()
        return result
    }
}

/**
 * Lifecycle-safe ViewModel for the shared Chat/Voice/Vision conversation thread,
 * SpeechSessionController state machine, NLU routing, and ToolRegistry execution.
 */
class ChatSessionViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JarvisApp
    private val dao = app.dao
    private val vault = app.vault
    private val settingsStore = app.settingsStore
    private val deviceController = app.deviceController
    private val automationOrchestrator = app.automationOrchestrator
    val speechController = app.speechController
    val callAssistantManager = app.callAssistantManager
    private val aiClient = app.aiClient
    private val toolRegistry = app.toolRegistry

    val settings: StateFlow<JarvisSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, JarvisSettings())

    val threads: StateFlow<List<ChatThreadEntity>> = dao.observeThreads()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _optimisticMessages = MutableStateFlow<List<ChatMessageEntity>>(emptyList())
    private val _activeThreadOverride = MutableStateFlow<String?>(null)

    private val effectiveThreadId = combine(
        settings,
        _activeThreadOverride
    ) { s, overrideId ->
        overrideId?.ifBlank { null } ?: s.activeThreadId.ifBlank { "default_thread" }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val roomMessages = effectiveThreadId
        .flatMapLatest { tid -> dao.observeMessages(tid) }

    val activeMessages: StateFlow<List<ChatMessageEntity>> = combine(
        roomMessages,
        _optimisticMessages,
        effectiveThreadId
    ) { dbMsgs, optMsgs, tid ->
        val dbIds = dbMsgs.map { it.id }.toSet()
        val pendingForThread = optMsgs.filter { it.threadId == tid && it.id !in dbIds }
        (dbMsgs + pendingForThread).sortedBy { it.timestamp }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val sessionState: StateFlow<SessionVisualState> = speechController.state
    val audioLevel: StateFlow<Float> = speechController.audioLevel
    val partialTranscript: StateFlow<String> = speechController.partialTranscript
    val speechError: StateFlow<String?> = speechController.lastError
    val transientStatusMessage: StateFlow<String?> = speechController.transientStatusMessage
    val voiceFallbackBanner: StateFlow<String?> = speechController.voiceFallbackBanner
    val isMuted: StateFlow<Boolean> = speechController.isMuted
    val isSpeakerOn: StateFlow<Boolean> = speechController.isSpeakerOn
    val pendingLaunch: StateFlow<PendingLaunchAction?> = deviceController.pendingLaunch
    val pendingSend: StateFlow<com.example.core.PendingSendConfirmation?> = automationOrchestrator.pendingSend
    val pendingCall: StateFlow<com.example.core.PendingCallConfirmation?> = callAssistantManager.pendingCall
    val aiCallState: StateFlow<com.example.core.AiCallState> = callAssistantManager.callState
    val activeCallLabel: StateFlow<String> = callAssistantManager.activeContactLabel
    val isCallAiMuted: StateFlow<Boolean> = callAssistantManager.isAiMuted

    private val _pendingAttachment = MutableStateFlow<PendingAttachment?>(null)
    val pendingAttachment: StateFlow<PendingAttachment?> = _pendingAttachment.asStateFlow()

    private val _streamingPreview = MutableStateFlow("")
    val streamingPreview: StateFlow<String> = _streamingPreview.asStateFlow()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _lastResponseTruncated = MutableStateFlow(false)
    val lastResponseTruncated: StateFlow<Boolean> = _lastResponseTruncated.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _preservedRequest = MutableStateFlow<PreservedPendingRequest?>(null)
    val preservedRequest: StateFlow<PreservedPendingRequest?> = _preservedRequest.asStateFlow()

    private val crashGuard = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            _isGenerating.value = false
            _streamingPreview.value = ""
            val safeMsg = com.example.core.SecretRedactor.redactSecrets(throwable.localizedMessage ?: "unexpected failure")
            _bannerMessage.value = "Recovered from error: $safeMsg"
            speechController.setState(SessionVisualState.ERROR, safeMsg)
        }
    }

    private var activeGenerationJob: Job? = null
    private var activeAutomationJob: Job? = null
    private val voiceMirrorLock = Any()
    private var lastMirroredRole: String = ""
    private var lastMirroredText: String = ""
    private var lastMirroredAtMs: Long = 0L

    init {
        viewModelScope.launch(crashGuard) {
            dao.insertSkillsIgnore(com.example.core.ToolRegistry.builtInSkills)
            ensureActiveThread()
        }
        callAssistantManager.onCallEndedWithSummary = { payload ->
            viewModelScope.launch(crashGuard) {
                emitCallSummaryCard(payload)
            }
        }
    }

    private suspend fun ensureActiveThread(): String {
        val currentId = _activeThreadOverride.value?.ifBlank { null }
            ?: settings.value.activeThreadId.ifBlank { "default_thread" }
        val existing = dao.getAllThreadsOnce()
        if (existing.none { it.id == currentId }) {
            dao.upsertThread(ChatThreadEntity(id = currentId, title = "New Conversation"))
        }
        return currentId
    }

    fun showBanner(msg: String) { _bannerMessage.value = msg }
    fun clearBanner() { _bannerMessage.value = null }
    fun setPendingAttachment(att: PendingAttachment?) { _pendingAttachment.value = att }
    fun dismissPreservedRequest() { _preservedRequest.value = null }

    fun retryPreservedRequest(onVisionResult: ((Boolean, String) -> Unit)? = null) {
        val preserved = _preservedRequest.value ?: return
        _preservedRequest.value = null
        if (preserved.visionImageBytes != null) {
            askVisionQuestion(preserved.userText, preserved.visionImageBytes) { ok, ans ->
                onVisionResult?.invoke(ok, ans)
            }
        } else {
            submitUserInput(preserved.userText, sourceMode = preserved.sourceMode)
        }
    }

    fun disableLocalOnly() {
        viewModelScope.launch {
            settingsStore.update { it.copy(localOnly = false) }
            _bannerMessage.value = "Local Only disabled — external AI providers are now active."
        }
    }

    fun dismissVoiceFallbackBanner() {
        speechController.clearVoiceFallbackBanner()
    }

    fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "Attachment"

    fun startNewChat() {
        val newId = "thread_${UUID.randomUUID().toString().take(8)}"
        _activeThreadOverride.value = newId
        viewModelScope.launch {
            dao.upsertThread(ChatThreadEntity(id = newId, title = "New Conversation"))
            settingsStore.update { it.copy(activeThreadId = newId) }
        }
    }

    fun selectThread(threadId: String) {
        _activeThreadOverride.value = threadId
        viewModelScope.launch { settingsStore.update { it.copy(activeThreadId = threadId) } }
    }

    fun deleteThread(threadId: String) {
        viewModelScope.launch {
            dao.deleteThread(threadId)
            val remaining = dao.getAllThreadsOnce()
            if (settings.value.activeThreadId == threadId) {
                if (remaining.isNotEmpty()) settingsStore.update { it.copy(activeThreadId = remaining.first().id) }
                else startNewChat()
            }
        }
    }

    fun toggleReactorVoice(hasMicPermission: Boolean, onRequestMic: () -> Unit) {
        if (!hasMicPermission) {
            onRequestMic()
            return
        }
        // 1-tap always-on toggle: ONLY stop when user explicitly taps the Reactor while active.
        if (speechController.isUserVoiceSessionActive.value) {
            speechController.endSession(stopService = true)
            return
        }
        when (speechController.state.value) {
            SessionVisualState.LISTENING -> {
                speechController.stopLiveVoiceSession(userInitiated = true)
                speechController.stopListening()
            }
            SessionVisualState.SPEAKING,
            SessionVisualState.THINKING,
            SessionVisualState.EXECUTING -> interruptAll()
            else -> {
                val s = settings.value
                val langTag = SpeechLanguage.fromName(s.speechLanguage).localeTag
                viewModelScope.launch(crashGuard) {
                    val tid = ensureActiveThread()
                    val recentTurns = dao.getRecentMessagesForThread(
                        tid,
                        com.example.core.SpeechSessionController.MAX_MEMORY_TURNS
                    ).asReversed().map { it.role to it.content }
                    speechController.updateConversationMemory(recentTurns)
                    val allProviders = dao.getAllProvidersOnce()
                    val pipelineMode = com.example.core.voice.VoicePipelineMode.fromName(s.voicePipelineMode)
                    speechController.clearVoiceFallbackBanner()

                    when (pipelineMode) {
                        com.example.core.voice.VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH -> {
                            val liveSlot = s.liveVoiceSlot
                            val lockedResolved = resolveLockedSlot(liveSlot, com.example.core.voice.VoiceSlotType.LIVE_VOICE, allProviders)
                            val cascadeTargets = app.cascadeRouter.buildSequentialPlan(
                                capability = com.example.core.CapabilityType.LIVE_VOICE,
                                providers = allProviders,
                                settings = s,
                                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
                                preferredModelOverride = lockedResolved?.modelId,
                                preferredProviderIdOverride = lockedResolved?.provider?.id
                            )
                            val chosenTarget = if (!s.autoRoutingEnabled) {
                                lockedResolved?.let {
                                    com.example.core.CascadeTarget(
                                        provider = it.provider.copy(modelId = it.modelId),
                                        modelId = it.modelId,
                                        tier = 1,
                                        apiKey = it.apiKey
                                    )
                                } ?: cascadeTargets.firstOrNull()
                            } else {
                                cascadeTargets.firstOrNull() ?: lockedResolved?.let {
                                    com.example.core.CascadeTarget(
                                        provider = it.provider.copy(modelId = it.modelId),
                                        modelId = it.modelId,
                                        tier = 1,
                                        apiKey = it.apiKey
                                    )
                                }
                            }
                            if (chosenTarget == null) {
                                speechController.latchVoiceError(
                                    com.example.core.voice.VoiceError.SlotNotConfigured(
                                        com.example.core.voice.VoiceSlotType.LIVE_VOICE.displayTitle
                                    )
                                )
                                return@launch
                            }
                            val perProviderVoice = s.voiceIdForProvider(chosenTarget.provider.id)
                            val proto = chosenTarget.provider.protocol
                            val effectiveVoice = if (proto.equals("gemini", ignoreCase = true) ||
                                chosenTarget.provider.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)
                            ) {
                                com.example.core.voice.GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(
                                    rawVoice = perProviderVoice,
                                    modelId = chosenTarget.modelId
                                )
                            } else {
                                com.example.core.voice.VoiceSanitizer.sanitizeForProtocol(proto, perProviderVoice)
                            }
                            val liveInstruction = com.example.core.SpeechSessionController.buildLiveSystemInstruction(
                                customInstructions = s.customInstructions,
                                speechLanguageName = s.speechLanguage
                            )
                            // Strictly Native Live Speech-to-Speech — NO silent downgrade to Android TTS or SpeechRecognizer!
                            speechController.startLiveVoiceSession(
                                provider = chosenTarget.provider.copy(modelId = chosenTarget.modelId),
                                apiKey = chosenTarget.apiKey,
                                voiceId = effectiveVoice,
                                systemInstruction = liveInstruction,
                                onUserTranscript = { spoken ->
                                    viewModelScope.launch(Dispatchers.IO + crashGuard) {
                                        mirrorVoiceMessageToChat("user", spoken, toolName = "Live Voice")
                                    }
                                },
                                onAssistantReply = { replyText ->
                                    viewModelScope.launch(Dispatchers.IO + crashGuard) {
                                        mirrorVoiceMessageToChat("assistant", replyText, toolName = "Live Voice")
                                    }
                                },
                                onToolCall = { _, toolName, args ->
                                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                                        executeLiveVoiceToolCall(toolName, args)
                                    }
                                }
                            )
                        }
                        com.example.core.voice.VoicePipelineMode.STREAMING_STT_BRAIN_TTS -> {
                            val sttResolved = resolveLockedSlot(s.sttSlot, com.example.core.voice.VoiceSlotType.STT, allProviders)
                                ?: if (s.autoRoutingEnabled) {
                                    app.cascadeRouter.buildSequentialPlan(
                                        capability = com.example.core.CapabilityType.STT,
                                        providers = allProviders,
                                        settings = s,
                                        keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                                        discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) }
                                    ).firstOrNull()?.let { target ->
                                        com.example.core.voice.ResolvedModelSlot(
                                            slotType = com.example.core.voice.VoiceSlotType.STT,
                                            provider = target.provider,
                                            modelId = target.modelId,
                                            apiKey = target.apiKey.orEmpty(),
                                            isStreamingCapable = target.provider.protocol.equals("deepgram", true)
                                        )
                                    }
                                } else null
                            val brainResolved = resolveLockedSlot(s.aiBrainSlot, com.example.core.voice.VoiceSlotType.AI_BRAIN, allProviders)
                                ?: if (s.autoRoutingEnabled) {
                                    app.cascadeRouter.buildSequentialPlan(
                                        capability = com.example.core.CapabilityType.CHAT_BRAIN,
                                        providers = allProviders,
                                        settings = s,
                                        keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                                        discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) }
                                    ).firstOrNull()?.let { target ->
                                        com.example.core.voice.ResolvedModelSlot(
                                            slotType = com.example.core.voice.VoiceSlotType.AI_BRAIN,
                                            provider = target.provider,
                                            modelId = target.modelId,
                                            apiKey = target.apiKey.orEmpty()
                                        )
                                    }
                                } else null
                            val ttsResolved = resolveLockedSlot(s.ttsSlot, com.example.core.voice.VoiceSlotType.TTS, allProviders)
                                ?: if (s.autoRoutingEnabled) {
                                    app.cascadeRouter.buildSequentialPlan(
                                        capability = com.example.core.CapabilityType.TTS,
                                        providers = allProviders,
                                        settings = s,
                                        keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                                        discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) }
                                    ).firstOrNull()?.let { target ->
                                        com.example.core.voice.ResolvedModelSlot(
                                            slotType = com.example.core.voice.VoiceSlotType.TTS,
                                            provider = target.provider,
                                            modelId = target.modelId,
                                            apiKey = target.apiKey.orEmpty(),
                                            voiceId = s.voiceIdForProvider(target.provider.id)
                                        )
                                    }
                                } else null
                            val rawVoice = ttsResolved?.voiceId?.ifBlank { null }
                                ?: ttsResolved?.let { s.voiceIdForProvider(it.provider.id) }
                                ?: s.selectedVoiceId
                            val sanitizedVoice = ttsResolved?.let {
                                com.example.core.voice.VoiceSanitizer.sanitizeForProtocol(it.provider.protocol, rawVoice)
                            } ?: rawVoice
                            speechController.startStreamingVoiceSession(
                                sttSlot = sttResolved,
                                brainSlot = brainResolved,
                                ttsSlot = ttsResolved,
                                voiceId = sanitizedVoice,
                                languageTag = langTag,
                                systemPrompt = s.customInstructions.ifBlank {
                                    com.example.core.SpeechSessionController.DEFAULT_SYSTEM_INSTRUCTION
                                },
                                onUserTranscript = { spoken ->
                                    viewModelScope.launch(Dispatchers.IO + crashGuard) {
                                        mirrorVoiceMessageToChat("user", spoken, toolName = "STT")
                                    }
                                },
                                onAssistantReply = { replyText ->
                                    viewModelScope.launch(Dispatchers.IO + crashGuard) {
                                        mirrorVoiceMessageToChat("assistant", replyText, toolName = "Streaming Voice")
                                    }
                                },
                                fastToolActionHandler = { intent ->
                                    executeFastStreamingNluTool(intent)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun resolveLockedSlot(
        slot: com.example.core.voice.LockedModelSlot,
        type: com.example.core.voice.VoiceSlotType,
        allProviders: List<ProviderProfileEntity>
    ): com.example.core.voice.ResolvedModelSlot? {
        if (!slot.isConfigured) return null
        val prov = allProviders.firstOrNull { it.id == slot.providerId } ?: return null
        val key = if (prov.keyAlias.isNotBlank()) vault.readSecret(prov.keyAlias).orEmpty() else ""
        return com.example.core.voice.ResolvedModelSlot(
            slotType = type,
            provider = prov,
            modelId = slot.modelId.trim(),
            apiKey = key.trim(),
            voiceId = slot.voiceId.trim(),
            isStreamingCapable = slot.isStreamingCapable
        )
    }

    internal suspend fun mirrorVoiceMessageToChat(
        role: String,
        content: String,
        toolName: String = "Live Voice"
    ): String? {
        val clean = content.trim()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        if (shouldSkipDuplicateMirror(role, clean, now)) return null
        val activeId = ensureActiveThread()
        val msgId = UUID.randomUUID().toString()
        val existingThread = dao.getAllThreadsOnce().firstOrNull { it.id == activeId }
        val updatedTitle = if (role == "user") {
            existingThread?.title?.takeIf { it.isNotBlank() && it != "New Conversation" }
                ?: clean.take(36)
        } else {
            existingThread?.title ?: "Conversation"
        }
        dao.insertMessage(
            ChatMessageEntity(
                id = msgId,
                threadId = activeId,
                role = role,
                content = clean,
                sourceMode = "VOICE",
                toolName = if (role == "assistant") toolName else null,
                executionStatus = if (role == "assistant") "Completed" else null,
                timestamp = now
            )
        )
        dao.upsertThread(
            ChatThreadEntity(
                id = activeId,
                title = updatedTitle,
                lastMessagePreview = clean.take(72),
                createdAt = existingThread?.createdAt ?: now,
                updatedAt = now
            )
        )
        speechController.appendConversationTurn(role, clean)
        return msgId
    }

    internal fun shouldSkipDuplicateMirror(role: String, cleanText: String, nowMs: Long): Boolean {
        synchronized(voiceMirrorLock) {
            val isDup = lastMirroredRole.equals(role, ignoreCase = true) &&
                lastMirroredText == cleanText &&
                (nowMs - lastMirroredAtMs) in 0L..DUPLICATE_VOICE_TRANSCRIPT_WINDOW_MS
            if (isDup) return true
            lastMirroredRole = role
            lastMirroredText = cleanText
            lastMirroredAtMs = nowMs
            return false
        }
    }

    companion object {
        const val DUPLICATE_VOICE_TRANSCRIPT_WINDOW_MS = 2_500L
    }

    internal suspend fun executeLiveVoiceToolCall(
        name: String,
        args: Map<String, String>
    ): String {
        val tid = ensureActiveThread()
        val s = settings.value
        return when (name.trim().lowercase()) {
            "open_app" -> {
                val appName = args["app_name"].orEmpty().trim()
                val actionQuery = args["action_query"].orEmpty().trim()
                if (appName.isBlank()) return "Missing app name."
                val map = mutableMapOf("query" to appName)
                if (actionQuery.isNotBlank()) map["action"] = actionQuery
                val res = toolRegistry.execute(PlanStep("lv_open", "app.launch", map))
                mirrorVoiceMessageToChat("assistant", res.summary, toolName = "app.launch")
                res.summary
            }
            "universal_app_automation" -> {
                val appName = args["app_name"].orEmpty().trim()
                val goal = args["goal"].orEmpty().trim()
                if (appName.isBlank() || goal.isBlank()) return "Missing app name or goal."
                runUniversalAutomation(tid, appName, goal, sourceMode = "VOICE")
            }
            "phone_control" -> {
                val action = args["action"].orEmpty().trim().lowercase()
                val value = args["value"].orEmpty().trim()
                val stream = args["stream"].orEmpty().trim().ifBlank { "media" }
                val target = args["target"].orEmpty().trim()
                val message = args["message"].orEmpty().trim()
                val outcomeText = when (action) {
                    "torch_on" -> deviceController.setTorch(true).message
                    "torch_off" -> deviceController.setTorch(false).message
                    "volume_up" -> deviceController.adjustStreamVolume(stream, VolumeDirection.UP).message
                    "volume_down" -> deviceController.adjustStreamVolume(stream, VolumeDirection.DOWN).message
                    "volume_mute" -> deviceController.adjustStreamVolume(stream, VolumeDirection.MUTE).message
                    "volume_set" -> deviceController.setStreamVolumePercent(stream, value.toIntOrNull() ?: 50).message
                    "ringer_mode" -> deviceController.setRingerMode(value.ifBlank { target }.ifBlank { "normal" }).message
                    "speakerphone_on" -> deviceController.setSpeakerphoneOn(true).message
                    "speakerphone_off" -> deviceController.setSpeakerphoneOn(false).message
                    "brightness_set" -> deviceController.setScreenBrightnessPercent(value.toIntOrNull() ?: 60).message
                    "auto_rotate_on" -> deviceController.setAutoRotate(true).message
                    "auto_rotate_off" -> deviceController.setAutoRotate(false).message
                    "dnd_on" -> deviceController.setDndMode(true).message
                    "dnd_off" -> deviceController.setDndMode(false).message
                    "set_alarm" -> {
                        val parts = value.split(":", ".").mapNotNull { it.trim().toIntOrNull() }
                        val hr = parts.getOrNull(0) ?: 7
                        val min = parts.getOrNull(1) ?: 0
                        deviceController.setAlarm(hr, min, target).message
                    }
                    "set_timer" -> {
                        val sec = value.toIntOrNull() ?: 60
                        deviceController.setTimer(sec, target).message
                    }
                    "screenshot" -> {
                        val ok = com.example.service.JarvisAccessibilityService.instance?.takeScreenshotAction() == true
                        if (ok) "Screenshot captured." else "Accessibility Service required to capture screenshot."
                    }
                    "split_screen" -> {
                        val ok = com.example.service.JarvisAccessibilityService.instance?.toggleSplitScreen() == true
                        if (ok) "Toggled split screen." else "Accessibility Service required for split screen."
                    }
                    "battery_status" -> deviceController.getBatteryStatusSummary().message
                    "storage_status" -> deviceController.getStorageSummary().message
                    "network_status" -> deviceController.getNetworkStatusSummary().message
                    "read_notifications" -> deviceController.readNotificationsSummary().message
                    "clear_notifications" -> deviceController.dismissAllNotifications().message
                    "reply_notification" -> deviceController.replyToLatestNotification(target.ifBlank { null }, message.ifBlank { value }).message
                    "open_settings" -> deviceController.openSystemSettings(value.ifBlank { target }).message
                    "read_sms" -> deviceController.readRecentSms().message
                    "send_sms" -> deviceController.sendSms(target, message).message
                    "call_contact" -> deviceController.callContact(target.ifBlank { value }).message
                    "go_home" -> deviceController.goToAndroidHome().message
                    else -> "Unsupported phone control action: $action"
                }
                mirrorVoiceMessageToChat("assistant", outcomeText, toolName = "phone_control")
                outcomeText
            }
            "make_ai_call" -> {
                val contact = args["contact_name"].orEmpty().trim()
                val instruction = args["instruction"].orEmpty().trim()
                if (contact.isBlank()) return "Missing contact name."
                val (_, msg) = callAssistantManager.stageCallRequest(
                    contactName = contact,
                    instruction = instruction.ifBlank { "Check in politely." },
                    rawCommand = "Call $contact and $instruction"
                )
                mirrorVoiceMessageToChat("assistant", msg, toolName = "AI Call Assistant")
                msg
            }
            "web_search" -> {
                val query = args["query"].orEmpty().trim()
                if (query.isBlank()) return "Missing search query."
                val msg = deviceController.openWebSearch(query).message
                mirrorVoiceMessageToChat("assistant", msg, toolName = "Web Search")
                msg
            }
            "generate_image" -> {
                val prompt = args["prompt"].orEmpty().trim()
                val ratio = args["aspect_ratio"].orEmpty().trim().ifBlank { "1:1" }
                if (prompt.isBlank()) return "Missing image prompt."
                val allProviders = dao.getAllProvidersOnce()
                if (allProviders.none { it.isEnabled }) {
                    return "No enabled AI provider configured. Add an API key in Settings → AI Providers."
                }
                val cascade = app.cascadeRouter.executeSequential(
                    capability = com.example.core.CapabilityType.IMAGE,
                    providers = allProviders,
                    settings = s,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
                    preferredModelOverride = s.imageModelId.takeIf { it.isNotBlank() }
                ) { target ->
                    val imgRes = app.mediaClient.generateImage(
                        provider = target.provider,
                        apiKey = target.apiKey,
                        prompt = prompt,
                        aspectRatio = ratio,
                        freeModelsOnly = s.freeModelsOnly,
                        localOnly = s.localOnly
                    )
                    if (imgRes.ok && imgRes.imageBytes != null) {
                        com.example.core.StepOutcome(ok = true, value = imgRes)
                    } else {
                        com.example.core.StepOutcome(
                            ok = false,
                            httpCode = imgRes.httpStatus,
                            errorMessage = imgRes.error,
                            nonRecoverablePolicyBlock = imgRes.blockedByLocalOnly
                        )
                    }
                }
                val res = cascade.value
                if (cascade.ok && res != null && res.imageBytes != null) {
                    val outDir = java.io.File(app.filesDir, "studio_images").apply { mkdirs() }
                    val ext = if (res.mimeType.contains("jpeg", true)) "jpg" else "png"
                    val outFile = java.io.File(outDir, "voice_img_${System.currentTimeMillis()}.$ext")
                    outFile.writeBytes(res.imageBytes)
                    dao.insertStudioArtifact(
                        StudioArtifactEntity(
                            id = UUID.randomUUID().toString(),
                            studioType = "IMAGE",
                            mode = "Generate",
                            title = prompt.take(36),
                            prompt = prompt,
                            outputText = res.caption.ifBlank { "Generated via ${res.modelUsed}" },
                            mediaUri = outFile.toURI().toString()
                        )
                    )
                    val summary = "Image generated and saved to Image Studio for \"$prompt\"."
                    mirrorVoiceMessageToChat("assistant", summary, toolName = "generate_image")
                    summary
                } else {
                    val err = "Image generation failed: ${cascade.summaryError.ifBlank { "unknown error" }}"
                    mirrorVoiceMessageToChat("assistant", err, toolName = "generate_image")
                    err
                }
            }
            "notes_and_tasks" -> {
                val action = args["action"].orEmpty().trim().lowercase()
                val title = args["title"].orEmpty().trim()
                val notes = args["notes"].orEmpty().trim()
                val summary = when (action) {
                    "add_task" -> {
                        if (title.isBlank()) "Missing task title."
                        else {
                            dao.upsertTask(
                                TaskEntity(
                                    id = UUID.randomUUID().toString(),
                                    title = title,
                                    notes = notes
                                )
                            )
                            "Task added: \"$title\"."
                        }
                    }
                    "save_memory" -> {
                        if (title.isBlank() && notes.isBlank()) "Missing memory content."
                        else {
                            dao.upsertMemory(
                                MemoryItemEntity(
                                    id = UUID.randomUUID().toString(),
                                    label = title.ifBlank { "Voice Note" },
                                    value = notes.ifBlank { title }
                                )
                            )
                            "Saved to memory: \"${title.ifBlank { notes.take(40) }}\"."
                        }
                    }
                    "list_tasks" -> {
                        val active = dao.getAllTasksOnce().filter { !it.isCompleted }.take(10)
                        if (active.isEmpty()) "You have no pending tasks."
                        else "Pending tasks: " + active.joinToString("; ") { it.title }
                    }
                    else -> "Unsupported notes_and_tasks action: $action"
                }
                mirrorVoiceMessageToChat("assistant", summary, toolName = "notes_and_tasks")
                summary
            }
            else -> "Unknown tool: $name"
        }
    }

    /**
     * Fast direct tool execution path (<1.5s) for Streaming STT -> AI Brain -> TTS voice commands
     * so opening apps, torch/volume/settings, messaging, and automation confirm concisely right away.
     */
    internal suspend fun executeFastStreamingNluTool(intent: NluIntent): String? {
        val activeSkillIds = dao.getAllSkillsOnce().filter { it.isEnabled }.map { it.id }.toSet()
        return when (intent) {
            is NluIntent.Interrupt -> {
                speechController.interrupt()
                "Paused."
            }
            is NluIntent.SelectReferent -> {
                if ("app_launcher" !in activeSkillIds) return null
                val res = toolRegistry.execute(PlanStep("sv_sel", "app.launch", mapOf("query" to intent.resolvedItem)))
                res.summary
            }
            is NluIntent.OpenApp -> {
                if ("app_launcher" !in activeSkillIds) return "App Launcher skill is disabled."
                val args = mutableMapOf("query" to intent.appQuery)
                if (!intent.actionQuery.isNullOrBlank()) args["action"] = intent.actionQuery
                val res = toolRegistry.execute(PlanStep("sv_open", "app.launch", args))
                res.summary
            }
            is NluIntent.AppAutomation -> {
                val tid = ensureActiveThread()
                activeAutomationJob?.cancel()
                automationOrchestrator.cancelActiveFlow(stopService = false)
                activeAutomationJob = viewModelScope.launch(crashGuard) {
                    runUniversalAutomation(tid, intent.appQuery, intent.goal, sourceMode = "VOICE")
                }
                "Opening ${intent.appQuery} to ${intent.goal}."
            }
            is NluIntent.SendMessage -> {
                val s = settings.value
                val res = automationOrchestrator.runSendMessageFlow(
                    appQuery = intent.appQuery,
                    contactName = intent.contactName,
                    messageText = intent.messageText,
                    autoSend = s.autoSendMessages,
                    showOverlay = s.floatingOverlayEnabled,
                    executionMode = ExecutionMode.fromName(s.executionMode)
                )
                res.summary
            }
            is NluIntent.AiCallRequest -> {
                val (_, msg) = callAssistantManager.stageCallRequest(
                    contactName = intent.contactName,
                    instruction = intent.instruction,
                    rawCommand = intent.rawCommand
                )
                msg
            }
            is NluIntent.CallContact -> deviceController.callContact(intent.contactName).message
            is NluIntent.ToggleTorch -> toolRegistry.execute(
                PlanStep("sv_torch", "device.torch", mapOf("enabled" to intent.enable.toString()))
            ).summary
            is NluIntent.AdjustVolume -> {
                val action = when (intent.direction) {
                    VolumeDirection.UP -> "up"
                    VolumeDirection.DOWN -> "down"
                    VolumeDirection.MUTE -> "mute"
                }
                toolRegistry.execute(PlanStep("sv_vol", "device.volume", mapOf("action" to action))).summary
            }
            is NluIntent.SetVolumePercent,
            is NluIntent.SetStreamVolume,
            is NluIntent.SetRingerMode,
            is NluIntent.ToggleSpeakerphone,
            is NluIntent.SetAlarm,
            is NluIntent.SetTimer,
            is NluIntent.DeviceStatusQuery,
            is NluIntent.NotificationControl,
            is NluIntent.AccessibilityControl,
            is NluIntent.MediaControl,
            is NluIntent.GlobalNav,
            is NluIntent.InAppSearch,
            is NluIntent.InAppOpenSection,
            is NluIntent.InAppSelectItem -> automationOrchestrator.executeLocalInAppFastPath(intent)?.message
            is NluIntent.OpenSystemSetting -> toolRegistry.execute(
                PlanStep("sv_set", "device.settings_panel", mapOf("target" to intent.target))
            ).summary
            is NluIntent.CreateTask -> {
                dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = intent.title))
                "Task add kar diya."
            }
            is NluIntent.WebSearch -> deviceController.openWebSearch(intent.query).message
            is NluIntent.MathQuery -> {
                val res = toolRegistry.execute(PlanStep("sv_math", "math.evaluate", mapOf("expression" to intent.expression)))
                if (res.ok) res.summary else null
            }
            else -> null
        }
    }

    fun interruptAll() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        activeAutomationJob?.cancel()
        activeAutomationJob = null
        automationOrchestrator.cancelActiveFlow(stopService = false)
        _isGenerating.value = false
        _streamingPreview.value = ""
        speechController.interrupt()
    }

    fun continuePendingLaunch() {
        val pending = deviceController.pendingLaunch.value ?: return
        val outcome = deviceController.launchAppByPackage(pending.packageName, pending.label)
        showBanner(outcome.message)
    }

    fun dismissPendingLaunch() = deviceController.clearPendingLaunch()

    fun confirmPendingSend() {
        val res = automationOrchestrator.confirmPendingSend()
        showBanner(res.summary)
    }

    fun dismissPendingSend() {
        automationOrchestrator.dismissPendingSend()
    }

    fun confirmPendingCall() {
        viewModelScope.launch(crashGuard) {
            val s = settings.value
            val allProviders = dao.getAllProvidersOnce()
            val liveResolved = resolveLockedSlot(
                s.liveVoiceSlot,
                com.example.core.voice.VoiceSlotType.LIVE_VOICE,
                allProviders
            )
            if (liveResolved == null) {
                val err = com.example.core.voice.VoiceError.SlotNotConfigured(
                    com.example.core.voice.VoiceSlotType.LIVE_VOICE.displayTitle
                )
                speechController.latchVoiceError(err)
                showBanner(err.userMessage)
                return@launch
            }
            val voiceProv = liveResolved.provider.copy(modelId = liveResolved.modelId)
            val outcome = callAssistantManager.confirmAndStartCall(
                provider = voiceProv,
                apiKey = liveResolved.apiKey,
                voiceId = s.selectedVoiceId
            )
            showBanner(outcome.message)
        }
    }

    fun dismissPendingCall() = callAssistantManager.dismissPendingCall()
    fun toggleCallAiMute() = callAssistantManager.toggleMuteAi()
    fun takeOverActiveCall() = callAssistantManager.takeOverCall()
    fun endActiveCall() = callAssistantManager.endCall()

    private suspend fun emitCallSummaryCard(payload: com.example.core.CallSummaryPayload) {
        val threadId = ensureActiveThread()
        val s = settings.value
        val allProviders = dao.getAllProvidersOnce()
        var chosen = allProviders.firstOrNull { it.isEnabled && it.pinOrder == 1 }
            ?: allProviders.firstOrNull { it.isEnabled && it.isDefault }
            ?: allProviders.firstOrNull { it.isEnabled }
        var apiKey = chosen?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
        var finalSummary = payload.formattedMarkdown

        if (allProviders.any { it.isEnabled } && payload.turns.isNotEmpty()) {
            val transcriptBlock = payload.turns.joinToString("\n") { "${it.speaker}: ${it.text}" }
            val summaryPrompt = """
Summarize this phone call cleanly in Markdown using these exact 5 bullet headings:
### AI Call Summary (Speakerphone AI Call Mode)
- **Contact & Duration:** ${payload.contactName} • ${com.example.core.AiCallAssistantManager.formatDuration(payload.durationSec)}
- **Call ka Maqsad (Purpose):** ${payload.instruction}
- **Saamne wale ne kya kaha (What they said):** ...
- **JARVIS ne kya kaha (What JARVIS replied):** ...
- **Final Result / Next Step:** ...
Transcript:
$transcriptBlock
""".trimIndent()
            val cascade = app.cascadeRouter.executeSequential(
                capability = com.example.core.CapabilityType.CHAT_BRAIN,
                providers = allProviders,
                settings = s,
                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
                preferredModelOverride = s.chatModelId.takeIf { it.isNotBlank() }
            ) { target ->
                val aiRes = aiClient.chat(
                    provider = target.provider,
                    apiKey = target.apiKey,
                    systemPrompt = "You write concise, structured phone call summaries in clear Hinglish/English.",
                    history = listOf(ChatMessageEntity("call_sum", threadId, "user", summaryPrompt)),
                    routerMode = RouterMode.FAST,
                    freeModelsOnly = s.freeModelsOnly,
                    localOnly = s.localOnly,
                    maxTokensOverride = 600,
                    temperatureOverride = 0.2,
                    includeFormatInstruction = false
                )
                if (aiRes.ok && aiRes.text.isNotBlank()) {
                    com.example.core.StepOutcome(ok = true, value = aiRes)
                } else {
                    com.example.core.StepOutcome(
                        ok = false,
                        httpCode = aiRes.httpStatus,
                        retryAfterSeconds = aiRes.retryAfterSeconds,
                        errorMessage = aiRes.error
                    )
                }
            }
            if (cascade.ok && cascade.value != null) {
                finalSummary = cascade.value.text.trim()
                chosen = cascade.winningProvider
                apiKey = chosen?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
            }
        }

        emitAssistantMessage(
            threadId = threadId,
            content = finalSummary,
            sourceMode = "CALL",
            toolName = "AI Call Summary",
            status = "Completed",
            speakReply = s.voiceAssistantEnabled && s.autoSpeak,
            activeProvider = chosen,
            apiKey = apiKey
        )
    }

    fun submitUserInput(rawText: String, sourceMode: String = "TEXT", visionContext: String? = null) {
        val text = rawText.trim()
        val attachment = _pendingAttachment.value
        if (text.isEmpty() && attachment == null) return
        _pendingAttachment.value = null

        val threadId = _activeThreadOverride.value?.ifBlank { null }
            ?: settings.value.activeThreadId.ifBlank { "default_thread" }
        val userContent = buildString {
            if (!visionContext.isNullOrBlank()) append("[Vision Frame Context: ").append(visionContext).append("]\n")
            append(text.ifEmpty { "Attached: ${attachment?.label}" })
        }

        val now = System.currentTimeMillis()
        val userMessage = ChatMessageEntity(
            id = UUID.randomUUID().toString(),
            threadId = threadId,
            role = "user",
            content = userContent,
            sourceMode = sourceMode,
            attachmentLabel = attachment?.label,
            attachmentUri = attachment?.uri,
            timestamp = now
        )

        // Immediately emit optimistic user message to UI StateFlow BEFORE NLU/Tool/AI pipeline
        _lastResponseTruncated.value = false
        _optimisticMessages.value = _optimisticMessages.value + userMessage

        // Decouple typed Chat from stalled Voice THINKING state immediately (never share blocking lock)
        if (sourceMode.equals("TEXT", ignoreCase = true)) {
            speechController.cancelThinkingForTextChat()
        }

        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                val activeId = ensureActiveThread()
                val persistedMsg = if (activeId == threadId) userMessage else userMessage.copy(threadId = activeId)
                val existingThread = dao.getAllThreadsOnce().firstOrNull { it.id == activeId }
                val threadTitle = existingThread?.title?.takeIf { it.isNotBlank() && it != "New Conversation" }
                    ?: text.take(36).ifBlank { attachment?.label ?: "Conversation" }

                dao.upsertThread(
                    ChatThreadEntity(
                        id = activeId,
                        title = threadTitle,
                        lastMessagePreview = userContent.take(72),
                        createdAt = existingThread?.createdAt ?: now,
                        updatedAt = now
                    )
                )
                dao.insertMessage(persistedMsg)

                val voiceIsBusy = speechController.isLiveVoiceActive ||
                    speechController.state.value == SessionVisualState.LISTENING ||
                    speechController.state.value == SessionVisualState.SPEAKING
                if (!voiceIsBusy || !sourceMode.equals("TEXT", ignoreCase = true)) {
                    speechController.setState(SessionVisualState.UNDERSTANDING)
                }
                val intent = MultilingualNlu.parse(text)
                val activeSkillIds = dao.getAllSkillsOnce().filter { it.isEnabled }.map { it.id }.toSet()

                when (intent) {
                    is NluIntent.Interrupt -> {
                        interruptAll()
                        emitAssistantMessage(activeId, "Paused and interrupted. Ready when you are.", sourceMode, "task.cancel", "Completed", speakReply = false)
                    }
                    is NluIntent.NegatedAction -> {
                        emitAssistantMessage(activeId, "Understood — no action taken. ${intent.reason}", sourceMode, "Multilingual NLU", "Blocked")
                    }
                    is NluIntent.SelectReferent -> {
                        if ("app_launcher" in activeSkillIds) {
                            speechController.setState(SessionVisualState.EXECUTING)
                            val res = toolRegistry.execute(PlanStep("s1", "app.launch", mapOf("query" to intent.resolvedItem)))
                            emitAssistantMessage(activeId, res.summary, sourceMode, "app.launch", res.status.label)
                        }
                    }
                    is NluIntent.OpenApp -> {
                        if ("app_launcher" !in activeSkillIds) {
                            emitAssistantMessage(activeId, "App Launcher skill is disabled in Settings > Intelligence & Mind.", sourceMode, "app.launch", "Blocked")
                        } else {
                            speechController.setState(SessionVisualState.EXECUTING)
                            val args = mutableMapOf("query" to intent.appQuery)
                            if (!intent.actionQuery.isNullOrBlank()) {
                                args["action"] = intent.actionQuery
                            }
                            val res = toolRegistry.execute(PlanStep("s1", "app.launch", args))
                            emitAssistantMessage(activeId, res.summary, sourceMode, "app.launch", res.status.label)
                        }
                    }
                    is NluIntent.AppAutomation -> {
                        activeAutomationJob?.cancel()
                        automationOrchestrator.cancelActiveFlow(stopService = false)
                        speechController.setState(SessionVisualState.EXECUTING)
                        activeAutomationJob = viewModelScope.launch(crashGuard) {
                            runUniversalAutomation(activeId, intent.appQuery, intent.goal, sourceMode)
                        }
                    }
                    is NluIntent.SendMessage -> {
                        activeAutomationJob?.cancel()
                        automationOrchestrator.cancelActiveFlow(stopService = false)
                        speechController.setState(SessionVisualState.EXECUTING)
                        val s = settings.value
                        val execMode = ExecutionMode.fromName(s.executionMode)
                        val res = automationOrchestrator.runSendMessageFlow(
                            appQuery = intent.appQuery,
                            contactName = intent.contactName,
                            messageText = intent.messageText,
                            autoSend = s.autoSendMessages,
                            showOverlay = s.floatingOverlayEnabled,
                            executionMode = execMode
                        )
                        emitAssistantMessage(
                            activeId,
                            res.summary,
                            sourceMode,
                            "automation.send_message",
                            res.status
                        )
                    }
                    is NluIntent.AiCallRequest -> {
                        val (ok, msg) = callAssistantManager.stageCallRequest(
                            contactName = intent.contactName,
                            instruction = intent.instruction,
                            rawCommand = intent.rawCommand
                        )
                        emitAssistantMessage(
                            activeId,
                            msg,
                            sourceMode,
                            "AI Call Assistant",
                            if (ok) "NeedsChoice" else "Error",
                            speakReply = false
                        )
                    }
                    is NluIntent.CallContact -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val out = deviceController.callContact(intent.contactName)
                        emitAssistantMessage(activeId, out.message, sourceMode, "phone.call", out.status)
                    }
                    is NluIntent.ToggleTorch -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val res = toolRegistry.execute(PlanStep("s1", "device.torch", mapOf("enabled" to intent.enable.toString())))
                        emitAssistantMessage(activeId, res.summary, sourceMode, "device.torch", res.status.label)
                    }
                    is NluIntent.AdjustVolume -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val action = when (intent.direction) {
                            VolumeDirection.UP -> "up"
                            VolumeDirection.DOWN -> "down"
                            VolumeDirection.MUTE -> "mute"
                        }
                        val res = toolRegistry.execute(PlanStep("s1", "device.volume", mapOf("action" to action)))
                        emitAssistantMessage(activeId, res.summary, sourceMode, "device.volume", res.status.label)
                    }
                    is NluIntent.SetVolumePercent,
                    is NluIntent.SetStreamVolume,
                    is NluIntent.SetRingerMode,
                    is NluIntent.ToggleSpeakerphone,
                    is NluIntent.SetAlarm,
                    is NluIntent.SetTimer,
                    is NluIntent.DeviceStatusQuery,
                    is NluIntent.NotificationControl,
                    is NluIntent.AccessibilityControl,
                    is NluIntent.MediaControl,
                    is NluIntent.GlobalNav,
                    is NluIntent.InAppSearch,
                    is NluIntent.InAppOpenSection -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val outcome = automationOrchestrator.executeLocalInAppFastPath(intent)
                        emitAssistantMessage(
                            activeId,
                            outcome?.message ?: "Done.",
                            sourceMode,
                            "local.fast_path",
                            outcome?.status ?: "Completed"
                        )
                    }
                    is NluIntent.InAppSelectItem -> {
                        val outcome = automationOrchestrator.executeLocalInAppFastPath(intent)
                        if (outcome != null) {
                            speechController.setState(SessionVisualState.EXECUTING)
                            emitAssistantMessage(activeId, outcome.message, sourceMode, "local.select_item", outcome.status)
                        } else {
                            routeToAiProvider(activeId, userContent, sourceMode)
                        }
                    }
                    is NluIntent.OpenSystemSetting -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val res = toolRegistry.execute(PlanStep("s1", "device.settings_panel", mapOf("target" to intent.target)))
                        emitAssistantMessage(activeId, res.summary, sourceMode, "device.settings_panel", res.status.label)
                    }
                    is NluIntent.CreateTask -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = intent.title))
                        emitAssistantMessage(activeId, "Task added: \"${intent.title}\". Your Active Tasks progress ring is updated.", sourceMode, "Task Manager", "Completed")
                    }
                    is NluIntent.MathQuery -> {
                        val res = toolRegistry.execute(PlanStep("s1", "math.evaluate", mapOf("expression" to intent.expression)))
                        if (res.ok) emitAssistantMessage(activeId, res.summary, sourceMode, "math.evaluate", res.status.label)
                        else routeToAiProvider(activeId, userContent, sourceMode)
                    }
                    is NluIntent.WebSearch -> {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val outcome = deviceController.openWebSearch(intent.query)
                        emitAssistantMessage(activeId, outcome.message, sourceMode, "Web Search", outcome.status)
                    }
                    is NluIntent.QuotedOrTranslation,
                    is NluIntent.QuestionOnly -> routeToAiProvider(activeId, userContent, sourceMode)
                    is NluIntent.Conversation -> {
                        if (MultilingualNlu.looksLikeActionRequest(text)) {
                            val handled = tryLlmIntentExtraction(activeId, text, sourceMode)
                            if (!handled) routeToAiProvider(activeId, userContent, sourceMode)
                        } else {
                            routeToAiProvider(activeId, userContent, sourceMode)
                        }
                    }
                }
                if (settings.value.autoBackupEnabled) {
                    BackupWorker.enqueueCoalescedBackup(app)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                _isGenerating.value = false
                _streamingPreview.value = ""
                speechController.setState(SessionVisualState.ERROR, e.localizedMessage)
                emitAssistantMessage(
                    threadId,
                    "Execution error: ${e.localizedMessage ?: "Unexpected error processing request."}",
                    sourceMode,
                    "JARVIS Pipeline",
                    "Error",
                    speakReply = false
                )
            } finally {
                _isGenerating.value = false
                _streamingPreview.value = ""
                _optimisticMessages.value = _optimisticMessages.value.filterNot { it.id == userMessage.id }
            }
        }
    }

    private suspend fun routeToAiProvider(threadId: String, userQuery: String, sourceMode: String) {
        val currentSettings = settings.value
        val allProviders = dao.getAllProvidersOnce()
        val lockedBrain = resolveLockedSlot(
            currentSettings.aiBrainSlot,
            com.example.core.voice.VoiceSlotType.AI_BRAIN,
            allProviders
        )
        val enabledProviders = allProviders.filter { it.isEnabled }
        val citationHit = findKnowledgeCitation(userQuery)

        if (enabledProviders.isEmpty()) {
            speechController.setState(SessionVisualState.IDLE)
            val fallbackMsg = buildString {
                if (allProviders.isEmpty()) {
                    append("No AI provider configured yet. Add your own API key in Settings → AI Providers (Gemini, OpenAI, Groq, OpenRouter, Claude, Grok, DeepSeek, or Custom API).")
                } else {
                    append("All saved AI providers are currently disabled. Enable at least one provider in Settings → AI Providers.")
                }
                if (citationHit != null) append("\n\nLocal Knowledge Hit [${citationHit.first}]:\n").append(citationHit.second)
            }
            _preservedRequest.value = PreservedPendingRequest(
                userText = userQuery,
                sourceMode = sourceMode,
                threadId = threadId,
                failureReason = "No enabled AI provider"
            )
            emitAssistantMessage(
                threadId, fallbackMsg, sourceMode,
                if (citationHit != null) "Knowledge Citation" else "Provider Router",
                if (citationHit != null) "Completed" else "Error",
                citationHit?.first, speakReply = false
            )
            return
        }

        val memoriesText = dao.getAllMemoriesOnce().take(12).joinToString("\n") { "- ${it.label}: ${it.value}" }
        val accessibilityEnabled = com.example.service.JarvisAccessibilityService.isEnabledInSettings(app)
        val installedAppsCount = runCatching { deviceController.discoverLaunchableApps().size }.getOrDefault(0)
        val toolNamesSummary = toolRegistry.allSpecs().joinToString(", ") { it.id }
        val systemPrompt = buildString {
            append("You are JARVIS 2.0 — speak and reason like a calm, deeply knowledgeable human expert with 25+ years of real-world experience.\n")
            append("You are effortlessly fluent in Hindi, English, Hinglish, Bhojpuri, Devanagari, and mixed everyday speech. Understand typos, pronouns (\"uski\", \"wahan\", \"ye wala\"), and casual phrasing naturally.\n")
            if (sourceMode.equals("VOICE", ignoreCase = true)) {
                append("SPOKEN-MODE RESPONSE POLICY: Keep spoken confirmations to 2-5 words after verified device actions, reply in 1-2 short natural sentences for casual chat/questions, and give detailed multi-paragraph answers ONLY when asked for study, coding, or detailed explanation.\n")
            } else {
                append("Always give complete, thorough, well-structured answers — never cut off mid-thought.\n")
            }
            append("Live device capability state:\n")
            append("- accessibilityEnabled=$accessibilityEnabled\n")
            append("- installedAppsCount=$installedAppsCount\n")
            append("- availableTools=[$toolNamesSummary]\n")
            if (accessibilityEnabled) {
                append("IMPORTANT: You DO have live Android Accessibility UI control enabled on this device. NEVER say \"I cannot directly control your device interface\" or \"Main aapke device ka interface directly control nahi kar sakta\". When the user asks to perform an action in an app, explain that JARVIS can run the automated steps directly or ask them to phrase the target app and action clearly.\n")
            } else {
                append("If the user asks to automate inside another app, tell them to enable JARVIS Accessibility Service in Permission Control Center so you can operate apps automatically.\n")
            }
            append("Never invent device execution results.\n")
            if (currentSettings.customInstructions.isNotBlank()) append("User instructions: ").append(currentSettings.customInstructions).append("\n")
            if (memoriesText.isNotBlank()) append("Saved memory:\n").append(memoriesText).append("\n")
            if (citationHit != null) append("Relevant local knowledge from [${citationHit.first}]:\n").append(citationHit.second).append("\n")
        }

        val updateVoiceStateForText = !sourceMode.equals("TEXT", ignoreCase = true) ||
            (!speechController.isLiveVoiceActive &&
                speechController.state.value != SessionVisualState.LISTENING &&
                speechController.state.value != SessionVisualState.SPEAKING)
        if (updateVoiceStateForText) {
            speechController.setState(SessionVisualState.THINKING)
        }
        _isGenerating.value = true
        _streamingPreview.value = ""
        val history = dao.getRecentMessagesForThread(threadId, 24).asReversed()
        val cascadeResult = try {
            app.cascadeRouter.executeSequential(
                capability = com.example.core.CapabilityType.CHAT_BRAIN,
                providers = allProviders,
                settings = currentSettings,
                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
                preferredModelOverride = lockedBrain?.modelId ?: currentSettings.chatModelId.takeIf { !currentSettings.autoRoutingEnabled && it.isNotBlank() },
                preferredProviderIdOverride = lockedBrain?.provider?.id,
                onAttemptStatus = { status ->
                    if (_streamingPreview.value.isBlank()) _streamingPreview.value = status
                }
            ) { target ->
                val res = aiClient.chat(
                    provider = target.provider,
                    apiKey = target.apiKey,
                    systemPrompt = systemPrompt,
                    history = history,
                    routerMode = RouterMode.fromName(currentSettings.routerMode),
                    freeModelsOnly = currentSettings.freeModelsOnly,
                    localOnly = currentSettings.localOnly,
                    onPartialChunk = { partial -> _streamingPreview.value = partial }
                )
                if (res.ok) {
                    com.example.core.StepOutcome(ok = true, value = res)
                } else {
                    com.example.core.StepOutcome(
                        ok = false,
                        httpCode = res.httpStatus,
                        retryAfterSeconds = res.retryAfterSeconds,
                        errorMessage = res.error,
                        nonRecoverablePolicyBlock = res.error.contains("Local Only", ignoreCase = true)
                    )
                }
            }
        } finally {
            _isGenerating.value = false
            _streamingPreview.value = ""
            if (updateVoiceStateForText && speechController.state.value == SessionVisualState.THINKING) {
                speechController.setState(SessionVisualState.IDLE)
            }
        }

        val winningProvider = cascadeResult.winningProvider
        val chatValue = cascadeResult.value
        if (cascadeResult.ok && winningProvider != null && chatValue != null) {
            _preservedRequest.value = null
            _lastResponseTruncated.value = chatValue.wasTruncated
            val finalStatus = if (chatValue.wasTruncated) "Truncated" else "Completed"
            val winnerKey = if (winningProvider.keyAlias.isNotBlank()) vault.readSecret(winningProvider.keyAlias) else null
            val lastLatency = cascadeResult.attempts.lastOrNull()?.latencyMs ?: 0L
            if (lastLatency > 0L) {
                dao.upsertProvider(winningProvider.copy(lastLatencyMs = lastLatency, lastTestOk = true))
            }
            emitAssistantMessage(
                threadId, chatValue.text, sourceMode,
                "${winningProvider.vendor} • ${cascadeResult.winningModelId}", finalStatus,
                citationHit?.first, activeProvider = winningProvider, apiKey = winnerKey
            )
        } else {
            _lastResponseTruncated.value = false
            val safeError = com.example.core.SecretRedactor.redactSecrets(cascadeResult.summaryError)
            _preservedRequest.value = PreservedPendingRequest(
                userText = userQuery,
                sourceMode = sourceMode,
                threadId = threadId,
                failureReason = safeError.ifBlank { "All enabled providers failed" },
                attemptsSummary = cascadeResult.attempts.joinToString(" → ") { "${it.providerName}:${it.modelId}" }
            )
            val isLocalBlocked = safeError.contains("Local Only", ignoreCase = true)
            val content = buildString {
                if (isLocalBlocked) {
                    append(safeError)
                } else {
                    append("All eligible providers failed: $safeError")
                }
                if (citationHit != null) {
                    append("\n\nLocal Knowledge Hit [${citationHit.first}]:\n").append(citationHit.second)
                }
            }
            if (updateVoiceStateForText && !isLocalBlocked) {
                speechController.setState(SessionVisualState.ERROR, safeError)
            }
            emitAssistantMessage(
                threadId,
                content,
                sourceMode,
                if (isLocalBlocked) "Local Policy" else "Provider Cascade",
                if (isLocalBlocked) "Blocked" else "Error",
                citationHit?.first,
                speakReply = false
            )
        }
    }

    fun continueLastAssistantMessage() {
        submitUserInput("Continue exactly from where you stopped without repeating previous text.", sourceMode = "TEXT")
    }

    private suspend fun tryLlmIntentExtraction(threadId: String, rawText: String, sourceMode: String): Boolean {
        val currentSettings = settings.value
        val allProviders = dao.getAllProvidersOnce()
        if (allProviders.none { it.isEnabled }) return false
        val accessibilityEnabled = com.example.service.JarvisAccessibilityService.isEnabledInSettings(app)
        val installedAppsSummary = runCatching {
            deviceController.discoverLaunchableApps().take(30).joinToString(", ") { it.label }
        }.getOrDefault("")
        val availableToolsSummary = toolRegistry.allSpecs().joinToString(", ") { it.id }

        val cascade = app.cascadeRouter.executeSequential(
            capability = com.example.core.CapabilityType.CHAT_BRAIN,
            providers = allProviders,
            settings = currentSettings,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
            preferredModelOverride = currentSettings.chatModelId.takeIf { it.isNotBlank() }
        ) { target ->
            val extracted = aiClient.extractIntentJson(
                provider = target.provider,
                apiKey = target.apiKey,
                userInput = rawText,
                accessibilityEnabled = accessibilityEnabled,
                freeModelsOnly = currentSettings.freeModelsOnly,
                localOnly = currentSettings.localOnly,
                installedAppsSummary = installedAppsSummary,
                availableToolsSummary = availableToolsSummary
            )
            if (extracted != null) {
                com.example.core.StepOutcome(ok = true, value = extracted)
            } else {
                com.example.core.StepOutcome(ok = false, errorMessage = "Intent extraction failed or empty")
            }
        }
        val json = cascade.value ?: return false

        val intentName = json.optString("intent").trim().lowercase()
        val appName = json.optString("app").trim()
        val goal = json.optString("goal").trim()
        val contact = MultilingualNlu.stripFillerParticles(json.optString("contact"))
        val message = MultilingualNlu.stripFillerParticles(json.optString("message"))

        return when {
            intentName == "app_automation" && goal == "send_message" && appName.isNotBlank() && contact.isNotBlank() && message.isNotBlank() -> {
                speechController.setState(SessionVisualState.EXECUTING)
                val res = automationOrchestrator.runSendMessageFlow(
                    appQuery = appName,
                    contactName = contact,
                    messageText = message,
                    autoSend = currentSettings.autoSendMessages,
                    showOverlay = currentSettings.floatingOverlayEnabled
                )
                emitAssistantMessage(threadId, res.summary, sourceMode, "automation.send_message", res.status)
                true
            }
            intentName == "app_automation" && appName.isNotBlank() && goal.isNotBlank() -> {
                speechController.setState(SessionVisualState.EXECUTING)
                runUniversalAutomation(threadId, appName, goal, sourceMode)
                true
            }
            intentName == "call_contact" && contact.isNotBlank() -> {
                speechController.setState(SessionVisualState.EXECUTING)
                val out = deviceController.callContact(contact)
                emitAssistantMessage(threadId, out.message, sourceMode, "phone.call", out.status)
                true
            }
            intentName == "youtube_search" && json.optString("query").isNotBlank() -> {
                val query = json.optString("query").trim()
                speechController.setState(SessionVisualState.EXECUTING)
                val res = toolRegistry.execute(PlanStep("s1", "app.launch", mapOf("query" to "youtube", "action" to query)))
                emitAssistantMessage(threadId, res.summary, sourceMode, "app.launch", res.status.label)
                true
            }
            intentName == "web_search" && json.optString("query").isNotBlank() -> {
                val query = json.optString("query").trim()
                speechController.setState(SessionVisualState.EXECUTING)
                val out = deviceController.openWebSearch(query)
                emitAssistantMessage(threadId, out.message, sourceMode, "Web Search", out.status)
                true
            }
            intentName == "open_app" && appName.isNotBlank() -> {
                speechController.setState(SessionVisualState.EXECUTING)
                val res = toolRegistry.execute(PlanStep("s1", "app.launch", mapOf("query" to appName)))
                emitAssistantMessage(threadId, res.summary, sourceMode, "app.launch", res.status.label)
                true
            }
            else -> false
        }
    }

    private suspend fun runUniversalAutomation(
        threadId: String,
        appQuery: String,
        goal: String,
        sourceMode: String
    ): String {
        val currentSettings = settings.value
        val allProviders = dao.getAllProvidersOnce()
        val hasEligiblePlan = app.cascadeRouter.buildSequentialPlan(
            capability = com.example.core.CapabilityType.CHAT_BRAIN,
            providers = allProviders,
            settings = currentSettings,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) }
        ).isNotEmpty()
        if (!hasEligiblePlan) {
            val launch = deviceController.findAndLaunchApp(appQuery)
            val msg = if (launch.status == "Error") launch.message
            else "Opened $appQuery. Configure an enabled AI provider (and check Local Only / Free Models Only settings) for multi-step AI automation of \"$goal\"."
            emitAssistantMessage(threadId, msg, sourceMode, "automation.universal", launch.status, speakReply = !speechController.isLiveVoiceActive)
            return msg
        }

        val plannerSys = """
You are an Android UI Automation Agent controlling the foreground screen step-by-step across ANY installed app or browser (L1 -> L2 -> L3 -> LN).
Each element in the screen JSON can have: "i" (index), "cls" (widget class), "text", "desc" (contentDescription), "hint", "state", "id" (viewIdResourceName), "click", "longClick", "edit", "scroll", "checked", "win" ("APP"/"SYSTEM"/"IME"), "b" (bounds), and "pb" (clickable parent bounds).
Top-right profile avatars, gear/Settings icons, and menu buttons often have empty "text" — match them via "desc", "id", or "pb" coordinates!
Return ONLY ONE compact JSON object per step (no markdown fences):
- {"action":"click","index":3,"text":"Install","label":"Tapping Install..."}
- {"action":"long_press","index":4,"text":"Message","label":"Long pressing..."}
- {"action":"double_tap","index":4,"label":"Double tapping..."}
- {"action":"vision_tap","index":4,"nx":0.5,"ny":0.5,"label":"Visual tap..."}
- {"action":"type","index":2,"text":"Free Fire India","submit":true,"label":"Typing search..."}
- {"action":"toggle_verify","index":6,"text":"Dark theme","desired":true,"label":"Toggling setting..."}
- {"action":"scroll_2d","direction":"down","label":"Scrolling..."} (directions: up, down, left, right)
- {"action":"swipe","direction":"up","label":"Swiping up..."}
- {"action":"drag","x1":500,"y1":1200,"x2":500,"y2":500,"label":"Dragging..."}
- {"action":"scroll_until_found","text":"Play Protect","direction":"down","label":"Scrolling to Play Protect..."}
- {"action":"dismiss_popup","label":"Dismissing popup..."}
- {"action":"press_enter","label":"Submitting..."}
- {"action":"press_back","label":"Going back..."}
- {"action":"press_home","label":"Going home..."}
- {"action":"copy_text","label":"Copying text..."}
- {"action":"paste_text","label":"Pasting text..."}
- {"action":"screenshot","label":"Capturing screenshot..."}
- {"action":"split_screen","label":"Toggling split screen..."}
- {"action":"wait","ms":1000,"label":"Waiting for screen..."}
- {"action":"ask_user_confirm","reason":"Confirm before sending/paying/deleting","index":5,"text":"Send"}
- {"action":"need_external_tool","suggestion":"https://... or concise tool advice"}
- {"action":"done","summary":"Clear outcome summary"}
Rules:
- Use exact element index "i" from the provided screen JSON whenever available.
- Use {"action":"type","index":...,"text":"...","submit":true} for search bars.
- Use scroll_until_found for settings/menu items that may be below the fold (up to 10 swipes).
- Use toggle_verify when enabling/disabling switches or checkboxes so state transition is verified.
- If a branch hits a dead-end or shows "backtrack_after_dead_end" in PREVIOUS STEPS, use press_back or choose an alternate navigation tab.
- If autoSend=false, ALWAYS return ask_user_confirm before tapping Send, Pay, Buy, or Delete.
- Never repeat the exact same failed action more than twice; scroll/swipe, dismiss_popup, or backtrack.
""".trimIndent()

        val hasVisionPlan = app.cascadeRouter.buildSequentialPlan(
            capability = com.example.core.CapabilityType.VISION,
            providers = allProviders,
            settings = currentSettings,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) }
        ).isNotEmpty()

        val execMode = ExecutionMode.fromName(currentSettings.executionMode)
        val res = automationOrchestrator.runGoalFlow(
            appQuery = appQuery,
            goal = goal,
            autoSend = currentSettings.autoSendMessages,
            showOverlay = currentSettings.floatingOverlayEnabled,
            executionMode = execMode,
            maxSteps = com.example.core.AppAutomationOrchestrator.DEFAULT_MAX_STEPS,
            planVisionAction = if (!hasVisionPlan) null else { effGoal, annotatedB64, screenJson, history ->
                val visionPrompt = buildString {
                    append("GOAL: ").append(effGoal).append("\n")
                    append("Accessibility tree is sparse (likely WebView/Canvas/icon UI). Numbered cyan boxes [index] are drawn on the screenshot.\n")
                    if (history.isNotEmpty()) {
                        append("PREVIOUS STEPS:\n").append(history.takeLast(6).joinToString("\n")).append("\n")
                    }
                    append("SPARSE ELEMENTS:\n").append(screenJson.take(2500))
                }
                val visionCascade = app.cascadeRouter.executeSequential(
                    capability = com.example.core.CapabilityType.VISION,
                    providers = allProviders,
                    settings = currentSettings,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) }
                ) { target ->
                    val stepRes = aiClient.chat(
                        provider = target.provider,
                        apiKey = target.apiKey,
                        systemPrompt = plannerSys,
                        history = listOf(ChatMessageEntity("agent_v", "agent_v", "user", visionPrompt)),
                        routerMode = RouterMode.FAST,
                        freeModelsOnly = currentSettings.freeModelsOnly,
                        localOnly = currentSettings.localOnly,
                        maxTokensOverride = 512,
                        temperatureOverride = 0.1,
                        imageBase64 = annotatedB64,
                        imageMimeType = "image/jpeg",
                        includeFormatInstruction = false
                    )
                    val parsed = if (stepRes.ok) aiClient.parseFirstJsonObject(stepRes.text) else null
                    if (parsed != null) com.example.core.StepOutcome(ok = true, value = parsed)
                    else com.example.core.StepOutcome(ok = false, httpCode = stepRes.httpStatus, errorMessage = stepRes.error)
                }
                visionCascade.value
            }
        ) { effGoal, screenJson, history ->
            val userPrompt = buildString {
                append("GOAL: ").append(effGoal).append("\n")
                if (history.isNotEmpty()) {
                    append("PREVIOUS STEPS:\n").append(history.takeLast(8).joinToString("\n")).append("\n")
                }
                append("CURRENT SCREEN JSON:\n").append(screenJson.take(5500))
            }
            val cascade = app.cascadeRouter.executeSequential(
                capability = com.example.core.CapabilityType.CHAT_BRAIN,
                providers = allProviders,
                settings = currentSettings,
                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
                preferredModelOverride = currentSettings.chatModelId.takeIf { it.isNotBlank() }
            ) { target ->
                val stepRes = aiClient.chat(
                    provider = target.provider,
                    apiKey = target.apiKey,
                    systemPrompt = plannerSys,
                    history = listOf(ChatMessageEntity("agent", "agent", "user", userPrompt)),
                    routerMode = RouterMode.FAST,
                    freeModelsOnly = currentSettings.freeModelsOnly,
                    localOnly = currentSettings.localOnly,
                    maxTokensOverride = 512,
                    temperatureOverride = 0.1,
                    includeFormatInstruction = false
                )
                val parsed = if (stepRes.ok) aiClient.parseFirstJsonObject(stepRes.text) else null
                if (parsed != null) {
                    com.example.core.StepOutcome(ok = true, value = parsed)
                } else {
                    com.example.core.StepOutcome(
                        ok = false,
                        httpCode = stepRes.httpStatus,
                        retryAfterSeconds = stepRes.retryAfterSeconds,
                        errorMessage = stepRes.error.ifBlank { "Invalid JSON step" }
                    )
                }
            }
            cascade.value
        }

        emitAssistantMessage(threadId, res.summary, sourceMode, "automation.universal", res.status, speakReply = !speechController.isLiveVoiceActive)
        return res.summary
    }

    /**
     * Real multimodal Vision Q&A that stays on VisionScreen while persisting the turn to the shared thread.
     * NEVER injects fake camera metadata strings.
     */
    fun askVisionQuestion(
        question: String,
        imageBytes: ByteArray?,
        onResult: (ok: Boolean, answer: String) -> Unit
    ) {
        val cleanQuestion = question.trim().ifEmpty { "What is in front of the camera and what is it used for?" }
        viewModelScope.launch(crashGuard) {
            try {
                if (imageBytes == null || imageBytes.isEmpty()) {
                    onResult(false, "Could not capture a camera frame. Hold steady and try again.")
                    return@launch
                }

                val currentSettings = settings.value
                val allProviders = dao.getAllProvidersOnce()
                val visionPlan = app.cascadeRouter.buildSequentialPlan(
                    capability = com.example.core.CapabilityType.VISION,
                    providers = allProviders,
                    settings = currentSettings,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) }
                )
                if (visionPlan.isEmpty()) {
                    val reason = when {
                        allProviders.none { it.isEnabled } -> "No enabled AI provider configured. Add one in Settings → AI Providers."
                        currentSettings.localOnly -> "Local Only mode is ON, so external Vision API calls are blocked. Turn off Local Only to analyze camera frames."
                        else -> "No enabled Vision-compatible provider/model available."
                    }
                    _preservedRequest.value = PreservedPendingRequest(
                        userText = cleanQuestion,
                        sourceMode = "VISION",
                        visionImageBytes = imageBytes,
                        failureReason = reason
                    )
                    onResult(false, reason)
                    return@launch
                }

                val imageBase64 = Base64.encodeToString(imageBytes, Base64.NO_WRAP)

                val activeId = ensureActiveThread()
                val now = System.currentTimeMillis()
                val existingThread = dao.getAllThreadsOnce().firstOrNull { it.id == activeId }
                dao.upsertThread(
                    ChatThreadEntity(
                        id = activeId,
                        title = existingThread?.title?.takeIf { it.isNotBlank() && it != "New Conversation" }
                            ?: "Vision: ${cleanQuestion.take(28)}",
                        lastMessagePreview = cleanQuestion.take(72),
                        createdAt = existingThread?.createdAt ?: now,
                        updatedAt = now
                    )
                )
                val userMsg = ChatMessageEntity(
                    id = UUID.randomUUID().toString(),
                    threadId = activeId,
                    role = "user",
                    content = cleanQuestion,
                    sourceMode = "VISION",
                    attachmentLabel = "Camera Frame (JPEG)",
                    timestamp = now
                )
                dao.insertMessage(userMsg)

                val visionSystemPrompt = "Look at the attached camera image. First answer in 2–3 short, simple sentences in the user's language (Hindi/Hinglish/English): clearly state what the object/scene is and what it is used for. Do not describe camera metadata or say 'unknown' unless the image is completely blank. Only give a long detailed explanation if the user explicitly asks for details."

                speechController.setState(SessionVisualState.THINKING)
                val cascade = app.cascadeRouter.executeSequential(
                    capability = com.example.core.CapabilityType.VISION,
                    providers = allProviders,
                    settings = currentSettings,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
                    preferredModelOverride = currentSettings.chatModelId.takeIf { !currentSettings.autoRoutingEnabled && it.isNotBlank() }
                ) { target ->
                    val res = aiClient.chat(
                        provider = target.provider,
                        apiKey = target.apiKey,
                        systemPrompt = visionSystemPrompt,
                        history = listOf(userMsg),
                        routerMode = RouterMode.fromName(currentSettings.routerMode),
                        freeModelsOnly = currentSettings.freeModelsOnly,
                        localOnly = currentSettings.localOnly,
                        imageBase64 = imageBase64,
                        imageMimeType = "image/jpeg"
                    )
                    if (res.ok) {
                        com.example.core.StepOutcome(ok = true, value = res)
                    } else {
                        com.example.core.StepOutcome(
                            ok = false,
                            httpCode = res.httpStatus,
                            retryAfterSeconds = res.retryAfterSeconds,
                            errorMessage = res.error,
                            nonRecoverablePolicyBlock = res.error.contains("Local Only", ignoreCase = true)
                        )
                    }
                }

                val chosen = cascade.winningProvider
                val result = cascade.value
                if (cascade.ok && chosen != null && result != null) {
                    _preservedRequest.value = null
                    val winnerKey = if (chosen.keyAlias.isNotBlank()) vault.readSecret(chosen.keyAlias) else null
                    emitAssistantMessage(
                        threadId = activeId,
                        content = result.text,
                        sourceMode = "VISION",
                        toolName = "${chosen.vendor} Vision • ${cascade.winningModelId}",
                        status = if (result.wasTruncated) "Truncated" else "Completed",
                        speakReply = currentSettings.voiceAssistantEnabled && currentSettings.autoSpeak,
                        activeProvider = chosen,
                        apiKey = winnerKey
                    )
                    onResult(true, result.text)
                } else {
                    val safeError = com.example.core.SecretRedactor.redactSecrets(cascade.summaryError)
                    _preservedRequest.value = PreservedPendingRequest(
                        userText = cleanQuestion,
                        sourceMode = "VISION",
                        visionImageBytes = imageBytes,
                        threadId = activeId,
                        failureReason = safeError,
                        attemptsSummary = cascade.attempts.joinToString(" → ") { "${it.providerName}:${it.modelId}" }
                    )
                    speechController.setState(SessionVisualState.ERROR, safeError)
                    emitAssistantMessage(
                        threadId = activeId,
                        content = "Vision error: $safeError",
                        sourceMode = "VISION",
                        toolName = "Vision Cascade",
                        status = "Error",
                        speakReply = false
                    )
                    onResult(false, safeError)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val msg = com.example.core.SecretRedactor.redactSecrets(e.localizedMessage ?: "Vision analysis failed.")
                _preservedRequest.value = PreservedPendingRequest(
                    userText = cleanQuestion,
                    sourceMode = "VISION",
                    visionImageBytes = imageBytes,
                    failureReason = msg
                )
                speechController.setState(SessionVisualState.ERROR, msg)
                onResult(false, msg)
            }
        }
    }

    private suspend fun findKnowledgeCitation(query: String): Pair<String, String>? {
        val docs = dao.getAllKnowledgeDocsOnce()
        if (docs.isEmpty()) return null
        val terms = query.lowercase().split(Regex("\\W+")).filter { it.length >= 4 }.toSet()
        if (terms.isEmpty()) return null
        for (doc in docs) {
            val lower = doc.content.lowercase()
            val matched = terms.firstOrNull { lower.contains(it) }
            if (matched != null) {
                val idx = lower.indexOf(matched)
                val start = (idx - 80).coerceAtLeast(0)
                val end = (idx + 200).coerceAtMost(doc.content.length)
                return doc.title to doc.content.substring(start, end).trim()
            }
        }
        return null
    }

    private suspend fun emitAssistantMessage(
        threadId: String,
        content: String,
        sourceMode: String,
        toolName: String? = null,
        status: String? = null,
        citation: String? = null,
        speakReply: Boolean = true,
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null
    ) {
        val existingThread = dao.getAllThreadsOnce().firstOrNull { it.id == threadId }
        val now = System.currentTimeMillis()
        dao.insertMessage(
            ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                threadId = threadId,
                role = "assistant",
                content = content,
                sourceMode = sourceMode,
                toolName = toolName,
                executionStatus = status,
                citation = citation,
                timestamp = now
            )
        )
        speechController.appendConversationTurn("assistant", content)
        dao.upsertThread(
            ChatThreadEntity(
                id = threadId,
                title = existingThread?.title ?: "Conversation",
                lastMessagePreview = content.take(72),
                createdAt = existingThread?.createdAt ?: now,
                updatedAt = now
            )
        )

        val s = settings.value
        val isNativeLiveSelected = com.example.core.voice.VoicePipelineMode.fromName(s.voicePipelineMode) ==
            com.example.core.voice.VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH
        val skipRestTts = speechController.isLiveVoiceActive ||
            (speechController.isUserVoiceSessionActive.value && isNativeLiveSelected)
        if (speakReply && !skipRestTts && s.voiceAssistantEnabled && (s.autoSpeak || sourceMode == "VOICE")) {
            val allProviders = dao.getAllProvidersOnce()
            var ttsResolved = resolveLockedSlot(
                s.ttsSlot,
                com.example.core.voice.VoiceSlotType.TTS,
                allProviders
            )
            if (ttsResolved == null && !s.ttsSlot.isConfigured) {
                val eligible = allProviders.filter {
                    it.isEnabled && it.keyAlias.isNotBlank() && !vault.readSecret(it.keyAlias).isNullOrBlank()
                }
                val resolvedSlot = com.example.core.voice.VoiceSlotAutoResolver.pickBestSlotFromProviders(
                    slotType = com.example.core.voice.VoiceSlotType.TTS,
                    candidates = eligible,
                    preferredVoiceId = s.selectedVoiceId,
                    discoveredModelsLookup = { p ->
                        SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id)
                    }
                )
                if (resolvedSlot != null) {
                    settingsStore.update { curr -> curr.copy(ttsSlot = resolvedSlot) }
                    ttsResolved = resolveLockedSlot(resolvedSlot, com.example.core.voice.VoiceSlotType.TTS, allProviders)
                }
            }
            if (ttsResolved != null) {
                speechController.speak(
                    text = content,
                    voiceId = s.selectedVoiceId,
                    rate = s.speechRate,
                    activeProvider = ttsResolved.provider.copy(modelId = ttsResolved.modelId),
                    apiKey = ttsResolved.apiKey
                )
            } else if (sourceMode == "VOICE") {
                speechController.latchVoiceError(
                    com.example.core.voice.VoiceError.SlotNotConfigured(
                        com.example.core.voice.VoiceSlotType.TTS.displayTitle
                    )
                )
            } else if (speechController.state.value != SessionVisualState.ERROR) {
                speechController.setState(SessionVisualState.IDLE)
            }
        } else if (speechController.state.value != SessionVisualState.ERROR) {
            speechController.setState(SessionVisualState.IDLE)
        }
    }
}
