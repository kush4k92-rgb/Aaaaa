package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.db.ProjectEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.PendingAttachment
import com.example.ui.components.HomeControlCard
import com.example.ui.components.HomeInputBar
import com.example.ui.components.HomeSummaryCards
import com.example.ui.components.HomeTopBar
import com.example.ui.components.ReactorHudCanvas
import com.example.ui.components.ReactorStyle
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.components.TechnicalGridBackground
import com.example.ui.theme.JarvisTheme

/**
 * STRICTLY LOCKED Home Screen preserving the exact visual hierarchy:
 * Top Bar -> Hero Reactor + Status Pill + Helper -> Input Bar -> Control Card -> 2 Summary Cards.
 */
@Composable
fun HomeScreen(
    settings: JarvisSettings,
    sessionState: SessionVisualState,
    audioLevel: Float,
    projects: List<ProjectEntity>,
    tasks: List<TaskEntity>,
    activeSkillsCount: Int,
    pendingAttachment: PendingAttachment?,
    onOpenDrawer: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSettings: () -> Unit,
    onReactorTap: () -> Unit,
    onSendPrompt: (String) -> Unit,
    onAttachPicked: (PendingAttachment?) -> Unit,
    onOpenToolsHub: (initialSection: Int) -> Unit,
    onOpenAiBrain: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenProjects: () -> Unit,
    onOpenTasks: () -> Unit,
    resolveName: (Uri) -> String,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var promptText by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()
    val context = LocalContext.current

    val attachmentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            onAttachPicked(PendingAttachment(label = resolveName(uri), uri = uri.toString(), mimeType = mime))
        }
    }

    val statusDotColor = when (sessionState) {
        SessionVisualState.ERROR -> colors.error
        SessionVisualState.SPEAKING -> colors.success
        SessionVisualState.THINKING, SessionVisualState.EXECUTING, SessionVisualState.UNDERSTANDING -> colors.warning
        SessionVisualState.PAUSED, SessionVisualState.ENDED, SessionVisualState.INTERRUPTED -> colors.textSecondary
        else -> colors.accent
    }

    val statusLabel = when (sessionState) {
        SessionVisualState.IDLE -> stringResource(R.string.status_ready)
        SessionVisualState.LISTENING -> stringResource(R.string.status_listening)
        SessionVisualState.TRANSCRIBING -> stringResource(R.string.status_transcribing)
        SessionVisualState.UNDERSTANDING -> stringResource(R.string.status_understanding)
        SessionVisualState.THINKING -> stringResource(R.string.status_thinking)
        SessionVisualState.EXECUTING -> stringResource(R.string.status_executing)
        SessionVisualState.SPEAKING -> stringResource(R.string.status_speaking)
        SessionVisualState.INTERRUPTED -> stringResource(R.string.status_interrupted)
        SessionVisualState.PAUSED -> stringResource(R.string.status_paused)
        SessionVisualState.ERROR -> stringResource(R.string.status_error)
        SessionVisualState.ENDED -> stringResource(R.string.status_ended)
    }

    val compact = settings.compactLayout

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .widthIn(max = 600.dp)
                .align(Alignment.TopCenter),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            HomeTopBar(
                compact = compact,
                onOpenDrawer = onOpenDrawer,
                onOpenHistory = onOpenHistory,
                onOpenSettings = onOpenSettings
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (compact) 256.dp else 296.dp),
                contentAlignment = Alignment.Center
            ) {
                TechnicalGridBackground(modifier = Modifier.fillMaxSize())
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    ReactorHudCanvas(
                        state = sessionState,
                        style = ReactorStyle.fromName(settings.reactorStyle),
                        animationEnabled = settings.animationEnabled,
                        intensity = settings.animationIntensity,
                        reduceMotion = settings.reduceMotion,
                        audioLevel = audioLevel,
                        contentDescriptionText = stringResource(R.string.cd_reactor),
                        onClick = onReactorTap,
                        modifier = Modifier
                            .size(if (compact) 196.dp else 224.dp)
                            .testTag("home_reactor_button")
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    StatusPill(
                        label = statusLabel,
                        dotColor = statusDotColor,
                        onClick = onReactorTap,
                        modifier = Modifier.testTag("home_status_pill")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.home_helper),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Spacer(modifier = Modifier.height(if (compact) 10.dp else 14.dp))

            HomeInputBar(
                promptText = promptText,
                onPromptChange = { promptText = it },
                pendingAttachment = pendingAttachment,
                onAttachClick = { attachmentLauncher.launch(arrayOf("*/*")) },
                onClearAttachment = { onAttachPicked(null) },
                onSendClick = {
                    onSendPrompt(promptText)
                    promptText = ""
                }
            )

            Spacer(modifier = Modifier.height(if (compact) 12.dp else 16.dp))

            HomeControlCard(
                compact = compact,
                activeSkillsCount = activeSkillsCount,
                onOpenToolsHub = onOpenToolsHub,
                onOpenAiBrain = onOpenAiBrain,
                onOpenSkills = onOpenSkills
            )

            Spacer(modifier = Modifier.height(if (compact) 10.dp else 14.dp))

            HomeSummaryCards(
                compact = compact,
                projects = projects,
                tasks = tasks,
                onOpenProjects = onOpenProjects,
                onOpenTasks = onOpenTasks
            )

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
