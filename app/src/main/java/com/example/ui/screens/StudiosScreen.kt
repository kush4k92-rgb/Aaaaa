package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.core.tools.ToolResult
import com.example.data.db.StudioArtifactEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.AppWebGenerationResult
import kotlinx.coroutines.launch

/**
 * Exactly 4 AI Studios inside the Studios Bottom Tab:
 * 1. Image Studio (Generate / Edit)
 * 2. Video Studio (Generate / Edit with trim/caption timeline)
 * 3. Audio Studio (Text-to-Speech / Transcribe / Edit Audio)
 * 4. App & Web Studio (App/Web tabs, Design Chat, WebView Preview, Code viewer)
 */
@Composable
fun StudiosScreen(
    settings: JarvisSettings,
    artifacts: List<StudioArtifactEntity>,
    speechState: SessionVisualState,
    speechTranscript: String,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerateWithProvider: suspend (prompt: String, systemHint: String) -> Pair<Boolean, String>,
    onGenerateAppWeb: suspend (isWebBuilder: Boolean, prompt: String) -> AppWebGenerationResult,
    onSpeakStudio: suspend (text: String, useLocalAndroidFallback: Boolean) -> Pair<Boolean, String>,
    onStartStudioVoice: ((String) -> Unit) -> Unit,
    onStopStudioAudio: () -> Unit,
    onSaveProject: (title: String, studioType: String, desc: String, uiCode: String, fullCode: String) -> Unit,
    onSaveArtifact: (studioType: String, mode: String, title: String, prompt: String, outputText: String) -> Unit,
    onExportZip: suspend (title: String, uiCode: String, fullCode: String) -> ToolResult,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var selectedStudio by remember { mutableIntStateOf(0) } // 0=Image, 1=Video, 2=Audio, 3=App&Web

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("AI Studios", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
            Text("4 focused creative workspaces • User API powered", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        }

        AnimatedVisibility(visible = settings.localOnly) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.raised)
                    .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Local Only Mode Active",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "External generation and provider audio calls are blocked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onDisableLocalOnly,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
        }

        // 2x2 Selector grid for the 4 canonical studios
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StudioSelectorTile("Image Studio", Icons.Rounded.Image, selectedStudio == 0, { selectedStudio = 0 }, Modifier.weight(1f).testTag("studio_tab_image"))
            StudioSelectorTile("Video Studio", Icons.Rounded.Movie, selectedStudio == 1, { selectedStudio = 1 }, Modifier.weight(1f).testTag("studio_tab_video"))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StudioSelectorTile("Audio Studio", Icons.Rounded.GraphicEq, selectedStudio == 2, { selectedStudio = 2 }, Modifier.weight(1f).testTag("studio_tab_audio"))
            StudioSelectorTile("App & Web", Icons.Rounded.Code, selectedStudio == 3, { selectedStudio = 3 }, Modifier.weight(1f).testTag("studio_tab_app_web"))
        }

        Spacer(modifier = Modifier.height(16.dp))

        when (selectedStudio) {
            0 -> ImageStudioPanel(onGenerateWithProvider, onSaveProject, onSaveArtifact)
            1 -> VideoStudioPanel(onGenerateWithProvider, onSaveProject, onSaveArtifact)
            2 -> AudioStudioPanel(
                settings = settings,
                speechState = speechState,
                speechTranscript = speechTranscript,
                onDisableLocalOnly = onDisableLocalOnly,
                onOpenProviders = onOpenProviders,
                onGenerate = onGenerateWithProvider,
                onSpeakStudio = onSpeakStudio,
                onStartStudioVoice = onStartStudioVoice,
                onStopStudioAudio = onStopStudioAudio,
                onSaveArtifact = onSaveArtifact
            )
            3 -> AppWebStudioPanel(
                settings = settings,
                onDisableLocalOnly = onDisableLocalOnly,
                onOpenProviders = onOpenProviders,
                onGenerateAppWeb = onGenerateAppWeb,
                onSaveProject = onSaveProject,
                onExportZip = onExportZip
            )
        }

        if (artifacts.isNotEmpty()) {
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                "Saved Studio Outputs (${artifacts.size})",
                style = MaterialTheme.typography.titleSmall,
                color = colors.textPrimary,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            artifacts.take(6).forEach { art ->
                JarvisCard(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("${art.studioType} • ${art.mode} — ${art.title}", style = MaterialTheme.typography.labelLarge, color = colors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(art.outputText.take(220), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioSelectorTile(
    title: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) colors.accent.copy(alpha = 0.14f) else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, title, tint = if (selected) colors.accent else colors.textSecondary, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) colors.accent else colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ImageStudioPanel(
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) } // Generate / Edit
    var prompt by remember { mutableStateOf("") }
    var aspect by remember { mutableStateOf("1:1") }
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            SecondaryTabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Generate", maxLines = 1, softWrap = false) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Edit", maxLines = 1, softWrap = false) })
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text(if (tab == 0) "Image prompt & style" else "Describe edit instructions") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("1:1", "16:9", "9:16", "4:3").forEach { ratio ->
                    val sel = aspect == ratio
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised)
                            .border(1.dp, if (sel) colors.accent else colors.border, RoundedCornerShape(50))
                            .clickable { aspect = ratio }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(ratio, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textSecondary, maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    if (prompt.isNotBlank() && !busy) {
                        busy = true
                        scope.launch {
                            val mode = if (tab == 0) "Generate" else "Edit"
                            val (ok, res) = onGenerate(
                                "Mode: $mode | Aspect: $aspect | Prompt: $prompt",
                                "You are Image Studio prompt director. Produce a detailed art-direction specification, lighting, composition, negative prompt, and SVG concept block."
                            )
                            output = res
                            busy = false
                            if (ok) {
                                onSaveArtifact("IMAGE", mode, prompt.take(30), prompt, res)
                                onSaveProject(prompt.take(28), "IMAGE", "$mode ($aspect)", "", res)
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                else Text(if (tab == 0) "Generate with Provider" else "Run Edit Plan", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            if (output.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(output, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
            }
        }
    }
}

@Composable
private fun VideoStudioPanel(
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) } // Generate / Edit
    var prompt by remember { mutableStateOf("") }
    var caption by remember { mutableStateOf("") }
    var trimStart by remember { mutableFloatStateOf(0f) }
    var trimEnd by remember { mutableFloatStateOf(15f) }
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            SecondaryTabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Generate", maxLines = 1, softWrap = false) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Edit", maxLines = 1, softWrap = false) })
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text(if (tab == 0) "Scene storyboard & motion prompt" else "Edit goal & pacing instructions") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            if (tab == 1) {
                Spacer(modifier = Modifier.height(10.dp))
                Text("Timeline Trim: ${trimStart.toInt()}s → ${trimEnd.toInt()}s", style = MaterialTheme.typography.labelMedium, color = colors.accent)
                Slider(
                    value = trimStart,
                    onValueChange = { if (it < trimEnd - 1f) trimStart = it },
                    valueRange = 0f..59f,
                    colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                )
                Slider(
                    value = trimEnd,
                    onValueChange = { if (it > trimStart + 1f) trimEnd = it },
                    valueRange = 1f..60f,
                    colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                )
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it },
                    label = { Text("Overlay caption text") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    if (prompt.isNotBlank() && !busy) {
                        busy = true
                        scope.launch {
                            val mode = if (tab == 0) "Generate" else "Edit"
                            val (ok, res) = onGenerate(
                                "Video $mode | Trim=${trimStart.toInt()}s-${trimEnd.toInt()}s | Caption=$caption | Prompt: $prompt",
                                "You are Video Studio director. Create a timestamped shot list, camera moves, transitions, and caption cues."
                            )
                            output = res
                            busy = false
                            if (ok) {
                                onSaveArtifact("VIDEO", mode, prompt.take(30), prompt, res)
                                onSaveProject(prompt.take(28), "VIDEO", "$mode ${trimEnd.toInt()}s", "", res)
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                else Text(if (tab == 0) "Generate Shot Plan" else "Apply Edit Script", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            if (output.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(output, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
            }
        }
    }
}

@Composable
private fun AudioStudioPanel(
    settings: JarvisSettings,
    speechState: SessionVisualState,
    speechTranscript: String,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSpeakStudio: suspend (String, Boolean) -> Pair<Boolean, String>,
    onStartStudioVoice: ((String) -> Unit) -> Unit,
    onStopStudioAudio: () -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) } // 0=TTS, 1=Transcribe, 2=Edit Audio
    var textInput by remember { mutableStateOf("") }
    var useLocalTts by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            onStartStudioVoice { captured ->
                textInput = if (textInput.isBlank()) captured else "$textInput\n$captured"
            }
        } else {
            output = "Microphone permission is required to record live speech."
            statusIsError = true
        }
    }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            SecondaryScrollableTabRow(
                selectedTabIndex = tab,
                containerColor = colors.surface,
                contentColor = colors.accent,
                edgePadding = 8.dp
            ) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Text-to-Speech", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Transcribe", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Edit Audio", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(
                    label = speechState.statusPill,
                    dotColor = when (speechState) {
                        SessionVisualState.ERROR -> colors.error
                        SessionVisualState.SPEAKING -> colors.success
                        SessionVisualState.LISTENING, SessionVisualState.TRANSCRIBING -> colors.accent
                        else -> colors.textSecondary
                    }
                )
                if (speechTranscript.isNotBlank() && tab == 1) {
                    Text(speechTranscript, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = textInput,
                onValueChange = { textInput = it },
                label = {
                    Text(
                        when (tab) {
                            0 -> "Enter script to speak aloud"
                            1 -> "Record speech or paste transcript notes"
                            else -> "Audio edit / cleanup instructions"
                        }
                    )
                },
                minLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            if (tab == 0) {
                Spacer(modifier = Modifier.height(8.dp))
                SettingSwitchRow("Use Local Android TTS (offline fallback)", useLocalTts) { useLocalTts = it }
            }
            Spacer(modifier = Modifier.height(10.dp))
            when (tab) {
                0 -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            if (textInput.isNotBlank() && !busy) {
                                busy = true
                                scope.launch {
                                    val (ok, msg) = onSpeakStudio(textInput, useLocalTts)
                                    output = msg
                                    statusIsError = !ok
                                    busy = false
                                    if (ok) {
                                        onSaveArtifact("AUDIO", if (useLocalTts) "Local TTS" else "Provider TTS", textInput.take(28), textInput, msg)
                                    }
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).testTag("audio_tts_play_btn")
                    ) {
                        Icon(Icons.Rounded.PlayArrow, "Speak", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Speak Audio", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onStopStudioAudio,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        modifier = Modifier.testTag("audio_tts_stop_btn")
                    ) {
                        Icon(Icons.Rounded.Stop, "Stop", tint = colors.error, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Stop", maxLines = 1, softWrap = false)
                    }
                }

                1 -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                if (speechState == SessionVisualState.LISTENING) {
                                    onStopStudioAudio()
                                } else {
                                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                    if (granted) {
                                        onStartStudioVoice { captured ->
                                            textInput = if (textInput.isBlank()) captured else "$textInput\n$captured"
                                        }
                                    } else {
                                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f).testTag("audio_mic_capture_btn")
                        ) {
                            Icon(if (speechState == SessionVisualState.LISTENING) Icons.Rounded.Stop else Icons.Rounded.Mic, "Mic", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (speechState == SessionVisualState.LISTENING) "Stop Mic" else "Capture Speech",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(
                            onClick = {
                                if (textInput.isNotBlank() && !busy) {
                                    busy = true
                                    scope.launch {
                                        val (ok, res) = onGenerate(textInput, "You are Audio Studio engineer. Produce a cleanly punctuated, structured transcript with timestamps or speaker labels.")
                                        output = res
                                        statusIsError = !ok
                                        busy = false
                                        if (ok) onSaveArtifact("AUDIO", "Transcribe", textInput.take(28), textInput, res)
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), color = colors.background, strokeWidth = 2.dp)
                            else Text("Process Transcript", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                else -> Button(
                    onClick = {
                        if (textInput.isNotBlank() && !busy) {
                            busy = true
                            scope.launch {
                                val (ok, res) = onGenerate(textInput, "You are Audio Studio post-production engineer. Output EQ, compression, noise-gate, and mastering chain settings.")
                                output = res
                                statusIsError = !ok
                                busy = false
                                if (ok) onSaveArtifact("AUDIO", "Edit Audio", textInput.take(28), textInput, res)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                    else Text("Generate Edit Chain", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            if (output.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(output, style = MaterialTheme.typography.bodySmall, color = if (statusIsError) colors.error else colors.textPrimary)
                if (statusIsError) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (settings.localOnly || output.contains("Local Only", ignoreCase = true)) {
                            Button(
                                onClick = {
                                    onDisableLocalOnly()
                                    output = ""
                                    statusIsError = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                        if (output.contains("AI Providers", ignoreCase = true) || output.contains("No AI provider", ignoreCase = true) || output.contains("API key", ignoreCase = true)) {
                            OutlinedButton(
                                onClick = onOpenProviders,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Open AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}
