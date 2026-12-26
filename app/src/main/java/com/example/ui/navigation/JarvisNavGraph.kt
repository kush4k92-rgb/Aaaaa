package com.example.ui.navigation

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.example.ui.screens.AppearanceSettingsScreen
import com.example.ui.screens.BackupSettingsScreen
import com.example.ui.screens.ChatScreen
import com.example.ui.screens.HelpAboutScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.IntelligenceSettingsScreen
import com.example.ui.screens.PermissionsScreen
import com.example.ui.screens.ProfileScreen
import com.example.ui.screens.ProjectsScreen
import com.example.ui.screens.ProvidersSettingsScreen
import com.example.ui.screens.RecentChatsScreen
import com.example.ui.screens.SettingsHubScreen
import com.example.ui.screens.StudiosScreen
import com.example.ui.screens.TasksScreen
import com.example.ui.screens.ToolsControlScreen
import com.example.ui.screens.VisionScreen
import com.example.ui.screens.VisionSettingsScreen
import com.example.ui.screens.VoiceSettingsScreen
import com.example.ui.vm.ChatSessionViewModel
import com.example.ui.vm.SettingsViewModel
import com.example.ui.vm.WorkspaceViewModel

@Composable
fun JarvisNavGraph(
    navController: NavHostController,
    context: Context,
    chatVm: ChatSessionViewModel,
    workspaceVm: WorkspaceViewModel,
    settingsVm: SettingsViewModel,
    toolsInitialTab: Int,
    onSetToolsInitialTab: (Int) -> Unit,
    onOpenDrawer: () -> Unit,
    onTriggerVoice: () -> Unit,
    navigateSingleTop: (String) -> Unit
) {
    val settings by settingsVm.settings.collectAsStateWithLifecycle()
    val threads by chatVm.threads.collectAsStateWithLifecycle()
    val messages by chatVm.activeMessages.collectAsStateWithLifecycle()
    val sessionState by chatVm.sessionState.collectAsStateWithLifecycle()
    val audioLevel by chatVm.audioLevel.collectAsStateWithLifecycle()
    val partialTranscript by chatVm.partialTranscript.collectAsStateWithLifecycle()
    val speechError by chatVm.speechError.collectAsStateWithLifecycle()
    val transientStatusMessage by chatVm.transientStatusMessage.collectAsStateWithLifecycle()
    val voiceFallbackBanner by chatVm.voiceFallbackBanner.collectAsStateWithLifecycle()
    val streamingPreview by chatVm.streamingPreview.collectAsStateWithLifecycle()
    val isGenerating by chatVm.isGenerating.collectAsStateWithLifecycle()
    val isTruncated by chatVm.lastResponseTruncated.collectAsStateWithLifecycle()
    val isMuted by chatVm.isMuted.collectAsStateWithLifecycle()
    val isSpeakerOn by chatVm.isSpeakerOn.collectAsStateWithLifecycle()
    val pendingLaunch by chatVm.pendingLaunch.collectAsStateWithLifecycle()
    val pendingSend by chatVm.pendingSend.collectAsStateWithLifecycle()
    val pendingCall by chatVm.pendingCall.collectAsStateWithLifecycle()
    val aiCallState by chatVm.aiCallState.collectAsStateWithLifecycle()
    val activeCallLabel by chatVm.activeCallLabel.collectAsStateWithLifecycle()
    val isCallAiMuted by chatVm.isCallAiMuted.collectAsStateWithLifecycle()
    val pendingAttachment by chatVm.pendingAttachment.collectAsStateWithLifecycle()
    val preservedRequest by chatVm.preservedRequest.collectAsStateWithLifecycle()

    val projects by workspaceVm.projects.collectAsStateWithLifecycle()
    val tasks by workspaceVm.tasks.collectAsStateWithLifecycle()
    val artifacts by workspaceVm.studioArtifacts.collectAsStateWithLifecycle()
    val installedApps by workspaceVm.installedApps.collectAsStateWithLifecycle()
    val torchEnabled by workspaceVm.torchEnabled.collectAsStateWithLifecycle()
    val mediaVolume by workspaceVm.mediaVolume.collectAsStateWithLifecycle()
    val studioSpeechState by workspaceVm.speechState.collectAsStateWithLifecycle()
    val studioSpeechTranscript by workspaceVm.speechTranscript.collectAsStateWithLifecycle()
    val studioVoiceFallbackBanner by workspaceVm.voiceFallbackBanner.collectAsStateWithLifecycle()
    val studioTtsProgress by workspaceVm.ttsProgress.collectAsStateWithLifecycle()
    val isRecordingAudio by workspaceVm.isRecordingAudio.collectAsStateWithLifecycle()

    val providers by settingsVm.providers.collectAsStateWithLifecycle()
    val memories by settingsVm.memories.collectAsStateWithLifecycle()
    val skills by settingsVm.skills.collectAsStateWithLifecycle()
    val docs by settingsVm.knowledgeDocs.collectAsStateWithLifecycle()
    val availableVoices by settingsVm.availableVoices.collectAsStateWithLifecycle()
    val audioApiReady by settingsVm.audioApiReady.collectAsStateWithLifecycle()
    val isVerifyingModels by settingsVm.isVerifyingModels.collectAsStateWithLifecycle()
    val verifyingMediaSlot by settingsVm.verifyingMediaSlot.collectAsStateWithLifecycle()
    val mediaSlotErrors by settingsVm.mediaSlotErrors.collectAsStateWithLifecycle()
    val verifyProgress by settingsVm.verifyProgress.collectAsStateWithLifecycle()
    val backupSummary by settingsVm.backupSummary.collectAsStateWithLifecycle()
    val stagedImport by settingsVm.stagedImport.collectAsStateWithLifecycle()

    NavHost(navController = navController, startDestination = JarvisRoutes.HOME) {
        composable(JarvisRoutes.HOME) {
            HomeScreen(
                settings = settings,
                sessionState = sessionState,
                audioLevel = audioLevel,
                transientStatusMessage = transientStatusMessage,
                errorReason = speechError,
                projects = projects,
                tasks = tasks,
                activeSkillsCount = skills.count { it.isEnabled },
                pendingAttachment = pendingAttachment,
                onOpenDrawer = onOpenDrawer,
                onOpenHistory = { navigateSingleTop(JarvisRoutes.RECENT_CHATS) },
                onOpenSettings = { navigateSingleTop(JarvisRoutes.SETTINGS_HUB) },
                onReactorTap = onTriggerVoice,
                onSendPrompt = { text ->
                    chatVm.submitUserInput(text, sourceMode = "TEXT")
                    navigateSingleTop(JarvisRoutes.CHAT)
                },
                onAttachPicked = { chatVm.setPendingAttachment(it) },
                onOpenToolsHub = { initial ->
                    onSetToolsInitialTab(initial)
                    navigateSingleTop(JarvisRoutes.TOOLS)
                },
                onOpenAiBrain = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) },
                onOpenSkills = {
                    onSetToolsInitialTab(2)
                    navigateSingleTop(JarvisRoutes.TOOLS)
                },
                onOpenProjects = { navigateSingleTop(JarvisRoutes.PROJECTS) },
                onOpenTasks = { navigateSingleTop(JarvisRoutes.TASKS) },
                resolveName = { uri -> chatVm.resolveDisplayName(context, uri) },
                preservedRequest = preservedRequest,
                onRetryPreservedRequest = {
                    chatVm.retryPreservedRequest()
                    navigateSingleTop(JarvisRoutes.CHAT)
                },
                onDismissPreservedRequest = { chatVm.dismissPreservedRequest() }
            )
        }

        composable(JarvisRoutes.CHAT) {
            ChatScreen(
                messages = messages,
                sessionState = sessionState,
                partialTranscript = partialTranscript,
                speechError = speechError,
                voiceFallbackBanner = voiceFallbackBanner,
                voiceModelVerified = settings.voiceModelVerified,
                streamingPreview = streamingPreview,
                isGenerating = isGenerating,
                isLocalOnly = settings.localOnly,
                isTruncated = isTruncated,
                isMuted = isMuted,
                isSpeakerOn = isSpeakerOn,
                pendingLaunch = pendingLaunch,
                pendingSend = pendingSend,
                pendingCall = pendingCall,
                aiCallState = aiCallState,
                activeCallLabel = activeCallLabel,
                isCallAiMuted = isCallAiMuted,
                pendingAttachment = pendingAttachment,
                onSend = { chatVm.submitUserInput(it, sourceMode = "TEXT") },
                onToggleVoice = onTriggerVoice,
                onToggleMute = { chatVm.speechController.toggleMute() },
                onToggleSpeaker = { chatVm.speechController.toggleSpeaker() },
                onPauseSession = { chatVm.speechController.pauseSession() },
                onEndSession = {
                    chatVm.interruptAll()
                    chatVm.speechController.endSession()
                },
                onContinuePendingLaunch = { chatVm.continuePendingLaunch() },
                onDismissPendingLaunch = { chatVm.dismissPendingLaunch() },
                onConfirmPendingSend = { chatVm.confirmPendingSend() },
                onDismissPendingSend = { chatVm.dismissPendingSend() },
                onConfirmPendingCall = { chatVm.confirmPendingCall() },
                onDismissPendingCall = { chatVm.dismissPendingCall() },
                onToggleCallAiMute = { chatVm.toggleCallAiMute() },
                onTakeOverCall = { chatVm.takeOverActiveCall() },
                onEndActiveCall = { chatVm.endActiveCall() },
                onContinueTruncated = { chatVm.continueLastAssistantMessage() },
                onDisableLocalOnly = { chatVm.disableLocalOnly() },
                onAutoVerifyVoiceModel = {
                    chatVm.dismissVoiceFallbackBanner()
                    navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS)
                },
                onDismissVoiceFallback = { chatVm.dismissVoiceFallbackBanner() },
                onOpenProviders = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) },
                onNewChat = { chatVm.startNewChat() },
                onOpenHistory = { navigateSingleTop(JarvisRoutes.RECENT_CHATS) },
                onAttachPicked = { chatVm.setPendingAttachment(it) },
                resolveName = { uri -> chatVm.resolveDisplayName(context, uri) },
                preservedRequest = preservedRequest,
                onRetryPreservedRequest = { chatVm.retryPreservedRequest() },
                onDismissPreservedRequest = { chatVm.dismissPreservedRequest() }
            )
        }

        composable(JarvisRoutes.VISION) {
            VisionScreen(
                settings = settings,
                sessionState = sessionState,
                onAskVision = { question, imageBytes, onResult ->
                    chatVm.askVisionQuestion(question, imageBytes, onResult)
                },
                onToggleVoice = onTriggerVoice,
                onDisableLocalOnly = { chatVm.disableLocalOnly() },
                onOpenProviders = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) }
            )
        }

        composable(JarvisRoutes.STUDIOS) {
            StudiosScreen(
                settings = settings,
                artifacts = artifacts,
                speechState = studioSpeechState,
                speechTranscript = studioSpeechTranscript,
                voiceFallbackBanner = studioVoiceFallbackBanner,
                ttsProgress = studioTtsProgress,
                isRecordingAudio = isRecordingAudio,
                onDisableLocalOnly = { workspaceVm.disableLocalOnly() },
                onAutoVerifyVoiceModel = {
                    navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS)
                },
                onOpenProviders = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) },
                onGenerateImage = { prompt, aspect -> workspaceVm.generateStudioImage(prompt, aspect) },
                onGenerateVideo = { prompt, onStatus -> workspaceVm.generateStudioVideo(prompt, onStatus) },
                onGenerateWithProvider = { p, sys -> workspaceVm.generateWithActiveProvider(p, sys) },
                onGenerateAppWeb = { isWeb, prompt -> workspaceVm.generateAppWebBlueprint(isWeb, prompt) },
                onSpeakStudio = { txt -> workspaceVm.speakStudioText(txt) },
                onStartStudioRecording = { workspaceVm.startStudioRecording() },
                onStopAndTranscribeRecording = { workspaceVm.stopAndTranscribeStudioAudio() },
                onStopStudioAudio = { workspaceVm.stopStudioAudio() },
                onSaveProject = { title, type, desc, ui, full ->
                    workspaceVm.saveProject(title, type, desc, ui, full)
                },
                onSaveArtifact = { type, mode, title, prompt, out ->
                    workspaceVm.saveStudioArtifact(type, mode, title, prompt, out)
                },
                onExportZip = { title, ui, full ->
                    workspaceVm.exportProjectZip(title, ui, full)
                }
            )
        }

        composable(JarvisRoutes.TOOLS) {
            ToolsControlScreen(
                installedApps = installedApps,
                torchEnabled = torchEnabled,
                mediaVolumePercent = mediaVolume,
                skills = skills,
                initialTab = toolsInitialTab,
                floatingOverlayEnabled = settings.floatingOverlayEnabled,
                autoSendMessages = settings.autoSendMessages,
                executionMode = settings.executionMode,
                onRefreshApps = { workspaceVm.refreshInstalledApps() },
                onLaunchApp = { workspaceVm.launchApp(it) },
                onToggleTorch = { workspaceVm.toggleTorch() },
                onSetVolume = { workspaceVm.setMediaVolume(it) },
                onOpenSetting = { workspaceVm.openSystemSetting(it) },
                onToggleSkill = { id, en -> settingsVm.setSkillEnabled(id, en) },
                onToggleFloatingOverlay = { enabled ->
                    settingsVm.updateSettings { it.copy(floatingOverlayEnabled = enabled) }
                },
                onToggleAutoSend = { enabled ->
                    settingsVm.updateSettings { it.copy(autoSendMessages = enabled) }
                },
                onSelectExecutionMode = { mode ->
                    settingsVm.updateSettings { it.copy(executionMode = mode) }
                },
                onOpenPermissions = { navigateSingleTop(JarvisRoutes.PERMISSIONS) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.PROFILE) {
            ProfileScreen(
                settings = settings,
                projectCount = projects.size,
                taskCount = tasks.size,
                providerCount = providers.size,
                memoryCount = memories.size,
                onUpdateName = { name -> settingsVm.updateSettings { it.copy(userDisplayName = name) } },
                onOpenSettings = { navigateSingleTop(JarvisRoutes.SETTINGS_HUB) },
                onOpenPermissions = { navigateSingleTop(JarvisRoutes.PERMISSIONS) }
            )
        }

        composable(JarvisRoutes.RECENT_CHATS) {
            RecentChatsScreen(
                threads = threads,
                activeThreadId = settings.activeThreadId,
                onSelect = { id ->
                    chatVm.selectThread(id)
                    navigateSingleTop(JarvisRoutes.CHAT)
                },
                onNewChat = {
                    chatVm.startNewChat()
                    navigateSingleTop(JarvisRoutes.CHAT)
                },
                onDelete = { chatVm.deleteThread(it) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.PROJECTS) {
            ProjectsScreen(
                projects = projects,
                onAddProject = { t, st, d -> workspaceVm.saveProject(t, st, d) },
                onDeleteProject = { workspaceVm.deleteProject(it) },
                onOpenStudios = { navigateSingleTop(JarvisRoutes.STUDIOS) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.TASKS) {
            TasksScreen(
                tasks = tasks,
                onAddTask = { workspaceVm.addTask(it) },
                onToggleTask = { workspaceVm.toggleTask(it) },
                onDeleteTask = { workspaceVm.deleteTask(it) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.PERMISSIONS) {
            var refreshTick by remember { mutableIntStateOf(0) }
            val capabilities = remember(refreshTick, settings, providers) {
                settingsVm.probeCapabilities(context)
            }
            PermissionsScreen(
                capabilities = capabilities,
                onRefreshCapabilities = { refreshTick++ },
                onOpenProviders = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) },
                onOpenBackupSettings = { navigateSingleTop(JarvisRoutes.SETTINGS_BACKUP) },
                onOpenAppSettings = { workspaceVm.openSystemSetting("app_details") },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.HELP_ABOUT) {
            HelpAboutScreen(onBack = { navController.popBackStack() })
        }

        composable(JarvisRoutes.SETTINGS_HUB) {
            SettingsHubScreen(
                onOpenDestination = { route ->
                    if (route == JarvisRoutes.TOOLS) {
                        onSetToolsInitialTab(0)
                    }
                    navigateSingleTop(route)
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_APPEARANCE) {
            AppearanceSettingsScreen(
                settings = settings,
                onUpdate = { settingsVm.updateSettings(it) },
                onReset = { settingsVm.resetAppearance() },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_VOICE) {
            val voiceSpeechState by settingsVm.speechState.collectAsStateWithLifecycle()
            val voiceError by settingsVm.voiceError.collectAsStateWithLifecycle()
            VoiceSettingsScreen(
                settings = settings,
                availableVoices = availableVoices,
                audioApiReady = audioApiReady,
                speechState = voiceSpeechState,
                voiceError = voiceError,
                onUpdate = { settingsVm.updateSettings(it) },
                onPreviewVoice = { settingsVm.previewVoice(it) },
                onStopPreview = { settingsVm.stopVoicePreview() },
                onReset = { settingsVm.resetVoice() },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_PROVIDERS) {
            ProvidersSettingsScreen(
                settings = settings,
                providers = providers,
                onUpdateSettings = { settingsVm.updateSettings(it) },
                onDisableLocalOnly = { settingsVm.disableLocalOnly() },
                onSaveProvider = { id, name, tab, vendor, url, proto, model, free, key, makeDef ->
                    settingsVm.saveProviderProfile(id, name, tab, vendor, url, proto, model, free, key, makeDef)
                },
                onSetDefault = { settingsVm.setDefaultProvider(it) },
                onDeleteProvider = { settingsVm.deleteProvider(it) },
                onCancelDiscovery = { settingsVm.cancelModelDiscovery() },
                onDiscoverModels = { url, proto, key, editId -> settingsVm.discoverModels(url, proto, key, editId) },
                onTestConnection = { url, proto, model, key, editId -> settingsVm.testProviderConnection(url, proto, model, key, editId) },
                onToggleAutoRouting = { settingsVm.setAutoRoutingEnabled(it) },
                onToggleProviderEnabled = { id, en -> settingsVm.toggleProviderEnabled(id, en) },
                onToggleProviderPin = { settingsVm.toggleProviderPin(it) },
                onMoveProviderPin = { id, delta -> settingsVm.moveProviderPin(id, delta) },
                onSaveProviderVoiceId = { id, voice -> settingsVm.saveProviderVoiceId(id, voice) },
                onTestAndVerify = { url, proto, model, key -> settingsVm.testAndVerifyProvider(url, proto, model, key) },
                onSelectCapabilitySlot = { slot, model -> settingsVm.selectCapabilitySlot(slot, model) },
                isVerifyingModels = isVerifyingModels,
                verifyingMediaSlot = verifyingMediaSlot,
                mediaSlotErrors = mediaSlotErrors,
                verifyProgress = verifyProgress,
                onReVerifyAllModels = { settingsVm.reVerifyAllModels() },
                onVerifyMediaSlot = { slot -> settingsVm.verifyMediaSlot(slot) },
                onPipelineModeChange = { mode -> settingsVm.setVoicePipelineMode(mode) },
                slotHealth = settingsVm.slotHealth.collectAsStateWithLifecycle().value,
                onSaveLockedSlot = { slotType, pid, mid, vid -> settingsVm.saveLockedSlot(slotType, pid, mid, vid) },
                onVerifySlot = { slotType -> settingsVm.verifyLockedSlot(slotType) },
                onFetchModelsForProvider = { prov -> settingsVm.discoverModelsForProvider(prov) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_INTELLIGENCE) {
            IntelligenceSettingsScreen(
                settings = settings,
                memories = memories,
                skills = skills,
                docs = docs,
                onUpdateSettings = { settingsVm.updateSettings(it) },
                onSaveMemory = { l, v -> settingsVm.saveMemory(l, v) },
                onUpdateMemory = { id, l, v -> settingsVm.updateMemory(id, l, v) },
                onDeleteMemory = { settingsVm.deleteMemory(it) },
                onClearMemories = { settingsVm.clearMemories() },
                onToggleSkill = { id, en -> settingsVm.setSkillEnabled(id, en) },
                onImportCustomSkill = { n, d, h -> settingsVm.importCustomSkill(n, d, h) },
                onDeleteCustomSkill = { settingsVm.deleteCustomSkill(it) },
                onImportDocUri = { uri -> settingsVm.importKnowledgeUri(context, uri) },
                onDeleteDoc = { settingsVm.deleteKnowledgeDoc(it) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_VISION) {
            VisionSettingsScreen(
                settings = settings,
                onUpdate = { settingsVm.updateSettings(it) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_BACKUP) {
            LaunchedEffect(Unit) { settingsVm.refreshBackupSummary() }
            BackupSettingsScreen(
                settings = settings,
                summary = backupSummary,
                stagedImport = stagedImport,
                onUpdateSettings = { settingsVm.updateSettings(it) },
                onFolderPicked = { settingsVm.setBackupFolder(it) },
                onExportAll = { settingsVm.exportAllBackup() },
                onStageImport = { settingsVm.stageImportArchive(it) },
                onConfirmImport = { settingsVm.confirmStagedImport() },
                onDismissImport = { settingsVm.dismissStagedImport() },
                onBack = { navController.popBackStack() }
            )
        }
    }
}
