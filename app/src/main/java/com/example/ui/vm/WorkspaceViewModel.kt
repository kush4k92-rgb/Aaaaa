package com.example.ui.vm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.JarvisApp
import com.example.core.ImageGenerationResult
import com.example.core.LaunchableApp
import com.example.core.VideoGenerationResult
import com.example.core.tools.PlanStep
import com.example.core.tools.ToolResult
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.StudioArtifactEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.data.prefs.SpeechLanguage
import com.example.service.BackupWorker
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

data class AppWebGenerationResult(
    val ok: Boolean,
    val uiDesignCode: String = "",
    val completeSourceCode: String = "",
    val previewHtml: String = "",
    val previewError: String = "",
    val error: String = "",
    val blockedByLocalOnly: Boolean = false,
    val missingProvider: Boolean = false
)

/**
 * Lifecycle-safe ViewModel for Projects, Tasks, Studios (Real Image/Video/Audio/App&Web),
 * and Device Control Hub.
 */
class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JarvisApp
    private val dao = app.dao
    private val vault = app.vault
    private val settingsStore = app.settingsStore
    private val deviceController = app.deviceController
    val speechController = app.speechController
    private val aiClient = app.aiClient
    private val mediaClient = app.mediaClient
    private val toolRegistry = app.toolRegistry

    private val crashGuard = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            _statusToast.value = "Recovered from error: ${throwable.localizedMessage ?: "unexpected failure"}"
        }
    }

    val settings: StateFlow<JarvisSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, JarvisSettings())

    val projects: StateFlow<List<ProjectEntity>> = dao.observeProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tasks: StateFlow<List<TaskEntity>> = dao.observeTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studioArtifacts: StateFlow<List<StudioArtifactEntity>> = dao.observeStudioArtifacts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val torchEnabled: StateFlow<Boolean> = deviceController.torchState
    val speechState: StateFlow<SessionVisualState> = speechController.state
    val speechTranscript: StateFlow<String> = speechController.partialTranscript
    val voiceFallbackBanner: StateFlow<String?> = speechController.voiceFallbackBanner
    val ttsProgress: StateFlow<String?> = speechController.ttsProgress
    val isRecordingAudio: StateFlow<Boolean> = speechController.isRecordingAudio

    private val _installedApps = MutableStateFlow<List<LaunchableApp>>(emptyList())
    val installedApps: StateFlow<List<LaunchableApp>> = _installedApps.asStateFlow()

    private val _mediaVolume = MutableStateFlow(deviceController.getMediaVolumePercent())
    val mediaVolume: StateFlow<Int> = _mediaVolume.asStateFlow()

    private val _statusToast = MutableStateFlow<String?>(null)
    val statusToast: StateFlow<String?> = _statusToast.asStateFlow()

    init {
        refreshInstalledApps()
    }

    fun clearToast() { _statusToast.value = null }

    fun disableLocalOnly() {
        viewModelScope.launch(crashGuard) {
            settingsStore.update { it.copy(localOnly = false) }
            _statusToast.value = "Local Only disabled — AI Studios can now reach your configured provider."
        }
    }

    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            _installedApps.value = deviceController.discoverLaunchableApps()
        }
    }

    fun launchApp(appInfo: LaunchableApp) {
        val outcome = deviceController.launchAppByPackage(appInfo.packageName, appInfo.label)
        _statusToast.value = outcome.message
    }

    fun toggleTorch() {
        val target = !torchEnabled.value
        val outcome = deviceController.setTorch(target)
        _statusToast.value = outcome.message
    }

    fun setMediaVolume(percent: Int) {
        val outcome = deviceController.setMediaVolumePercent(percent)
        _mediaVolume.value = deviceController.getMediaVolumePercent()
        _statusToast.value = outcome.message
    }

    fun openSystemSetting(target: String) {
        val outcome = deviceController.openSystemSettings(target)
        _statusToast.value = outcome.message
    }

    fun addTask(title: String, priority: String = "Normal", notes: String = "") {
        if (title.isBlank()) return
        viewModelScope.launch(crashGuard) {
            dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = title.trim(), priority = priority, notes = notes.trim()))
            triggerCoalescedBackupIfEnabled()
        }
    }

    fun toggleTask(task: TaskEntity) {
        viewModelScope.launch(crashGuard) {
            dao.updateTask(task.copy(isCompleted = !task.isCompleted))
            triggerCoalescedBackupIfEnabled()
        }
    }

    fun deleteTask(id: String) {
        viewModelScope.launch(crashGuard) {
            dao.deleteTask(id)
            triggerCoalescedBackupIfEnabled()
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
        viewModelScope.launch(crashGuard) {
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
            triggerCoalescedBackupIfEnabled()
            _statusToast.value = "Saved project \"$title\"."
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch(crashGuard) {
            dao.deleteProject(id)
            triggerCoalescedBackupIfEnabled()
        }
    }

    suspend fun exportProjectZip(title: String, uiCode: String, fullCode: String): ToolResult {
        return toolRegistry.execute(
            PlanStep(
                stepId = "export_zip",
                toolId = "project.export",
                args = mapOf("title" to title, "uiDesignCode" to uiCode, "completeSourceCode" to fullCode)
            )
        )
    }

    fun saveStudioArtifact(studioType: String, mode: String, title: String, prompt: String, outputText: String, mediaUri: String? = null) {
        viewModelScope.launch(crashGuard) {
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

    // ---- Real Image & Video Studio Generation (ZERO text/SVG fallbacks) ----

    suspend fun generateStudioImage(prompt: String, aspectRatio: String): ImageGenerationResult {
        val s = settingsStore.settingsFlow.first()
        val allProviders = dao.getAllProvidersOnce()
        if (allProviders.none { it.isEnabled }) {
            return ImageGenerationResult(
                ok = false,
                error = "No enabled AI provider configured. Add an image-capable provider (Gemini, OpenAI, or Grok) in Settings → AI Providers."
            )
        }
        val cascade = app.cascadeRouter.executeSequential(
            capability = com.example.core.CapabilityType.IMAGE,
            providers = allProviders,
            settings = s,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
            preferredModelOverride = s.imageModelId.takeIf { it.isNotBlank() }
        ) { target ->
            val res = mediaClient.generateImage(
                provider = target.provider,
                apiKey = target.apiKey,
                prompt = prompt,
                aspectRatio = aspectRatio,
                freeModelsOnly = s.freeModelsOnly,
                localOnly = s.localOnly
            )
            if (res.ok && res.imageBytes != null) {
                com.example.core.StepOutcome(ok = true, value = res)
            } else {
                com.example.core.StepOutcome(
                    ok = false,
                    httpCode = res.httpStatus,
                    errorMessage = res.error,
                    nonRecoverablePolicyBlock = res.blockedByLocalOnly
                )
            }
        }
        return cascade.value ?: ImageGenerationResult(
            ok = false,
            error = com.example.core.SecretRedactor.redactSecrets(cascade.summaryError.ifBlank { "Image generation failed." }),
            blockedByLocalOnly = cascade.summaryError.contains("Local Only", ignoreCase = true)
        )
    }

    suspend fun generateStudioVideo(prompt: String, onStatus: (String) -> Unit): VideoGenerationResult {
        val s = settingsStore.settingsFlow.first()
        val allProviders = dao.getAllProvidersOnce()
        if (allProviders.none { it.isEnabled }) {
            return VideoGenerationResult(
                ok = false,
                error = "No enabled AI provider configured. Add a video-capable provider (e.g. Gemini Veo) in Settings → AI Providers."
            )
        }
        val outDir = File(app.cacheDir, "exports/videos")
        val cascade = app.cascadeRouter.executeSequential(
            capability = com.example.core.CapabilityType.VIDEO,
            providers = allProviders,
            settings = s,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
            preferredModelOverride = s.videoModelId.takeIf { it.isNotBlank() },
            onAttemptStatus = onStatus
        ) { target ->
            val res = mediaClient.generateVideo(
                provider = target.provider,
                apiKey = target.apiKey,
                prompt = prompt,
                outputDir = outDir,
                freeModelsOnly = s.freeModelsOnly,
                localOnly = s.localOnly,
                onStatus = onStatus
            )
            if (res.ok && res.videoFile != null) {
                com.example.core.StepOutcome(ok = true, value = res)
            } else {
                com.example.core.StepOutcome(
                    ok = false,
                    httpCode = res.httpStatus,
                    errorMessage = res.error,
                    nonRecoverablePolicyBlock = res.blockedByLocalOnly
                )
            }
        }
        return cascade.value ?: VideoGenerationResult(
            ok = false,
            error = com.example.core.SecretRedactor.redactSecrets(cascade.summaryError.ifBlank { "Video generation failed." }),
            blockedByLocalOnly = cascade.summaryError.contains("Local Only", ignoreCase = true)
        )
    }

    // ---- Audio Studio (Cascade-first AI TTS & Real MediaRecorder STT) ----

    suspend fun speakStudioText(text: String): Pair<Boolean, String> {
        val clean = text.trim()
        if (clean.isEmpty()) return false to "Enter text to speak."
        val s = settingsStore.settingsFlow.first()
        val allProviders = dao.getAllProvidersOnce()
        val ttsSlot = s.ttsSlot
        if (!s.autoRoutingEnabled && !ttsSlot.isConfigured) {
            return false to com.example.core.voice.VoiceError.SlotNotConfigured(
                com.example.core.voice.VoiceSlotType.TTS.displayTitle
            ).userMessage
        }
        val cascade = app.cascadeRouter.executeSequential(
            capability = com.example.core.CapabilityType.TTS,
            providers = allProviders,
            settings = s,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
            preferredModelOverride = ttsSlot.modelId.takeIf { ttsSlot.isConfigured },
            preferredProviderIdOverride = ttsSlot.providerId.takeIf { ttsSlot.isConfigured }
        ) { target ->
            val rawVoice = if (ttsSlot.isConfigured && target.provider.id == ttsSlot.providerId && ttsSlot.voiceId.isNotBlank()) {
                ttsSlot.voiceId
            } else {
                s.voiceIdForProvider(target.provider.id)
            }
            val voice = com.example.core.voice.VoiceSanitizer.sanitizeForProtocol(target.provider.protocol, rawVoice)
            val (ok, msg) = speechController.speakWithResult(
                text = clean,
                voiceId = voice,
                rate = s.speechRate,
                activeProvider = target.provider,
                apiKey = target.apiKey
            )
            if (ok) {
                com.example.core.StepOutcome(ok = true, value = msg)
            } else {
                com.example.core.StepOutcome(ok = false, errorMessage = msg)
            }
        }
        return if (cascade.ok && cascade.value != null) {
            true to cascade.value
        } else {
            false to com.example.core.SecretRedactor.redactSecrets(cascade.summaryError)
        }
    }

    fun startStudioRecording(): Pair<Boolean, String> {
        return speechController.startAudioRecording()
    }

    suspend fun stopAndTranscribeStudioAudio(): Pair<Boolean, String> {
        val recordedFile = speechController.stopAudioRecording()
            ?: return false to "Recording was empty or failed. Please try again."
        try {
            val s = settingsStore.settingsFlow.first()
            val allProviders = dao.getAllProvidersOnce()
            val sttSlot = s.sttSlot
            if (!s.autoRoutingEnabled && !sttSlot.isConfigured) {
                return false to com.example.core.voice.VoiceError.SlotNotConfigured(
                    com.example.core.voice.VoiceSlotType.STT.displayTitle
                ).userMessage
            }
            val langTag = SpeechLanguage.fromName(s.speechLanguage).localeTag
            val cascade = app.cascadeRouter.executeSequential(
                capability = com.example.core.CapabilityType.STT,
                providers = allProviders,
                settings = s,
                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
                preferredModelOverride = sttSlot.modelId.takeIf { sttSlot.isConfigured },
                preferredProviderIdOverride = sttSlot.providerId.takeIf { sttSlot.isConfigured }
            ) { target ->
                val (ok, resultText) = speechController.transcribeAudioWithProvider(
                    provider = target.provider,
                    apiKey = target.apiKey,
                    audioFile = recordedFile,
                    languageTag = langTag
                )
                if (ok) {
                    com.example.core.StepOutcome(ok = true, value = resultText)
                } else {
                    com.example.core.StepOutcome(ok = false, errorMessage = resultText)
                }
            }
            return if (cascade.ok && cascade.value != null) {
                true to cascade.value
            } else {
                false to com.example.core.SecretRedactor.redactSecrets(cascade.summaryError)
            }
        } finally {
            recordedFile.delete()
        }
    }

    fun startStudioVoiceCapture(onTranscript: (String) -> Unit) {
        viewModelScope.launch(crashGuard) {
            val s = settingsStore.settingsFlow.first()
            val langTag = SpeechLanguage.fromName(s.speechLanguage).localeTag
            val sttSlot = s.sttSlot
            val allProviders = dao.getAllProvidersOnce()
            val target = if (sttSlot.isConfigured) {
                allProviders.firstOrNull { it.id == sttSlot.providerId }?.let { prov ->
                    val key = if (prov.keyAlias.isNotBlank()) vault.readSecret(prov.keyAlias) else null
                    prov.copy(modelId = sttSlot.modelId) to key
                }
            } else if (s.autoRoutingEnabled) {
                app.cascadeRouter.buildSequentialPlan(
                    capability = com.example.core.CapabilityType.STT,
                    providers = allProviders,
                    settings = s,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(s.providerModelsCacheJson, p.id) }
                ).firstOrNull()?.let { it.provider to it.apiKey }
            } else null

            if (target == null) {
                speechController.latchVoiceError(
                    com.example.core.voice.VoiceError.SlotNotConfigured(
                        com.example.core.voice.VoiceSlotType.STT.displayTitle
                    )
                )
                return@launch
            }
            speechController.startApiVoiceListening(
                provider = target.first,
                apiKey = target.second,
                languageTag = langTag,
                useForegroundService = false,
                onResult = onTranscript
            )
        }
    }

    fun stopStudioAudio() {
        speechController.stopListening()
        speechController.stopAudioRecording()?.delete()
        speechController.stopSpeaking()
    }

    suspend fun generateWithActiveProvider(prompt: String, systemHint: String): Pair<Boolean, String> {
        val currentSettings = settingsStore.settingsFlow.first()
        val allProviders = dao.getAllProvidersOnce()
        if (allProviders.none { it.isEnabled }) {
            return false to "No enabled AI provider configured. Add one in Settings → AI Providers to run live generation."
        }
        val brainSlot = currentSettings.aiBrainSlot
        val cascade = app.cascadeRouter.executeSequential(
            capability = com.example.core.CapabilityType.CHAT_BRAIN,
            providers = allProviders,
            settings = currentSettings,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
            preferredModelOverride = if (brainSlot.isConfigured) brainSlot.modelId else currentSettings.chatModelId.takeIf { it.isNotBlank() },
            preferredProviderIdOverride = brainSlot.providerId.takeIf { brainSlot.isConfigured }
        ) { target ->
            val res = aiClient.chat(
                provider = target.provider,
                apiKey = target.apiKey,
                systemPrompt = systemHint,
                history = listOf(ChatMessageEntity("s", "s", "user", prompt)),
                routerMode = RouterMode.fromName(currentSettings.routerMode),
                freeModelsOnly = currentSettings.freeModelsOnly,
                localOnly = currentSettings.localOnly
            )
            if (res.ok) {
                com.example.core.StepOutcome(ok = true, value = res.text)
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
        return if (cascade.ok && cascade.value != null) {
            true to cascade.value
        } else {
            false to com.example.core.SecretRedactor.redactSecrets(cascade.summaryError)
        }
    }

    suspend fun generateAppWebBlueprint(isWebBuilder: Boolean, prompt: String): AppWebGenerationResult {
        val currentSettings = settingsStore.settingsFlow.first()
        val allProviders = dao.getAllProvidersOnce()
        if (allProviders.none { it.isEnabled }) {
            return AppWebGenerationResult(
                ok = false,
                error = "No enabled AI provider configured. Add an API key in Settings → AI Providers to generate live apps and previews.",
                missingProvider = true
            )
        }

        val stack = if (isWebBuilder) "HTML5 + Tailwind CDN + vanilla JavaScript" else "Kotlin Jetpack Compose Material 3"

        suspend fun runCascadeChat(id: String, sysPrompt: String, userMsg: String): com.example.core.CascadeResult<com.example.core.ApiCallResult> {
            return app.cascadeRouter.executeSequential(
                capability = com.example.core.CapabilityType.CHAT_BRAIN,
                providers = allProviders,
                settings = currentSettings,
                keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                discoveredModelsForProvider = { p -> SettingsViewModel.getProviderModelsFromCache(currentSettings.providerModelsCacheJson, p.id) },
                preferredModelOverride = currentSettings.chatModelId.takeIf { it.isNotBlank() }
            ) { target ->
                val res = aiClient.chat(
                    provider = target.provider,
                    apiKey = target.apiKey,
                    systemPrompt = sysPrompt,
                    history = listOf(ChatMessageEntity(id, id, "user", userMsg)),
                    routerMode = RouterMode.fromName(currentSettings.routerMode),
                    freeModelsOnly = currentSettings.freeModelsOnly,
                    localOnly = currentSettings.localOnly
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
        }

        val uiCascade = runCascadeChat(
            "s1",
            "Return clean, ready-to-paste $stack UI Design Code only. No explanatory prose outside code.",
            "Generate ONLY the UI Design Code ($stack) for: $prompt"
        )
        if (!uiCascade.ok || uiCascade.value == null) {
            return AppWebGenerationResult(
                ok = false,
                error = com.example.core.SecretRedactor.redactSecrets(uiCascade.summaryError),
                blockedByLocalOnly = uiCascade.summaryError.contains("Local Only", ignoreCase = true)
            )
        }

        val fullCascade = runCascadeChat(
            "s2",
            if (isWebBuilder) {
                "Return a single complete, self-contained HTML5 document (with <!DOCTYPE html>, Tailwind CDN or inline <style>, and interactive <script>) implementing the requested app. Return ONLY the HTML document."
            } else {
                "Return complete, modular Kotlin Jetpack Compose Material 3 source code including ViewModel/state management for the requested Android app."
            },
            "Generate Complete Source Code ($stack) for: $prompt"
        )
        if (!fullCascade.ok || fullCascade.value == null) {
            return AppWebGenerationResult(
                ok = false,
                error = com.example.core.SecretRedactor.redactSecrets(fullCascade.summaryError),
                blockedByLocalOnly = fullCascade.summaryError.contains("Local Only", ignoreCase = true)
            )
        }

        val uiText = uiCascade.value.text
        val fullText = fullCascade.value.text
        var previewHtml = ""
        var previewError = ""
        if (isWebBuilder) {
            val extracted = extractHtmlDocument(fullText)
            if (extracted.isNotBlank()) {
                previewHtml = extracted
            } else {
                previewError = "Provider did not return a valid HTML5 document (missing <!DOCTYPE html> or <html>). Try regenerating."
            }
        } else {
            val previewCascade = runCascadeChat(
                "s3",
                "Return a single complete, self-contained mobile-sized HTML5 + CSS + vanilla JS interactive UI preview (<!DOCTYPE html>...) visually modeling the Jetpack Compose app described. Return ONLY raw HTML inside ```html ... ```.",
                "Create an interactive mobile HTML5 live preview mockup for this Android app: $prompt"
            )
            if (previewCascade.ok && previewCascade.value != null) {
                val extracted = extractHtmlDocument(previewCascade.value.text)
                if (extracted.isNotBlank()) {
                    previewHtml = extracted
                } else {
                    previewError = "Preview HTML extraction failed: model output did not contain an HTML document."
                }
            } else {
                previewError = "Preview generation failed: ${com.example.core.SecretRedactor.redactSecrets(previewCascade.summaryError)}"
            }
        }

        return AppWebGenerationResult(
            ok = true,
            uiDesignCode = stripCodeFences(uiText),
            completeSourceCode = stripCodeFences(fullText),
            previewHtml = previewHtml,
            previewError = previewError
        )
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        val match = Regex("```[a-zA-Z0-9_-]*\\s*\\n([\\s\\S]*?)```").find(trimmed)
        return match?.groupValues?.get(1)?.trim() ?: trimmed
    }

    private fun extractHtmlDocument(raw: String): String {
        val htmlFence = Regex("```html\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE).find(raw)
        val candidate = (htmlFence?.groupValues?.get(1) ?: stripCodeFences(raw)).trim()
        val start = candidate.indexOf("<!DOCTYPE", ignoreCase = true)
            .takeIf { it >= 0 }
            ?: candidate.indexOf("<html", ignoreCase = true)
        if (start < 0) return ""
        val sliced = candidate.substring(start).trim()
        return if (sliced.contains("<body", ignoreCase = true) || sliced.contains("<div", ignoreCase = true) || sliced.contains("<html", ignoreCase = true)) {
            sliced
        } else ""
    }

    private suspend fun triggerCoalescedBackupIfEnabled() {
        if (settingsStore.settingsFlow.first().autoBackupEnabled) {
            BackupWorker.enqueueCoalescedBackup(app)
        }
    }
}
