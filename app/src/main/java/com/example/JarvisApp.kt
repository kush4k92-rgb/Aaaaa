package com.example

import android.app.Application
import com.example.core.AiCallAssistantManager
import com.example.core.AiMediaClient
import com.example.core.AiProviderClient
import com.example.core.AppAutomationOrchestrator
import com.example.core.BackupManager
import com.example.core.NativeDeviceController
import com.example.core.ProviderCascadeRouter
import com.example.core.SpeechSessionController
import com.example.core.ToolRegistry
import com.example.data.db.JarvisDatabase
import com.example.data.prefs.SettingsDataStore
import com.example.data.security.KeystoreVault
import kotlinx.coroutines.launch

class JarvisApp : Application() {
    val database by lazy { JarvisDatabase.getInstance(this) }
    val dao by lazy { database.jarvisDao() }
    val vault by lazy { KeystoreVault(this) }
    val settingsStore by lazy { SettingsDataStore(this) }
    val deviceController by lazy { NativeDeviceController(this) }
    val automationOrchestrator by lazy {
        AppAutomationOrchestrator(
            context = this,
            deviceController = deviceController,
            isVoiceSessionActive = { speechController.isUserVoiceSessionActive.value }
        )
    }
    val speechController by lazy { SpeechSessionController(this) }
    val callAssistantManager by lazy { AiCallAssistantManager(this, deviceController, speechController) }
    val aiClient by lazy { AiProviderClient() }
    val cascadeRouter by lazy { ProviderCascadeRouter(aiClient) }
    val mediaClient by lazy { AiMediaClient(aiClient) }
    val backupManager by lazy { BackupManager(this, dao) }
    val toolRegistry: ToolRegistry by lazy {
        ToolRegistry.createDefault(
            context = this,
            deviceController = deviceController,
            dao = dao,
            backupManager = backupManager,
            onCancelActiveWork = {
                speechController.interrupt()
                automationOrchestrator.cancelActiveFlow()
            }
        )
    }

    private val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            kotlinx.coroutines.flow.combine(settingsStore.settingsFlow, dao.observeProviders()) { s, list ->
                s to list
            }.collect { (s, list) ->
                val active = list.firstOrNull { it.isDefault } ?: list.firstOrNull()
                val key = active?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
                speechController.updateSavedProvidersForVoiceBridge(
                    activeProvider = active,
                    activeApiKey = key,
                    allProviders = list,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    voiceModelId = s.voiceLiveModelId,
                    verified = s.voiceModelVerified,
                    liveConversation = s.liveConversation
                )
            }
        }
    }

    override fun onTerminate() {
        deviceController.release()
        speechController.release()
        automationOrchestrator.cancelActiveFlow()
        super.onTerminate()
    }
}
