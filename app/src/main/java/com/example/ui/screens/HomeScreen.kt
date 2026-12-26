package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.db.ProjectEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.PendingAttachment
import com.example.ui.components.HomeInputBar
import com.example.ui.components.HomeTopBar
import com.example.ui.components.ReactorHudCanvas
import com.example.ui.components.ReactorStyle
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.components.TechnicalGridBackground
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.PreservedPendingRequest

/**
 * Ultra-clean minimalist Home Screen in Dark Navy (#080E1A) + Neon Cyan (#32DFF5):
 * Top Bar -> Centered Hero Animated Reactor + Status Pill + Helper -> Anchored Unified Input Bar.
 * Tools, Recent Projects, and Active Tasks live cleanly in Settings -> Tools and the Drawer.
 */
@Composable
fun HomeScreen(
    settings: JarvisSettings,
    sessionState: SessionVisualState,
    audioLevel: Float,
    transientStatusMessage: String? = null,
    errorReason: String? = null,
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
    preservedRequest: PreservedPendingRequest? = null,
    onRetryPreservedRequest: () -> Unit = {},
    onDismissPreservedRequest: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var promptText by remember { mutableStateOf("") }
    val context = LocalContext.current

    val attachmentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            onAttachPicked(PendingAttachment(label = resolveName(uri), uri = uri.toString(), mimeType = mime))
        }
    }

    val isCalmWarningMessage = !transientStatusMessage.isNullOrBlank() && (
        transientStatusMessage.contains("api busy", ignoreCase = true) ||
            transientStatusMessage.contains("resuming", ignoreCase = true) ||
            transientStatusMessage.contains("no speech", ignoreCase = true) ||
            transientStatusMessage.contains("didn't hear", ignoreCase = true)
        )

    val showingTransientReason = !transientStatusMessage.isNullOrBlank() &&
        (sessionState == SessionVisualState.IDLE ||
            sessionState == SessionVisualState.ERROR ||
            isCalmWarningMessage)

    val statusDotColor = when {
        isCalmWarningMessage -> colors.warning
        showingTransientReason -> colors.error
        sessionState == SessionVisualState.ERROR -> colors.error
        sessionState == SessionVisualState.SPEAKING -> colors.success
        sessionState == SessionVisualState.THINKING || sessionState == SessionVisualState.EXECUTING || sessionState == SessionVisualState.UNDERSTANDING || sessionState == SessionVisualState.RECONNECTING -> colors.warning
        sessionState == SessionVisualState.PAUSED || sessionState == SessionVisualState.ENDED || sessionState == SessionVisualState.STOPPED || sessionState == SessionVisualState.INTERRUPTED -> colors.textSecondary
        else -> colors.accent
    }

    val statusLabel = if (showingTransientReason) {
        transientStatusMessage
    } else {
        when (sessionState) {
            SessionVisualState.IDLE -> stringResource(R.string.status_ready)
            SessionVisualState.CONNECTING -> "CONNECTING..."
            SessionVisualState.READY -> stringResource(R.string.status_ready)
            SessionVisualState.LISTENING -> stringResource(R.string.status_listening)
            SessionVisualState.TRANSCRIBING -> stringResource(R.string.status_transcribing)
            SessionVisualState.UNDERSTANDING -> stringResource(R.string.status_understanding)
            SessionVisualState.THINKING -> stringResource(R.string.status_thinking)
            SessionVisualState.EXECUTING -> stringResource(R.string.status_executing)
            SessionVisualState.SPEAKING -> stringResource(R.string.status_speaking)
            SessionVisualState.RECONNECTING -> "RECONNECTING..."
            SessionVisualState.INTERRUPTED -> stringResource(R.string.status_interrupted)
            SessionVisualState.PAUSED -> stringResource(R.string.status_paused)
            SessionVisualState.ERROR -> stringResource(R.string.status_error)
            SessionVisualState.ENDED, SessionVisualState.STOPPED -> stringResource(R.string.status_ended)
        }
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
                .widthIn(max = 600.dp)
                .align(Alignment.Center),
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
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                TechnicalGridBackground(modifier = Modifier.fillMaxSize())
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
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
                            .size(if (compact) 232.dp else 268.dp)
                            .testTag("home_reactor_button")
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    StatusPill(
                        label = statusLabel,
                        dotColor = statusDotColor,
                        onClick = onReactorTap,
                        modifier = Modifier.testTag("home_status_pill")
                    )
                    if (sessionState == SessionVisualState.ERROR && !errorReason.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = errorReason.replace(Regex("\\s+"), " ").trim(),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error.copy(alpha = 0.9f),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(horizontal = 24.dp)
                                .testTag("home_error_reason")
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.home_helper),
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.textSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (compact) 12.dp else 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (preservedRequest != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.warning.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                            .testTag("home_preserved_request_banner"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Last request failed",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.warning,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = preservedRequest.userText.ifBlank { preservedRequest.failureReason },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Button(
                            onClick = onRetryPreservedRequest,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("home_retry_preserved_btn")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Retry", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("home_dismiss_preserved_btn")
                                .clickable(onClick = onDismissPreservedRequest),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Dismiss failed request",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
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
            }
        }
    }
}
