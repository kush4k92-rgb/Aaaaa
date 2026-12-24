package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.db.ProjectEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.PendingAttachment
import com.example.ui.components.CircularProgressRing
import com.example.ui.components.HudIconButton
import com.example.ui.components.JarvisCard
import com.example.ui.components.ReactorHudCanvas
import com.example.ui.components.ReactorStyle
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.components.TechnicalGridBackground
import com.example.ui.theme.JarvisTheme

/**
 * STRICTLY LOCKED Home Screen matching the exact attached visual hierarchy:
 * 1. Top App Bar (Menu | JARVIS [2.0] | History, Settings) — NO subtitle, NO bell
 * 2. Hero Reactor Section over subtle technical grid + Status Pill + Helper line
 * 3. Unified Input Bar (+ | Ask JARVIS or speak... | dynamic Send ONLY when text entered) — NO duplicate mic/vision
 * 4. Consolidated App Control & System Tools Card (4-col icon row + footer)
 * 5. Two Side-by-Side Summary Cards (Recent Projects | Active Tasks with progress ring)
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
    resolveName: (android.net.Uri) -> String,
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
            val label = resolveName(uri)
            onAttachPicked(PendingAttachment(label = label, uri = uri.toString(), mimeType = mime))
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

    val pendingTaskCount = tasks.count { !it.isCompleted }
    val completedTaskCount = tasks.count { it.isCompleted }
    val completionRatio = if (tasks.isEmpty()) 0f else completedTaskCount.toFloat() / tasks.size.toFloat()
    val completionPct = (completionRatio * 100f).toInt()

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
            // 1. Top App Bar — Menu | JARVIS [2.0] (NO subtitle) | History + Settings (NO bell)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudIconButton(
                    icon = Icons.Rounded.Menu,
                    contentDescription = stringResource(R.string.cd_menu),
                    onClick = onOpenDrawer,
                    testTag = "home_menu_button"
                )
                Spacer(modifier = Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.jarvis_brand),
                        style = MaterialTheme.typography.headlineSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .border(
                                width = 1.dp,
                                color = colors.accent.copy(alpha = 0.8f),
                                shape = RoundedCornerShape(50)
                            )
                            .background(colors.accent.copy(alpha = 0.08f), RoundedCornerShape(50))
                            .padding(horizontal = 9.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.jarvis_version),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accent,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                HudIconButton(
                    icon = Icons.Outlined.History,
                    contentDescription = stringResource(R.string.cd_history),
                    onClick = onOpenHistory,
                    testTag = "home_history_button"
                )
                HudIconButton(
                    icon = Icons.Outlined.Settings,
                    contentDescription = stringResource(R.string.cd_settings),
                    onClick = onOpenSettings,
                    testTag = "home_settings_button"
                )
            }

            // 2. Hero Reactor Section over subtle technical grid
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

            // Pending attachment pill if user attached a file
            AnimatedVisibility(visible = pendingAttachment != null) {
                pendingAttachment?.let { att ->
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(colors.raised)
                            .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(50))
                            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = att.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp)
                        )
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clickable { onAttachPicked(null) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Remove attachment",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // 3. Unified Input Bar (+ | Ask JARVIS or speak... | dynamic Send ONLY when text entered)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, colors.border)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(48.dp)
                            .testTag("home_attach_button")
                            .clickable {
                                attachmentLauncher.launch(arrayOf("*/*"))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(colors.raised)
                                .border(1.dp, colors.border, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = stringResource(R.string.cd_attach),
                                tint = colors.textPrimary,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (promptText.isEmpty()) {
                            Text(
                                text = stringResource(R.string.input_placeholder),
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.textSecondary
                            )
                        }
                        BasicTextField(
                            value = promptText,
                            onValueChange = { promptText = it },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.textPrimary),
                            singleLine = true,
                            cursorBrush = SolidColor(colors.accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    if (promptText.isNotBlank() || pendingAttachment != null) {
                                        onSendPrompt(promptText)
                                        promptText = ""
                                    }
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_prompt_input")
                        )
                    }

                    // Send icon shown dynamically ONLY when text is entered (or attachment exists)
                    AnimatedVisibility(visible = promptText.isNotBlank() || pendingAttachment != null) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(48.dp)
                                .testTag("home_send_button")
                                .clickable {
                                    onSendPrompt(promptText)
                                    promptText = ""
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(colors.accent),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = stringResource(R.string.cd_send),
                                    tint = colors.background,
                                    modifier = Modifier.size(17.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(if (compact) 12.dp else 16.dp))

            // 4. Consolidated "App Control & System Tools" Card
            JarvisCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .testTag("home_control_card"),
                onClick = { onOpenToolsHub(0) }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = if (compact) 12.dp else 16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        ControlQuickTile(
                            icon = Icons.Rounded.GridView,
                            label = "App Launcher",
                            highlight = true,
                            onClick = { onOpenToolsHub(0) },
                            modifier = Modifier.weight(1f).testTag("tile_app_launcher")
                        )
                        ControlQuickTile(
                            icon = Icons.Outlined.Smartphone,
                            label = "Phone Controls",
                            highlight = false,
                            onClick = { onOpenToolsHub(1) },
                            modifier = Modifier.weight(1f).testTag("tile_phone_controls")
                        )
                        ControlQuickTile(
                            icon = Icons.Rounded.Memory,
                            label = "AI Brain",
                            highlight = false,
                            onClick = onOpenAiBrain,
                            modifier = Modifier.weight(1f).testTag("tile_ai_brain")
                        )
                        ControlQuickTile(
                            icon = Icons.Rounded.WorkspacePremium,
                            label = "Skills status",
                            subtitle = "$activeSkillsCount active",
                            highlight = false,
                            onClick = onOpenSkills,
                            modifier = Modifier.weight(1f).testTag("tile_skills_status")
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.border.copy(alpha = 0.7f))
                    )

                    Spacer(modifier = Modifier.height(11.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.app_control_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.textPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.app_control_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "Open App Control",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(if (compact) 10.dp else 14.dp))

            // 5. Two Side-by-Side Summary Cards (Recent Projects | Active Tasks)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Left Card: Recent Projects
                JarvisCard(
                    modifier = Modifier
                        .weight(1f)
                        .height(if (compact) 128.dp else 142.dp)
                        .testTag("home_projects_card"),
                    onClick = onOpenProjects
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.recent_projects),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.textPrimary,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "Open projects",
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (projects.size == 1) "1 Project" else "${projects.size} Projects",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary
                            )
                        }

                        if (projects.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.raised.copy(alpha = 0.7f))
                                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                                    .padding(vertical = 12.dp, horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No projects yet",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.textSecondary
                                )
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                projects.take(3).forEach { p ->
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(42.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(colors.raised)
                                            .border(1.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(8.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = p.studioType.take(3),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.accent,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Right Card: Active Tasks
                JarvisCard(
                    modifier = Modifier
                        .weight(1f)
                        .height(if (compact) 128.dp else 142.dp)
                        .testTag("home_tasks_card"),
                    onClick = onOpenTasks
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.active_tasks),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.textPrimary,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "Open tasks",
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "$pendingTaskCount Pending",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary
                            )
                        }

                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressRing(
                                progress = completionRatio,
                                size = 54.dp,
                                strokeWidth = 5.dp,
                                centerLabel = "$completionPct%"
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ControlQuickTile(
    icon: ImageVector,
    label: String,
    highlight: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null
) {
    val colors = JarvisTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(if (highlight) colors.accent.copy(alpha = 0.14f) else colors.raised)
                .border(
                    width = 1.dp,
                    color = if (highlight) colors.accent.copy(alpha = 0.72f) else colors.border,
                    shape = RoundedCornerShape(13.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlight) colors.accent else colors.textSecondary,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = colors.textPrimary,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.success,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
        }
    }
}
