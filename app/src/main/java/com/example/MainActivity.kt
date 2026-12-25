package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.components.JarvisBottomBar
import com.example.ui.components.JarvisDrawerContent
import com.example.ui.navigation.JarvisNavGraph
import com.example.ui.navigation.JarvisRoutes
import com.example.ui.theme.AccentPreset
import com.example.ui.theme.JarvisAppTheme
import com.example.ui.theme.JarvisTheme
import com.example.ui.theme.ThemeMode
import com.example.ui.vm.ChatSessionViewModel
import com.example.ui.vm.SettingsViewModel
import com.example.ui.vm.WorkspaceViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF080E1A.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF080E1A.toInt())
        )
        setContent {
            JarvisRoot()
        }
    }
}

@Composable
private fun JarvisRoot(
    chatVm: ChatSessionViewModel = viewModel(),
    workspaceVm: WorkspaceViewModel = viewModel(),
    settingsVm: SettingsViewModel = viewModel()
) {
    val settings by settingsVm.settings.collectAsStateWithLifecycle()
    val bannerMessage by chatVm.bannerMessage.collectAsStateWithLifecycle()
    val workspaceToast by workspaceVm.statusToast.collectAsStateWithLifecycle()
    val settingsToast by settingsVm.settingsToast.collectAsStateWithLifecycle()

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
            chatVm.toggleReactorVoice(hasMicPermission = true) {}
        } else {
            chatVm.speechController.onPermissionRevoked()
            chatVm.showBanner("Microphone permission is required for live voice input.")
        }
    }

    val triggerVoice = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        chatVm.toggleReactorVoice(hasMicPermission = granted) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(bannerMessage) {
        bannerMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            chatVm.clearBanner()
        }
    }
    LaunchedEffect(workspaceToast) {
        workspaceToast?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            workspaceVm.clearToast()
        }
    }
    LaunchedEffect(settingsToast) {
        settingsToast?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            settingsVm.clearToast()
        }
    }

    val topLevelTabs = remember {
        setOf(
            JarvisRoutes.HOME,
            JarvisRoutes.CHAT,
            JarvisRoutes.VISION,
            JarvisRoutes.STUDIOS,
            JarvisRoutes.PROFILE
        )
    }

    JarvisAppTheme(
        themeMode = ThemeMode.fromName(settings.themeMode),
        accentPreset = AccentPreset.fromName(settings.accentPreset),
        textScale = settings.textScale
    ) {
        val view = LocalView.current
        val isDarkTheme = JarvisTheme.colors.isDark
        if (!view.isInEditMode) {
            SideEffect {
                val window = (view.context as? Activity)?.window
                if (window != null) {
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !isDarkTheme
                    controller.isAppearanceLightNavigationBars = !isDarkTheme
                    @Suppress("DEPRECATION")
                    run {
                        val barColor = if (isDarkTheme) 0xFF080E1A.toInt() else 0xFFF2F6FC.toInt()
                        window.statusBarColor = barColor
                        window.navigationBarColor = barColor
                    }
                }
            }
        }
        val navigateToHome: () -> Unit = {
            navController.navigate(JarvisRoutes.HOME) {
                popUpTo(navController.graph.findStartDestination().id) {
                    inclusive = false
                    saveState = false
                }
                launchSingleTop = true
            }
        }
        val navigateSingleTop: (String) -> Unit = { route ->
            if (route == JarvisRoutes.HOME) {
                navigateToHome()
            } else {
                navController.navigate(route) {
                    launchSingleTop = true
                }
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
                        chatVm.startNewChat()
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
                                if (route == JarvisRoutes.HOME) {
                                    navigateToHome()
                                } else {
                                    navController.navigate(route) {
                                        popUpTo(navController.graph.findStartDestination().id) {
                                            inclusive = false
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            }
                        )
                    }
                }
            ) { innerPadding ->
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                    JarvisNavGraph(
                        navController = navController,
                        context = context,
                        chatVm = chatVm,
                        workspaceVm = workspaceVm,
                        settingsVm = settingsVm,
                        toolsInitialTab = toolsInitialTab,
                        onSetToolsInitialTab = { toolsInitialTab = it },
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onTriggerVoice = triggerVoice,
                        navigateSingleTop = navigateSingleTop
                    )
                }
            }
        }
    }
}
