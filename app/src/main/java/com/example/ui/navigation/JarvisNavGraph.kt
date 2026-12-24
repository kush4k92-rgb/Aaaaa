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
import com.example.data.prefs.SpeechLanguage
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
    val streamingPreview by chatVm.streamingPreview.collectAsStateWithLifecycle()
    val isMuted by chatVm.isMuted.collectAsStateWithLifecycle()
    val isSpeakerOn by chatVm.isSpeakerOn.collectAsStateWithLifecycle()
    val pendingLaunch by chatVm.pendingLaunch.collectAsStateWithLifecycle()
    val pendingAttachment by chatVm.pendingAttachment.collectAsStateWithLifecycle()

    val projects by workspaceVm.projects.collectAsStateWithLifecycle()
    val tasks by workspaceVm.tasks.collectAsStateWithLifecycle()
    val artifacts by workspaceVm.studioArtifacts.collectAsStateWithLifecycle()
    val installedApps by workspaceVm.installedApps.collectAsStateWithLifecycle()
    val torchEnabled by workspaceVm.torchEnabled.collectAsStateWithLifecycle()
    val mediaVolume by workspaceVm.mediaVolume.collectAsStateWithLifecycle()

    val providers by settingsVm.providers.collectAsStateWithLifecycle()
    val memories by settingsVm.memories.collectAsStateWithLifecycle()
    val skills by settingsVm.skills.collectAsStateWithLifecycle()
    val docs by settingsVm.knowledgeDocs.collectAsStateWithLifecycle()
    val availableVoices by settingsVm.availableVoices.collectAsStateWithLifecycle()
    val ttsReady by settingsVm.ttsReady.collectAsStateWithLifecycle()
    val backupSummary by settingsVm.backupSummary.collectAsStateWithLifecycle()
    val stagedImport by settingsVm.stagedImport.collectAsStateWithLifecycle()

    NavHost(navController = navController, startDestination = JarvisRoutes.HOME) {
        composable(JarvisRoutes.HOME) {
            HomeScreen(
                settings = settings,
                sessionState = sessionState,
                audioLevel = audioLevel,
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
                resolveName = { uri -> chatVm.resolveDisplayName(context, uri) }
            )
        }

        composable(JarvisRoutes.CHAT) {
            ChatScreen(
                messages = messages,
                sessionState = sessionState,
                partialTranscript = partialTranscript,
                streamingPreview = streamingPreview,
                isMuted = isMuted,
                isSpeakerOn = isSpeakerOn,
                pendingLaunch = pendingLaunch,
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
                onNewChat = { chatVm.startNewChat() },
                onOpenHistory = { navigateSingleTop(JarvisRoutes.RECENT_CHATS) },
                onAttachPicked = { chatVm.setPendingAttachment(it) },
                resolveName = { uri -> chatVm.resolveDisplayName(context, uri) }
            )
        }

        composable(JarvisRoutes.VISION) {
            VisionScreen(
                settings = settings,
                sessionState = sessionState,
                onAskVision = { question, ctxNote ->
                    chatVm.submitUserInput(question, sourceMode = "VISION", visionContext = ctxNote)
                    navigateSingleTop(JarvisRoutes.CHAT)
                },
                onToggleVoice = onTriggerVoice
            )
        }

        composable(JarvisRoutes.STUDIOS) {
            StudiosScreen(
                artifacts = artifacts,
                onGenerateWithProvider = { p, sys -> workspaceVm.generateWithActiveProvider(p, sys) },
                onSpeakText = { txt ->
                    val activeProv = providers.firstOrNull { it.isDefault } ?: providers.firstOrNull()
                    chatVm.speechController.speak(
                        text = txt,
                        voiceId = settings.selectedVoiceId,
                        rate = settings.speechRate,
                        pitch = settings.speechPitch,
                        languageTag = SpeechLanguage.fromName(settings.speechLanguage).localeTag,
                        activeProvider = activeProv
                    )
                },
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
                onRefreshApps = { workspaceVm.refreshInstalledApps() },
                onLaunchApp = { workspaceVm.launchApp(it) },
                onToggleTorch = { workspaceVm.toggleTorch() },
                onSetVolume = { workspaceVm.setMediaVolume(it) },
                onOpenSetting = { workspaceVm.openSystemSetting(it) },
                onToggleSkill = { id, en -> settingsVm.setSkillEnabled(id, en) }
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
                onOpenDestination = { navigateSingleTop(it) },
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
            VoiceSettingsScreen(
                settings = settings,
                availableVoices = availableVoices,
                ttsReady = ttsReady,
                onUpdate = { settingsVm.updateSettings(it) },
                onPreviewVoice = { settingsVm.previewVoice(it) },
                onReset = { settingsVm.resetVoice() },
                onBack = { navController.popBackStack() }
            )
        }

        composable(JarvisRoutes.SETTINGS_PROVIDERS) {
            ProvidersSettingsScreen(
                settings = settings,
                providers = providers,
                onUpdateSettings = { settingsVm.updateSettings(it) },
                onSaveProvider = { id, name, tab, vendor, url, proto, model, free, key, makeDef ->
                    settingsVm.saveProviderProfile(id, name, tab, vendor, url, proto, model, free, key, makeDef)
                },
                onSetDefault = { settingsVm.setDefaultProvider(it) },
                onDeleteProvider = { settingsVm.deleteProvider(it) },
                onCancelDiscovery = { settingsVm.cancelModelDiscovery() },
                onDiscoverModels = { url, proto, key -> settingsVm.discoverModels(url, proto, key) },
                onTestConnection = { url, proto, model, key -> settingsVm.testProviderConnection(url, proto, model, key) },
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
