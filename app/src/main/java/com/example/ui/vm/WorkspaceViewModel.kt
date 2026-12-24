package com.example.ui.vm

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.JarvisApp
import com.example.core.LaunchableApp
import com.example.core.tools.PlanStep
import com.example.core.tools.ToolResult
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.StudioArtifactEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.RouterMode
import com.example.service.BackupWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Lifecycle-safe ViewModel for Projects, Tasks, Studios, and Device Control Hub.
 */
class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JarvisApp
    private val dao = app.dao
    private val vault = app.vault
    private val settingsStore = app.settingsStore
    private val deviceController = app.deviceController
    private val aiClient = app.aiClient
    private val toolRegistry = app.toolRegistry

    val projects: StateFlow<List<ProjectEntity>> = dao.observeProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tasks: StateFlow<List<TaskEntity>> = dao.observeTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studioArtifacts: StateFlow<List<StudioArtifactEntity>> = dao.observeStudioArtifacts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val torchEnabled: StateFlow<Boolean> = deviceController.torchState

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

    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch {
            dao.upsertTask(TaskEntity(id = UUID.randomUUID().toString(), title = title.trim(), priority = priority, notes = notes.trim()))
            triggerCoalescedBackupIfEnabled()
        }
    }

    fun toggleTask(task: TaskEntity) {
        viewModelScope.launch {
            dao.updateTask(task.copy(isCompleted = !task.isCompleted))
            triggerCoalescedBackupIfEnabled()
        }
    }

    fun deleteTask(id: String) {
        viewModelScope.launch {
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
            triggerCoalescedBackupIfEnabled()
            _statusToast.value = "Saved project \"$title\"."
        }
    }

    fun deleteProject(id: String) {
        viewModelScope.launch {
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
        val currentSettings = settingsStore.settingsFlow.first()
        val chosen = dao.getAllProvidersOnce().firstOrNull { it.isDefault } ?: dao.getAllProvidersOnce().firstOrNull()
            ?: return false to "No AI provider configured. Add one in Settings → AI Providers to run live generation."
        val key = if (chosen.keyAlias.isNotBlank()) vault.readSecret(chosen.keyAlias) else null
        val res = aiClient.chat(
            provider = chosen,
            apiKey = key,
            systemPrompt = systemHint,
            history = listOf(ChatMessageEntity("s", "s", "user", prompt)),
            routerMode = RouterMode.fromName(currentSettings.routerMode),
            freeModelsOnly = currentSettings.freeModelsOnly,
            localOnly = currentSettings.localOnly
        )
        return if (res.ok) true to res.text else false to res.error
    }

    private suspend fun triggerCoalescedBackupIfEnabled() {
        if (settingsStore.settingsFlow.first().autoBackupEnabled) {
            BackupWorker.enqueueCoalescedBackup(app)
        }
    }
}
