package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.JarvisViewModel
import com.example.ui.components.JarvisBottomBar
import com.example.ui.components.JarvisDrawerContent
import com.example.ui.navigation.JarvisRoutes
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
import com.example.ui.theme.AccentPreset
import com.example.ui.theme.JarvisAppTheme
import com.example.ui.theme.JarvisTheme
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            JarvisRoot()
        }
    }
}

@Composable
private fun JarvisRoot(vm: JarvisViewModel = viewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val threads by vm.threads.collectAsStateWithLifecycle()
    val messages by vm.activeMessages.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val providers by vm.providers.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val docs by vm.knowledgeDocs.collectAsStateWithLifecycle()
    val artifacts by vm.studioArtifacts.collectAsStateWithLifecycle()
    val sessionState by vm.sessionState.collectAsStateWithLifecycle()
    val audioLevel by vm.audioLevel.collectAsStateWithLifecycle()
    val partialTranscript by vm.partialTranscript.collectAsStateWithLifecycle()
    val availableVoices by vm.availableVoices.collectAsStateWithLifecycle()
    val ttsReady by vm.ttsReady.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    val torchEnabled by vm.torchEnabled.collectAsStateWithLifecycle()
    val mediaVolume by vm.mediaVolume.collectAsStateWithLifecycle()
    val pendingAttachment by vm.pendingAttachment.collectAsStateWithLifecycle()
    val bannerMessage by vm.bannerMessage.collectAsStateWithLifecycle()
    val backupSummary by vm.backupSummary.collectAsStateWithLifecycle()
    val stagedImport by vm.stagedImport.collectAsStateWithLifecycle()

    val context = LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: JarvisRoutes.HOME

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var toolsInitialTab by remember { mutableIntStateOf(0) }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            vm.toggleReactorVoice(hasMicPermission = true) {}
        } else {
            vm.showBanner("Microphone permission is required for live voice input.")
        }
    }

    val triggerVoice = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        vm.toggleReactorVoice(hasMicPermission = granted) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(bannerMessage) {
        bannerMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.clearBanner()
        }
    }

    val topLevelTabs = remember {
        setOf(
            JarvisRoutes.HOME,
            JarvisRoutes.CHAT,
            JarvisRoutes.VISION,
            JarvisRoutes.STUDIOS,
            JarvisRoutes.TOOLS,
            JarvisRoutes.PROFILE
        )
    }

    JarvisAppTheme(
        themeMode = ThemeMode.fromName(settings.themeMode),
        accentPreset = AccentPreset.fromName(settings.accentPreset),
        textScale = settings.textScale
    ) {
        val navigateSingleTop: (String) -> Unit = { route ->
            navController.navigate(route) {
                launchSingleTop = true
            }
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                JarvisDrawerContent(
                    currentRoute = currentRoute,
                    onNavigate = { route ->
                        scope.launch { drawerState.close() }
                        navigateSingleTop(route)
                    },
                    onNewChat = {
                        scope.launch { drawerState.close() }
                        vm.startNewChat()
                        navigateSingleTop(JarvisRoutes.CHAT)
                    }
                )
            }
        ) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = JarvisTheme.colors.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    if (currentRoute in topLevelTabs) {
                        JarvisBottomBar(
                            currentRoute = currentRoute,
                            onNavigate = { route ->
                                navController.navigate(route) {
                                    popUpTo(JarvisRoutes.HOME) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }
                }
            ) { innerPadding ->
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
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
                                onOpenDrawer = { scope.launch { drawerState.open() } },
                                onOpenHistory = { navigateSingleTop(JarvisRoutes.RECENT_CHATS) },
                                onOpenSettings = { navigateSingleTop(JarvisRoutes.SETTINGS_HUB) },
                                onReactorTap = triggerVoice,
                                onSendPrompt = { text ->
                                    vm.submitUserInput(text, sourceMode = "TEXT")
                                    navigateSingleTop(JarvisRoutes.CHAT)
                                },
                                onAttachPicked = { vm.setPendingAttachment(it) },
                                onOpenToolsHub = { initial ->
                                    toolsInitialTab = initial
                                    navigateSingleTop(JarvisRoutes.TOOLS)
                                },
                                onOpenAiBrain = { navigateSingleTop(JarvisRoutes.SETTINGS_PROVIDERS) },
                                onOpenSkills = {
                                    toolsInitialTab = 2
                                    navigateSingleTop(JarvisRoutes.TOOLS)
                                },
                                onOpenProjects = { navigateSingleTop(JarvisRoutes.PROJECTS) },
                                onOpenTasks = { navigateSingleTop(JarvisRoutes.TASKS) },
                                resolveName = { uri -> vm.resolveDisplayName(context, uri) }
                            )
                        }

                        composable(JarvisRoutes.CHAT) {
                            ChatScreen(
                                messages = messages,
                                sessionState = sessionState,
                                partialTranscript = partialTranscript,
                                pendingAttachment = pendingAttachment,
                                onSend = { vm.submitUserInput(it, sourceMode = "TEXT") },
                                onToggleVoice = triggerVoice,
                                onInterrupt = { vm.speechController.interrupt() },
                                onNewChat = { vm.startNewChat() },
                                onOpenHistory = { navigateSingleTop(JarvisRoutes.RECENT_CHATS) },
                                onAttachPicked = { vm.setPendingAttachment(it) },
                                resolveName = { uri -> vm.resolveDisplayName(context, uri) }
                            )
                        }

                        composable(JarvisRoutes.VISION) {
                            VisionScreen(
                                settings = settings,
                                sessionState = sessionState,
                                onAskVision = { question, ctxNote ->
                                    vm.submitUserInput(question, sourceMode = "VISION", visionContext = ctxNote)
                                    navigateSingleTop(JarvisRoutes.CHAT)
                                },
                                onToggleVoice = triggerVoice
                            )
                        }

                        composable(JarvisRoutes.STUDIOS) {
                            StudiosScreen(
                                artifacts = artifacts,
                                onGenerateWithProvider = { p, sys -> vm.generateWithActiveProvider(p, sys) },
                                onSpeakText = { txt ->
                                    vm.speechController.speak(
                                        text = txt,
                                        voiceId = settings.selectedVoiceId,
                                        rate = settings.speechRate,
                                        pitch = settings.speechPitch
                                    )
                                },
                                onSaveProject = { title, type, desc, ui, full ->
                                    vm.saveProject(title, type, desc, ui, full)
                                },
                                onSaveArtifact = { type, mode, title, prompt, out ->
                                    vm.saveStudioArtifact(type, mode, title, prompt, out)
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
                                onRefreshApps = { vm.refreshInstalledApps() },
                                onLaunchApp = { vm.launchApp(it) },
                                onToggleTorch = { vm.toggleTorch() },
                                onSetVolume = { vm.setMediaVolume(it) },
                                onOpenSetting = { vm.openSystemSetting(it) },
                                onToggleSkill = { id, en -> vm.setSkillEnabled(id, en) }
                            )
                        }

                        composable(JarvisRoutes.PROFILE) {
                            ProfileScreen(
                                settings = settings,
                                projectCount = projects.size,
                                taskCount = tasks.size,
                                providerCount = providers.size,
                                memoryCount = memories.size,
                                onUpdateName = { name -> vm.updateSettings { it.copy(userDisplayName = name) } },
                                onOpenSettings = { navigateSingleTop(JarvisRoutes.SETTINGS_HUB) },
                                onOpenPermissions = { navigateSingleTop(JarvisRoutes.PERMISSIONS) }
                            )
                        }

                        composable(JarvisRoutes.RECENT_CHATS) {
                            RecentChatsScreen(
                                threads = threads,
                                activeThreadId = settings.activeThreadId,
                                onSelect = { id ->
                                    vm.selectThread(id)
                                    navigateSingleTop(JarvisRoutes.CHAT)
                                },
                                onNewChat = {
                                    vm.startNewChat()
                                    navigateSingleTop(JarvisRoutes.CHAT)
                                },
                                onDelete = { vm.deleteThread(it) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.PROJECTS) {
                            ProjectsScreen(
                                projects = projects,
                                onAddProject = { t, st, d -> vm.saveProject(t, st, d) },
                                onDeleteProject = { vm.deleteProject(it) },
                                onOpenStudios = { navigateSingleTop(JarvisRoutes.STUDIOS) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.TASKS) {
                            TasksScreen(
                                tasks = tasks,
                                onAddTask = { vm.addTask(it) },
                                onToggleTask = { vm.toggleTask(it) },
                                onDeleteTask = { vm.deleteTask(it) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.PERMISSIONS) {
                            PermissionsScreen(
                                settings = settings,
                                onOpenAppSettings = { vm.openSystemSetting("app_details") },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.HELP_ABOUT) {
                            HelpAboutScreen(onBack = { navController.popBackStack() })
                        }

                        // Settings Hub + 6 exact destinations
                        composable(JarvisRoutes.SETTINGS_HUB) {
                            SettingsHubScreen(
                                onOpenDestination = { navigateSingleTop(it) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_APPEARANCE) {
                            AppearanceSettingsScreen(
                                settings = settings,
                                onUpdate = { vm.updateSettings(it) },
                                onReset = { vm.resetAppearance() },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_VOICE) {
                            VoiceSettingsScreen(
                                settings = settings,
                                availableVoices = availableVoices,
                                ttsReady = ttsReady,
                                onUpdate = { vm.updateSettings(it) },
                                onPreviewVoice = { vm.previewVoice(it) },
                                onReset = { vm.resetVoice() },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_PROVIDERS) {
                            ProvidersSettingsScreen(
                                settings = settings,
                                providers = providers,
                                onUpdateSettings = { vm.updateSettings(it) },
                                onSaveProvider = { id, name, tab, vendor, url, proto, model, free, key, makeDef ->
                                    vm.saveProviderProfile(id, name, tab, vendor, url, proto, model, free, key, makeDef)
                                },
                                onSetDefault = { vm.setDefaultProvider(it) },
                                onDeleteProvider = { vm.deleteProvider(it) },
                                onDiscoverModels = { url, proto, key -> vm.discoverModels(url, proto, key) },
                                onTestConnection = { url, proto, model, key -> vm.testProviderConnection(url, proto, model, key) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_INTELLIGENCE) {
                            IntelligenceSettingsScreen(
                                settings = settings,
                                memories = memories,
                                skills = skills,
                                docs = docs,
                                onUpdateSettings = { vm.updateSettings(it) },
                                onSaveMemory = { l, v -> vm.saveMemory(l, v) },
                                onDeleteMemory = { vm.deleteMemory(it) },
                                onClearMemories = { vm.clearMemories() },
                                onToggleSkill = { id, en -> vm.setSkillEnabled(id, en) },
                                onImportCustomSkill = { n, d, h -> vm.importCustomSkill(n, d, h) },
                                onDeleteCustomSkill = { vm.deleteCustomSkill(it) },
                                onImportDocUri = { uri -> vm.importKnowledgeUri(context, uri) },
                                onDeleteDoc = { vm.deleteKnowledgeDoc(it) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_VISION) {
                            VisionSettingsScreen(
                                settings = settings,
                                onUpdate = { vm.updateSettings(it) },
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable(JarvisRoutes.SETTINGS_BACKUP) {
                            LaunchedEffect(Unit) { vm.refreshBackupSummary() }
                            BackupSettingsScreen(
                                settings = settings,
                                summary = backupSummary,
                                stagedImport = stagedImport,
                                onUpdateSettings = { vm.updateSettings(it) },
                                onFolderPicked = { vm.setBackupFolder(it) },
                                onExportAll = { vm.exportAllBackup() },
                                onStageImport = { vm.stageImportArchive(it) },
                                onConfirmImport = { vm.confirmStagedImport() },
                                onDismissImport = { vm.dismissStagedImport() },
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }
    }
}
