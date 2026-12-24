package com.example.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.JarvisApp
import com.example.core.AiProviderClient
import com.example.core.BackupSummary
import com.example.core.LaunchableApp
import com.example.core.ModelDiscoveryResult
import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.StagedImport
import com.example.core.ToolRegistry
import com.example.core.VoiceOption
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.KnowledgeDocEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.db.SkillEntity
import com.example.data.db.StudioArtifactEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.data.prefs.SpeechLanguage
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.DecimalFormat
import java.util.UUID

data class PendingAttachment(
    val label: String,
    val uri: String,
    val mimeType: String
)

class JarvisViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JarvisApp
    private val dao = app.dao
    private val vault = app.vault
    private val settingsStore = app.settingsStore
    private val deviceController = app.deviceController
    val speechController = app.speechController
    private val aiClient = app.aiClient
    private val backupManager = app.backupManager

    val settings: StateFlow<JarvisSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, JarvisSettings())

    val threads: StateFlow<List<ChatThreadEntity>> = dao.observeThreads()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val activeMessages: StateFlow<List<ChatMessageEntity>> = settings
        .map { it.activeThreadId }
        .flatMapLatest { tid -> dao.observeMessages(tid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val projects: StateFlow<List<ProjectEntity>> = dao.observeProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tasks: StateFlow<List<TaskEntity>> = dao.observeTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val providers: StateFlow<List<ProviderProfileEntity>> = dao.observeProviders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryItemEntity>> = dao.observeMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val skills: StateFlow<List<SkillEntity>> = dao.observeSkills()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val knowledgeDocs: StateFlow<List<KnowledgeDocEntity>> = dao.observeKnowledgeDocs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studioArtifacts: StateFlow<List<StudioArtifactEntity>> = dao.observeStudioArtifacts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val sessionState: StateFlow<SessionVisualState> = speechController.state
    val audioLevel: StateFlow<Float> = speechController.audioLevel
    val partialTranscript: StateFlow<String> = speechController.partialTranscript
    val availableVoices: StateFlow<List<VoiceOption>> = speechController.availableVoices
    val ttsReady: StateFlow<Boolean> = speechController.ttsReady

    private val _installedApps = MutableStateFlow<List<LaunchableApp>>(emptyList())
    val installedApps: StateFlow<List<LaunchableApp>> = _installedApps.asStateFlow()

    private val _torchEnabled = MutableStateFlow(false)
    val torchEnabled: StateFlow<Boolean> = _torchEnabled.asStateFlow()

    private val _mediaVolume = MutableStateFlow(deviceController.getMediaVolumePercent())
    val mediaVolume: StateFlow<Int> = _mediaVolume.asStateFlow()

    private val _pendingAttachment = MutableStateFlow<PendingAttachment?>(null)
    val pendingAttachment: StateFlow<PendingAttachment?> = _pendingAttachment.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _backupSummary = MutableStateFlow<BackupSummary?>(null)
    val backupSummary: StateFlow<BackupSummary?> = _backupSummary.asStateFlow()

    private val _stagedImport = MutableStateFlow<StagedImport?>(null)
    val stagedImport: StateFlow<StagedImport?> = _stagedImport.asStateFlow()

    init {
        viewModelScope.launch {
            dao.insertSkillsIgnore(ToolRegistry.builtInSkills)
            ensureActiveThread()
            refreshInstalledApps()
            refreshBackupSummary()
        }
    }

    private suspend fun ensureActiveThread() {
        val currentId = settings.value.activeThreadId.ifBlank { "default_thread" }
        val existing = dao.getAllThreadsOnce()
        if (existing.none { it.id == currentId }) {
            dao.upsertThread(ChatThreadEntity(id = currentId, title = "New Conversation"))
        }
    }

    fun showBanner(msg: String) {
        _bannerMessage.value = msg
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun setPendingAttachment(attachment: PendingAttachment?) {
        _pendingAttachment.value = attachment
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "Attachment"
    }

    // ---- Shared Execution Pipeline (Text, Voice, Vision) ----

    fun startNewChat() {
        viewModelScope.launch {
            val newId = "thread_${UUID.randomUUID().toString().take(8)}"
            dao.upsertThread(ChatThreadEntity(id = newId, title = "New Conversation"))
            settingsStore.update { it.copy(activeThreadId = newId) }
        }
    }

    fun selectThread(threadId: String) {
        viewModelScope.launch {
            settingsStore.update { it.copy(activeThreadId = threadId) }
        }
    }

    fun deleteThread(threadId: String) {
        viewModelScope.launch {
            dao.deleteThread(threadId)
            val remaining = dao.getAllThreadsOnce()
            if (settings.value.activeThreadId == threadId) {
                if (remaining.isNotEmpty()) {
                    settingsStore.update { it.copy(activeThreadId = remaining.first().id) }
                } else {
                    startNewChat()
                }
            }
        }
    }

    fun toggleReactorVoice(hasMicPermission: Boolean, onRequestMic: () -> Unit) {
        if (!hasMicPermission) {
            onRequestMic()
            return
        }
        val current = speechController.state.value
        when (current) {
            SessionVisualState.LISTENING -> speechController.stopListening()
            SessionVisualState.SPEAKING -> speechController.interrupt()
            SessionVisualState.THINKING, SessionVisualState.EXECUTING -> speechController.interrupt()
            else -> {
                val langTag = SpeechLanguage.fromName(settings.value.speechLanguage).localeTag
                speechController.startListening(langTag) { transcript ->
                    submitUserInput(transcript, sourceMode = "VOICE")
                }
            }
        }
    }

    fun submitUserInput(rawText: String, sourceMode: String = "TEXT", visionContext: String? = null) {
        val text = rawText.trim()
        if (text.isEmpty() && _pendingAttachment.value == null) return

        val attachment = _pendingAttachment.value
        _pendingAttachment.value = null

        viewModelScope.launch {
            ensureActiveThread()
            val threadId = settings.value.activeThreadId
            val userContent = buildString {
                if (!visionContext.isNullOrBlank()) {
                    append("[Vision Frame Context: ").append(visionContext).append("]\n")
                }
                append(text.ifEmpty { "Attached: ${attachment?.label}" })
            }

            val userMsg = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                threadId = threadId,
                role = "user",
                content = userContent,
                sourceMode = sourceMode,
                attachmentLabel = attachment?.label,
                attachmentUri = attachment?.uri
            )
            dao.insertMessage(userMsg)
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
                    speechController.interrupt()
                    emitAssistantMessage(
                        threadId = threadId,
                        content = "Paused and interrupted. Ready when you are.",
                        sourceMode = sourceMode,
                        toolName = "Multilingual NLU",
                        status = "Completed",
                        speakReply = false
                    )
                }

                is NluIntent.NegatedAction -> {
                    emitAssistantMessage(
                        threadId = threadId,
                        content = "Understood — no action taken. ${intent.reason}",
                        sourceMode = sourceMode,
                        toolName = "Multilingual NLU",
                        status = "Blocked"
                    )
                }

                is NluIntent.OpenApp -> {
                    if ("app_launcher" !in activeSkillIds) {
                        emitAssistantMessage(threadId, "App Launcher skill is disabled in Settings > Intelligence & Mind.", sourceMode, "App Launcher", "Blocked")
                    } else {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val outcome = deviceController.findAndLaunchApp(intent.appQuery)
                        emitAssistantMessage(threadId, outcome.message, sourceMode, "App Launcher", outcome.status)
                    }
                }

                is NluIntent.ToggleTorch -> {
                    if ("phone_controls" !in activeSkillIds) {
                        emitAssistantMessage(threadId, "Phone Controls skill is disabled.", sourceMode, "Phone Controls", "Blocked")
                    } else {
                        speechController.setState(SessionVisualState.EXECUTING)
                        val outcome = deviceController.setTorch(intent.enable)
                        if (outcome.status == "Completed") _torchEnabled.value = intent.enable
                        emitAssistantMessage(threadId, outcome.message, sourceMode, "Phone Controls", outcome.status)
                    }
                }

                is NluIntent.AdjustVolume -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val outcome = deviceController.adjustVolume(intent.direction)
                    _mediaVolume.value = deviceController.getMediaVolumePercent()
                    emitAssistantMessage(threadId, outcome.message, sourceMode, "Phone Controls", outcome.status)
                }

                is NluIntent.OpenSystemSetting -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val outcome = deviceController.openSystemSettings(intent.target)
                    emitAssistantMessage(threadId, outcome.message, sourceMode, "Phone Controls", outcome.status)
                }

                is NluIntent.CreateTask -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val task = TaskEntity(id = UUID.randomUUID().toString(), title = intent.title)
                    dao.upsertTask(task)
                    emitAssistantMessage(threadId, "Task added: \"${intent.title}\". Your Active Tasks progress ring is updated.", sourceMode, "Task Manager", "Completed")
                }

                is NluIntent.MathQuery -> {
                    val value = MultilingualNlu.evaluateMath(intent.expression)
                    if (value != null) {
                        val formatted = DecimalFormat("#.######").format(value)
                        emitAssistantMessage(threadId, "${intent.expression.trim()} = $formatted", sourceMode, "Math Evaluator", "Completed")
                    } else {
                        routeToAiProvider(threadId, userContent, sourceMode, "Math expression could not be parsed locally.")
                    }
                }

                is NluIntent.WebSearch -> {
                    speechController.setState(SessionVisualState.EXECUTING)
                    val outcome = deviceController.openWebSearch(intent.query)
                    emitAssistantMessage(threadId, outcome.message, sourceMode, "Web Search", outcome.status)
                }

                is NluIntent.QuotedOrTranslation, is NluIntent.Conversation -> {
                    routeToAiProvider(threadId, userContent, sourceMode)
                }
            }
        }
    }

    private suspend fun routeToAiProvider(
        threadId: String,
        userQuery: String,
        sourceMode: String,
        note: String? = null
    ) {
        val currentSettings = settings.value
        val allProviders = dao.getAllProvidersOnce()
        val chosen = allProviders.firstOrNull { it.isDefault } ?: allProviders.firstOrNull()

        // Search local knowledge base for citations
        val citationHit = findKnowledgeCitation(userQuery)

        if (chosen == null) {
            speechController.setState(SessionVisualState.IDLE)
            val fallbackMsg = buildString {
                if (note != null) append(note).append("\n\n")
                append("No AI provider configured yet. JARVIS 2.0 uses ONLY your own API keys (encrypted in Android Keystore) — no embedded developer keys.\n\n")
                append("Open Settings → AI Providers to add Gemini, OpenAI, Claude, Grok, DeepSeek, OpenRouter, or a Custom API endpoint.")
                if (citationHit != null) {
                    append("\n\nLocal Knowledge Hit [${citationHit.first}]:\n").append(citationHit.second)
                }
            }
            emitAssistantMessage(
                threadId = threadId,
                content = fallbackMsg,
                sourceMode = sourceMode,
                toolName = if (citationHit != null) "Knowledge Citation" else "Provider Router",
                status = if (citationHit != null) "Completed" else "Error",
                citation = citationHit?.first,
                speakReply = false
            )
            return
        }

        val apiKey = if (chosen.keyAlias.isNotBlank()) vault.readSecret(chosen.keyAlias) else null
        val memoriesText = dao.getAllMemoriesOnce().take(12).joinToString("\n") { "- ${it.label}: ${it.value}" }
        val systemPrompt = buildString {
            append("You are JARVIS 2.0, a concise, accurate, multilingual personal assistant (English, Hindi, Hinglish, Bhojpuri). Never invent device execution results.\n")
            if (currentSettings.customInstructions.isNotBlank()) {
                append("User instructions: ").append(currentSettings.customInstructions).append("\n")
            }
            if (memoriesText.isNotBlank()) {
                append("Saved memory:\n").append(memoriesText).append("\n")
            }
            if (citationHit != null) {
                append("Relevant local knowledge from [${citationHit.first}]:\n").append(citationHit.second).append("\n")
            }
        }

        speechController.setState(SessionVisualState.THINKING)
        val history = dao.getAllMessagesOnce().filter { it.threadId == threadId }
        val result = aiClient.chat(
            provider = chosen,
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            history = history,
            routerMode = RouterMode.fromName(currentSettings.routerMode),
            freeModelsOnly = currentSettings.freeModelsOnly
        )

        if (result.ok) {
            emitAssistantMessage(
                threadId = threadId,
                content = result.text,
                sourceMode = sourceMode,
                toolName = "${chosen.vendor} • ${result.modelUsed}",
                status = "Completed",
                citation = citationHit?.first
            )
        } else {
            speechController.setState(SessionVisualState.ERROR, result.error)
            emitAssistantMessage(
                threadId = threadId,
                content = "Provider error (${chosen.name}): ${result.error}",
                sourceMode = sourceMode,
                toolName = chosen.vendor,
                status = "Error",
                speakReply = false
            )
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
        speakReply: Boolean = true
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
                languageTag = SpeechLanguage.fromName(s.speechLanguage).localeTag
            )
        } else if (speechController.state.value != SessionVisualState.ERROR) {
            speechController.setState(SessionVisualState.IDLE)
        }
    }

    // ---- Native Device Controls ----

    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            _installedApps.value = deviceController.discoverLaunchableApps()
        }
    }

    fun launchApp(app: LaunchableApp) {
        val outcome = deviceController.launchAppByPackage(app.packageName, app.label)
        showBanner(outcome.message)
    }

    fun toggleTorch() {
        val target = !_torchEnabled.value
        val outcome = deviceController.setTorch(target)
        if (outcome.status == "Completed") _torchEnabled.value = target
        showBanner(outcome.message)
    }

    fun setMediaVolume(percent: Int) {
        val outcome = deviceController.setMediaVolumePercent(percent)
        _mediaVolume.value = deviceController.getMediaVolumePercent()
        showBanner(outcome.message)
    }

    fun openSystemSetting(target: String) {
        val outcome = deviceController.openSystemSettings(target)
        showBanner(outcome.message)
    }

    // ---- Tasks & Projects ----

    fun addTask(title: String, priority: String = "Normal", notes: String = "") {
        if (title.isBlank()) return
        viewModelScope.launch {
            dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = title.trim(), priority = priority, notes = notes.trim()))
            refreshBackupSummary()
        }
    }

    fun toggleTask(task: TaskEntity) {
        viewModelScope.launch {
            dao.updateTask(task.copy(isCompleted = !task.isCompleted))
        }
    }

    fun deleteTask(id: String) {
        viewModelScope.launch {
            dao.deleteTask(id)
            refreshBackupSummary()
        }
    }

    fun saveProject(
        title: String,
        studioType: String,
        description: String,
        uiDesignCode: String = "",
        completeSourceCode: String = "",
        previewUri: String? = null
    ) {
        if (title.isBlank()) return
        viewModelScope.launch {
            dao.upsertProject(
                ProjectEntity(
                    id = UUID.randomUUID().toString(),
                    title = title.trim(),
                    studioType = studioType,
                    description = description.trim(),
                    uiDesignCode = uiDesignCode,
                    completeSourceCode = completeSourceCode,
                    previewUri = previewUri
                )
            )
            refreshBackupSummary()
            showBanner("Saved project \"$title\".")
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch {
            dao.deleteProject(id)
            refreshBackupSummary()
        }
    }

    fun saveStudioArtifact(studioType: String, mode: String, title: String, prompt: String, outputText: String, mediaUri: String? = null) {
        viewModelScope.launch {
            dao.insertStudioArtifact(
                StudioArtifactEntity(
                    id = UUID.randomUUID().toString(),
                    studioType = studioType,
                    mode = mode,
                    title = title,
                    prompt = prompt,
                    outputText = outputText,
                    mediaUri = mediaUri
                )
            )
        }
    }

    suspend fun generateWithActiveProvider(prompt: String, systemHint: String): Pair<Boolean, String> {
        val chosen = dao.getAllProvidersOnce().firstOrNull { it.isDefault } ?: dao.getAllProvidersOnce().firstOrNull()
            ?: return false to "No AI provider configured. Add one in Settings → AI Providers to run live generation."
        val key = if (chosen.keyAlias.isNotBlank()) vault.readSecret(chosen.keyAlias) else null
        val res = aiClient.chat(
            provider = chosen,
            apiKey = key,
            systemPrompt = systemHint,
            history = listOf(ChatMessageEntity("s", "s", "user", prompt)),
            routerMode = RouterMode.fromName(settings.value.routerMode),
            freeModelsOnly = settings.value.freeModelsOnly
        )
        return if (res.ok) true to res.text else false to res.error
    }

    // ---- Settings & Providers ----

    fun updateSettings(block: (JarvisSettings) -> JarvisSettings) {
        viewModelScope.launch { settingsStore.update(block) }
    }

    fun resetAppearance() {
        viewModelScope.launch {
            settingsStore.resetAppearance()
            showBanner("Appearance reset to default Dark Navy + Neon Cyan.")
        }
    }

    fun resetVoice() {
        viewModelScope.launch {
            settingsStore.resetVoice()
            showBanner("Voice & Speech settings reset.")
        }
    }

    fun saveProviderProfile(
        existingId: String?,
        name: String,
        tabType: String,
        vendor: String,
        baseUrl: String,
        protocol: String,
        modelId: String,
        isFreeModel: Boolean,
        apiKeyPlaintext: String,
        makeDefault: Boolean
    ) {
        viewModelScope.launch {
            val id = existingId ?: UUID.randomUUID().toString()
            val alias = "provider_key_$id"
            val hadKey = vault.hasSecret(alias)
            var hasKey = hadKey
            if (apiKeyPlaintext.isNotBlank()) {
                hasKey = vault.storeSecret(alias, apiKeyPlaintext.trim())
            }
            if (makeDefault || dao.getAllProvidersOnce().isEmpty()) {
                dao.clearDefaultProvider()
            }
            dao.upsertProvider(
                ProviderProfileEntity(
                    id = id,
                    name = name.trim().ifEmpty { vendor },
                    tabType = tabType,
                    vendor = vendor,
                    baseUrl = baseUrl.trim(),
                    protocol = protocol,
                    modelId = modelId.trim(),
                    isFreeModel = isFreeModel,
                    isDefault = makeDefault || dao.getAllProvidersOnce().isEmpty(),
                    keyAlias = alias,
                    hasApiKey = hasKey,
                    updatedAt = System.currentTimeMillis()
                )
            )
            showBanner("Saved provider profile \"$name\". Key encrypted in Android Keystore.")
        }
    }

    fun setDefaultProvider(id: String) {
        viewModelScope.launch { dao.setDefaultProvider(id) }
    }

    fun deleteProvider(provider: ProviderProfileEntity) {
        viewModelScope.launch {
            vault.removeSecret(provider.keyAlias)
            dao.deleteProvider(provider.id)
        }
    }

    suspend fun discoverModels(baseUrl: String, protocol: String, apiKey: String?): ModelDiscoveryResult {
        return aiClient.discoverModels(baseUrl, protocol, apiKey)
    }

    suspend fun testProviderConnection(baseUrl: String, protocol: String, modelId: String, apiKey: String?): Pair<Boolean, String> {
        val r = aiClient.testConnection(baseUrl, protocol, modelId, apiKey)
        return if (r.ok) true to "Connected: \"${r.text.take(40)}\"" else false to r.error
    }

    fun previewVoice(voice: VoiceOption) {
        val s = settings.value
        speechController.speak(
            text = "JARVIS 2.0 voice check. System ready.",
            voiceId = voice.id,
            rate = s.speechRate,
            pitch = s.speechPitch,
            languageTag = voice.locale
        )
    }

    // ---- Memory, Skills, Knowledge Base ----

    fun saveMemory(label: String, value: String, category: String = "General", existingId: String? = null) {
        if (label.isBlank() || value.isBlank()) return
        viewModelScope.launch {
            dao.upsertMemory(
                MemoryItemEntity(
                    id = existingId ?: UUID.randomUUID().toString(),
                    label = label.trim(),
                    value = value.trim(),
                    category = category.trim().ifEmpty { "General" },
                    updatedAt = System.currentTimeMillis()
                )
            )
            refreshBackupSummary()
        }
    }

    fun deleteMemory(id: String) {
        viewModelScope.launch { dao.deleteMemory(id); refreshBackupSummary() }
    }

    fun clearMemories() {
        viewModelScope.launch { dao.clearMemories(); refreshBackupSummary() }
    }

    fun setSkillEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch { dao.setSkillEnabled(id, enabled) }
    }

    fun importCustomSkill(name: String, description: String, triggerHint: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            dao.upsertSkill(
                SkillEntity(
                    id = "custom_${UUID.randomUUID().toString().take(8)}",
                    name = name.trim(),
                    description = description.trim().ifEmpty { "User-imported custom skill." },
                    category = "Custom",
                    triggerExamples = triggerHint.trim(),
                    isEnabled = true,
                    isBuiltIn = false
                )
            )
        }
    }

    fun deleteCustomSkill(id: String) {
        viewModelScope.launch { dao.deleteCustomSkill(id) }
    }

    fun importKnowledgeUri(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val name = resolveDisplayName(context, uri)
                val mime = context.contentResolver.getType(uri) ?: "text/plain"
                val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                    val bos = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0 || total > 256_000) break
                        bos.write(buf, 0, n)
                        total += n
                    }
                    bos.toByteArray()
                } ?: ByteArray(0)
                val text = if (mime.startsWith("text/") || name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".json")) {
                    String(bytes, Charsets.UTF_8)
                } else {
                    "Binary/structured document indexed by filename ($name, ${bytes.size} bytes). Attach inside Chat for multimodal reading."
                }
                val chunks = (text.length / 600).coerceAtLeast(1)
                dao.upsertKnowledgeDoc(
                    KnowledgeDocEntity(
                        id = UUID.randomUUID().toString(),
                        title = name,
                        mimeType = mime,
                        sizeBytes = bytes.size.toLong(),
                        content = text.take(24_000),
                        chunkCount = chunks
                    )
                )
                refreshBackupSummary()
                showBanner("Indexed \"$name\" ($chunks chunk(s)).")
            }.onFailure { e ->
                showBanner("Import failed: ${e.localizedMessage}")
            }
        }
    }

    fun deleteKnowledgeDoc(id: String) {
        viewModelScope.launch { dao.deleteKnowledgeDoc(id); refreshBackupSummary() }
    }

    // ---- Backup & Restore (SAF) ----

    fun refreshBackupSummary() {
        viewModelScope.launch {
            _backupSummary.value = backupManager.getSummary()
        }
    }

    fun setBackupFolder(uri: Uri) {
        val label = uri.lastPathSegment?.substringAfterLast(':') ?: "Selected Folder"
        updateSettings { it.copy(backupFolderUri = uri.toString(), backupFolderLabel = label) }
        showBanner("Backup folder linked: $label")
    }

    fun exportAllBackup() {
        val uri = settings.value.backupFolderUri
        if (uri.isBlank()) {
            showBanner("Select a backup folder first.")
            return
        }
        viewModelScope.launch {
            val res = backupManager.exportArchiveToFolder(uri)
            res.onSuccess { msg ->
                updateSettings { it.copy(lastBackupAt = System.currentTimeMillis()) }
                showBanner(msg)
            }.onFailure { e ->
                showBanner("Export failed: ${e.localizedMessage}")
            }
        }
    }

    fun stageImportArchive(uri: Uri) {
        viewModelScope.launch {
            val res = backupManager.stageImport(uri)
            res.onSuccess { staged -> _stagedImport.value = staged }
                .onFailure { e -> showBanner("Validation failed: ${e.localizedMessage}") }
        }
    }

    fun confirmStagedImport() {
        val staged = _stagedImport.value ?: return
        viewModelScope.launch {
            val res = backupManager.applyStagedImport(staged)
            _stagedImport.value = null
            refreshBackupSummary()
            res.onSuccess { showBanner(it) }
                .onFailure { showBanner("Restore failed: ${it.localizedMessage}") }
        }
    }

    fun dismissStagedImport() {
        _stagedImport.value = null
    }
}
