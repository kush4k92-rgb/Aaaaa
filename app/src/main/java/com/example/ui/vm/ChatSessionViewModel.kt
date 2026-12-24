package com.example.ui.vm

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.data.prefs.SpeechLanguage
import com.example.service.BackupWorker
import com.example.ui.PendingAttachment
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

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
    val speechController = app.speechController
    private val aiClient = app.aiClient
    private val toolRegistry = app.toolRegistry

    val settings: StateFlow<JarvisSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, JarvisSettings())

    val threads: StateFlow<List<ChatThreadEntity>> = dao.observeThreads()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeMessages: StateFlow<List<ChatMessageEntity>> = settings
        .map { it.activeThreadId }
        .flatMapLatest { tid -> dao.observeMessages(tid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val sessionState: StateFlow<SessionVisualState> = speechController.state
    val audioLevel: StateFlow<Float> = speechController.audioLevel
    val partialTranscript: StateFlow<String> = speechController.partialTranscript
    val isMuted: StateFlow<Boolean> = speechController.isMuted
    val isSpeakerOn: StateFlow<Boolean> = speechController.isSpeakerOn
    val pendingLaunch: StateFlow<PendingLaunchAction?> = deviceController.pendingLaunch

    private val _pendingAttachment = MutableStateFlow<PendingAttachment?>(null)
    val pendingAttachment: StateFlow<PendingAttachment?> = _pendingAttachment.asStateFlow()

    private val _streamingPreview = MutableStateFlow("")
    val streamingPreview: StateFlow<String> = _streamingPreview.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private var activeGenerationJob: Job? = null

    init {
        viewModelScope.launch {
            dao.insertSkillsIgnore(com.example.core.ToolRegistry.builtInSkills)
            ensureActiveThread()
        }
    }

    private suspend fun ensureActiveThread() {
        val currentId = settings.value.activeThreadId.ifBlank { "default_thread" }
        val existing = dao.getAllThreadsOnce()
        if (existing.none { it.id == currentId }) {
            dao.upsertThread(ChatThreadEntity(id = currentId, title = "New Conversation"))
        }
    }

    fun showBanner(msg: String) { _bannerMessage.value = msg }
    fun clearBanner() { _bannerMessage.value = null }
    fun setPendingAttachment(att: PendingAttachment?) { _pendingAttachment.value = att }

    fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "Attachment"

    fun startNewChat() {
        viewModelScope.launch {
            val newId = "thread_${UUID.randomUUID().toString().take(8)}"
            dao.upsertThread(ChatThreadEntity(id = newId, title = "New Conversation"))
            settingsStore.update { it.copy(activeThreadId = newId) }
        }
    }

    fun selectThread(threadId: String) {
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
        when (speechController.state.value) {
            SessionVisualState.LISTENING -> speechController.stopListening()
            SessionVisualState.SPEAKING,
            SessionVisualState.THINKING,
            SessionVisualState.EXECUTING -> interruptAll()
            else -> {
                val langTag = SpeechLanguage.fromName(settings.value.speechLanguage).localeTag
                speechController.startListening(langTag, useForegroundService = true) { transcript ->
                    submitUserInput(transcript, sourceMode = "VOICE")
                }
            }
        }
    }

    fun interruptAll() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        _streamingPreview.value = ""
        speechController.interrupt()
    }

    fun continuePendingLaunch() {
        val pending = deviceController.pendingLaunch.value ?: return
        val outcome = deviceController.launchAppByPackage(pending.packageName, pending.label)
        showBanner(outcome.message)
    }

    fun dismissPendingLaunch() = deviceController.clearPendingLaunch()

    fun submitUserInput(rawText: String, sourceMode: String = "TEXT", visionContext: String? = null) {
        val text = rawText.trim()
        if (text.isEmpty() && _pendingAttachment.value == null) return

        val attachment = _pendingAttachment.value
        _pendingAttachment.value = null

        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            ensureActiveThread()
            val threadId = settings.value.activeThreadId
            val userContent = buildString {
                if (!visionContext.isNullOrBlank()) append("[Vision Frame Context: ").append(visionContext).append("]\n")
                append(text.ifEmpty { "Attached: ${attachment?.label}" })
            }

            dao.insertMessage(
                ChatMessageEntity(
                    id = UUID.randomUUID().toString(),
                    threadId = threadId,
                    role = "user",
                    content = userContent,
                    sourceMode = sourceMode,
                    attachmentLabel = attachment?.label,
                    attachmentUri = attachment?.uri
                )
            )
            dao.upsertThread(
                ChatThreadEntity(
                    id = threadId,
                    title = text.take(36).ifBlank { attachment?.label ?: "New Conversation" },
                    lastMessagePreview = text.take(64),
                    updatedAt = System.currentTimeMillis()
                )
            )

            speechController.setState(SessionVisualState.UNDERSTANDING)
            val intent = MultilingualNlu.parse(text)
            val activeSkillIds = dao.getAllSkillsOnce().filter { it.isEnabled }.map { it.id }.toSet()

            when (intent) {
                is NluIntent.Interrupt -> {
                    interruptAll()
                    emitAssistantMessage(threadId, "Paused and interrupted. Ready when you are.", sourceMode, "task.cancel", "Completed", speakReply = false)
                }
                is NluIntent.NegatedAction -> {
                    emitAssistantMessage(threadId, "Understood — no action taken. ${intent.reason}", sourceMode, "Multilingual NLU", "Blocked")
                }
                is NluIntent.SelectReferent -> {
                    if ("app_launcher" in activeSkillIds) {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val res = toolRegistry.execute(PlanStep("s1", "app.launch", mapOf("query" to intent.resolvedItem)))
                        emitAssistantMessage(threadId, res.summary, sourceMode, "app.launch", res.status.label)
                    }
                }
                is NluIntent.OpenApp -> {
                    if ("app_launcher" !in activeSkillIds) {
                        emitAssistantMessage(threadId, "App Launcher skill is disabled in Settings > Intelligence & Mind.", sourceMode, "app.launch", "Blocked")
                    } else {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val res = toolRegistry.execute(PlanStep("s1", "app.launch", mapOf("query" to intent.appQuery)))
                        emitAssistantMessage(threadId, res.summary, sourceMode, "app.launch", res.status.label)
                    }
                }
                is NluIntent.ToggleTorch -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val res = toolRegistry.execute(PlanStep("s1", "device.torch", mapOf("enabled" to intent.enable.toString())))
                    emitAssistantMessage(threadId, res.summary, sourceMode, "device.torch", res.status.label)
                }
                is NluIntent.AdjustVolume -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val action = when (intent.direction) {
                        VolumeDirection.UP -> "up"
                        VolumeDirection.DOWN -> "down"
                        VolumeDirection.MUTE -> "mute"
                    }
                    val res = toolRegistry.execute(PlanStep("s1", "device.volume", mapOf("action" to action)))
                    emitAssistantMessage(threadId, res.summary, sourceMode, "device.volume", res.status.label)
                }
                is NluIntent.OpenSystemSetting -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val res = toolRegistry.execute(PlanStep("s1", "device.settings_panel", mapOf("target" to intent.target)))
                    emitAssistantMessage(threadId, res.summary, sourceMode, "device.settings_panel", res.status.label)
                }
                is NluIntent.CreateTask -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = intent.title))
                    emitAssistantMessage(threadId, "Task added: \"${intent.title}\". Your Active Tasks progress ring is updated.", sourceMode, "Task Manager", "Completed")
                }
                is NluIntent.MathQuery -> {
                    val res = toolRegistry.execute(PlanStep("s1", "math.evaluate", mapOf("expression" to intent.expression)))
                    if (res.ok) emitAssistantMessage(threadId, res.summary, sourceMode, "math.evaluate", res.status.label)
                    else routeToAiProvider(threadId, userContent, sourceMode)
                }
                is NluIntent.WebSearch -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val outcome = deviceController.openWebSearch(intent.query)
                    emitAssistantMessage(threadId, outcome.message, sourceMode, "Web Search", outcome.status)
                }
                is NluIntent.QuotedOrTranslation,
                is NluIntent.QuestionOnly,
                is NluIntent.Conversation -> routeToAiProvider(threadId, userContent, sourceMode)
            }
            if (settings.value.autoBackupEnabled) {
                BackupWorker.enqueueCoalescedBackup(app)
            }
        }
    }

    private suspend fun routeToAiProvider(threadId: String, userQuery: String, sourceMode: String) {
        val currentSettings = settings.value
        val allProviders = dao.getAllProvidersOnce()
        val chosen = allProviders.firstOrNull { it.isDefault } ?: allProviders.firstOrNull()
        val citationHit = findKnowledgeCitation(userQuery)

        if (currentSettings.localOnly && chosen != null) {
            val policyErr = aiClient.validateRoutingPolicy(chosen, currentSettings.freeModelsOnly, localOnly = true)
            if (policyErr != null) {
                speechController.setState(SessionVisualState.IDLE)
                val msg = buildString {
                    append(policyErr)
                    if (citationHit != null) append("\n\nLocal Knowledge Hit [${citationHit.first}]:\n").append(citationHit.second)
                }
                emitAssistantMessage(threadId, msg, sourceMode, "Local Policy", "Blocked", citationHit?.first, speakReply = false)
                return
            }
        }

        if (chosen == null) {
            speechController.setState(SessionVisualState.IDLE)
            val fallbackMsg = buildString {
                append("No AI provider configured yet. JARVIS 2.0 uses ONLY your own API keys (encrypted in Android Keystore) — no embedded developer keys.\n\n")
                append("Open Settings → AI Providers to add Gemini, OpenAI, Claude, Grok, DeepSeek, OpenRouter, or a Custom API endpoint.")
                if (citationHit != null) append("\n\nLocal Knowledge Hit [${citationHit.first}]:\n").append(citationHit.second)
            }
            emitAssistantMessage(
                threadId, fallbackMsg, sourceMode,
                if (citationHit != null) "Knowledge Citation" else "Provider Router",
                if (citationHit != null) "Completed" else "Error",
                citationHit?.first, speakReply = false
            )
            return
        }

        val apiKey = if (chosen.keyAlias.isNotBlank()) vault.readSecret(chosen.keyAlias) else null
        val memoriesText = dao.getAllMemoriesOnce().take(12).joinToString("\n") { "- ${it.label}: ${it.value}" }
        val systemPrompt = buildString {
            append("You are JARVIS 2.0, a concise, accurate, multilingual personal assistant (English, Hindi, Hinglish, Bhojpuri). Never invent device execution results.\n")
            if (currentSettings.customInstructions.isNotBlank()) append("User instructions: ").append(currentSettings.customInstructions).append("\n")
            if (memoriesText.isNotBlank()) append("Saved memory:\n").append(memoriesText).append("\n")
            if (citationHit != null) append("Relevant local knowledge from [${citationHit.first}]:\n").append(citationHit.second).append("\n")
        }

        speechController.setState(SessionVisualState.THINKING)
        _streamingPreview.value = ""
        val history = dao.getAllMessagesOnce().filter { it.threadId == threadId }
        val result = aiClient.chat(
            provider = chosen,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            history = history,
            routerMode = RouterMode.fromName(currentSettings.routerMode),
            freeModelsOnly = currentSettings.freeModelsOnly,
            localOnly = currentSettings.localOnly,
            onPartialChunk = { partial -> _streamingPreview.value = partial }
        )
        _streamingPreview.value = ""

        if (result.ok) {
            emitAssistantMessage(
                threadId, result.text, sourceMode,
                "${chosen.vendor} • ${result.modelUsed}", "Completed",
                citationHit?.first, activeProvider = chosen, apiKey = apiKey
            )
        } else {
            val content = buildString {
                append("Provider error (${chosen.name}): ${result.error}")
                if (result.partialText.isNotBlank()) append("\n\nPreserved partial output:\n").append(result.partialText)
            }
            speechController.setState(SessionVisualState.ERROR, result.error)
            emitAssistantMessage(threadId, content, sourceMode, chosen.vendor, "Error", speakReply = false)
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
        activeProvider: com.example.data.db.ProviderProfileEntity? = null,
        apiKey: String? = null
    ) {
        dao.insertMessage(
            ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                threadId = threadId,
                role = "assistant",
                content = content,
                sourceMode = sourceMode,
                toolName = toolName,
                executionStatus = status,
                citation = citation
            )
        )
        dao.upsertThread(
            ChatThreadEntity(
                id = threadId,
                title = dao.getAllThreadsOnce().firstOrNull { it.id == threadId }?.title ?: "Conversation",
                lastMessagePreview = content.take(72),
                updatedAt = System.currentTimeMillis()
            )
        )

        val s = settings.value
        if (speakReply && s.voiceAssistantEnabled && (s.autoSpeak || sourceMode == "VOICE")) {
            speechController.speak(
                text = content.take(500),
                voiceId = s.selectedVoiceId,
                rate = s.speechRate,
                pitch = s.speechPitch,
                languageTag = SpeechLanguage.fromName(s.speechLanguage).localeTag,
                activeProvider = activeProvider,
                apiKey = apiKey
            )
        } else if (speechController.state.value != SessionVisualState.ERROR) {
            speechController.setState(SessionVisualState.IDLE)
        }
    }
}
