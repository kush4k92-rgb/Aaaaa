package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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
import com.example.core.ImageGenerationResult
import com.example.core.VideoGenerationResult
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
 * 1. Image Studio (Real provider image generation / Bitmap preview / Save / Share)
 * 2. Video Studio (Real MP4 video generation / VideoView playback / Save / Share)
 * 3. Audio Studio (Provider-first TTS & real MediaRecorder STT transcription)
 * 4. App & Web Studio (App/Web tabs, Design Chat, WebView Preview, Code viewer)
 */
@Composable
fun StudiosScreen(
    settings: JarvisSettings,
    artifacts: List<StudioArtifactEntity>,
    speechState: SessionVisualState,
    speechTranscript: String,
    voiceFallbackBanner: String? = null,
    ttsProgress: String? = null,
    isRecordingAudio: Boolean,
    onDisableLocalOnly: () -> Unit,
    onUseLocalTtsFallback: () -> Unit = {},
    onOpenProviders: () -> Unit,
    onGenerateImage: suspend (prompt: String, aspectRatio: String) -> ImageGenerationResult,
    onGenerateVideo: suspend (prompt: String, onStatus: (String) -> Unit) -> VideoGenerationResult,
    onGenerateWithProvider: suspend (prompt: String, systemHint: String) -> Pair<Boolean, String>,
    onGenerateAppWeb: suspend (isWebBuilder: Boolean, prompt: String) -> AppWebGenerationResult,
    onSpeakStudio: suspend (text: String, useLocalAndroidFallback: Boolean) -> Pair<Boolean, String>,
    onStartStudioRecording: () -> Pair<Boolean, String>,
    onStopAndTranscribeRecording: suspend () -> Pair<Boolean, String>,
    onStopStudioAudio: () -> Unit,
    onSaveProject: (title: String, studioType: String, desc: String, uiCode: String, fullCode: String) -> Unit,
    onSaveArtifact: (studioType: String, mode: String, title: String, prompt: String, outputText: String) -> Unit,
    onExportZip: suspend (title: String, uiCode: String, fullCode: String) -> ToolResult,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var selectedStudio by remember { mutableIntStateOf(0) } // 0=Image, 1=Video, 2=Audio, 3=App&Web

    DisposableEffect(Unit) {
        onDispose { onStopStudioAudio() }
    }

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
            0 -> ImageStudioPanel(
                settings = settings,
                onDisableLocalOnly = onDisableLocalOnly,
                onOpenProviders = onOpenProviders,
                onGenerateImage = onGenerateImage,
                onSaveProject = onSaveProject,
                onSaveArtifact = onSaveArtifact
            )
            1 -> VideoStudioPanel(
                settings = settings,
                onDisableLocalOnly = onDisableLocalOnly,
                onOpenProviders = onOpenProviders,
                onGenerateVideo = onGenerateVideo,
                onSaveProject = onSaveProject,
                onSaveArtifact = onSaveArtifact
            )
            2 -> AudioStudioPanel(
                settings = settings,
                speechState = speechState,
                speechTranscript = speechTranscript,
                voiceFallbackBanner = voiceFallbackBanner,
                ttsProgress = ttsProgress,
                isRecordingAudio = isRecordingAudio,
                onDisableLocalOnly = onDisableLocalOnly,
                onUseLocalTtsFallback = onUseLocalTtsFallback,
                onOpenProviders = onOpenProviders,
                onGenerate = onGenerateWithProvider,
                onSpeakStudio = onSpeakStudio,
                onStartStudioRecording = onStartStudioRecording,
                onStopAndTranscribeRecording = onStopAndTranscribeRecording,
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
private fun AudioStudioPanel(
    settings: JarvisSettings,
    speechState: SessionVisualState,
    speechTranscript: String,
    voiceFallbackBanner: String?,
    ttsProgress: String?,
    isRecordingAudio: Boolean,
    onDisableLocalOnly: () -> Unit,
    onUseLocalTtsFallback: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSpeakStudio: suspend (String, Boolean) -> Pair<Boolean, String>,
    onStartStudioRecording: () -> Pair<Boolean, String>,
    onStopAndTranscribeRecording: suspend () -> Pair<Boolean, String>,
    onStopStudioAudio: () -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) } // 0=TTS, 1=Transcribe, 2=Edit Audio
    var textInput by remember { mutableStateOf("") }
    var useLocalTts by remember(settings.useLocalTtsFallback) { mutableStateOf(settings.useLocalTtsFallback) }
    var output by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val (ok, msg) = onStartStudioRecording()
            output = msg
            statusIsError = !ok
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
                    label = if (isRecordingAudio) "RECORDING" else speechState.statusPill,
                    dotColor = when {
                        isRecordingAudio -> colors.error
                        speechState == SessionVisualState.ERROR -> colors.error
                        speechState == SessionVisualState.SPEAKING -> colors.success
                        speechState == SessionVisualState.LISTENING || speechState == SessionVisualState.TRANSCRIBING -> colors.accent
                        else -> colors.textSecondary
                    }
                )
                if (!ttsProgress.isNullOrBlank() && tab == 0) {
                    Text(
                        ttsProgress,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).testTag("audio_tts_progress")
                    )
                } else if (speechTranscript.isNotBlank() && tab == 1) {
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
                            1 -> "Record speech with mic or paste transcript notes"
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
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = colors.background, strokeWidth = 2.dp)
                            if (!ttsProgress.isNullOrBlank()) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(ttsProgress, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            Icon(Icons.Rounded.PlayArrow, "Speak", modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Speak Audio", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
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
                                if (isRecordingAudio) {
                                    busy = true
                                    output = "Transcribing with your AI provider..."
                                    statusIsError = false
                                    scope.launch {
                                        val (ok, res) = onStopAndTranscribeRecording()
                                        busy = false
                                        statusIsError = !ok
                                        if (ok) {
                                            textInput = if (textInput.isBlank()) res else "$textInput\n$res"
                                            output = "Transcribed successfully."
                                            onSaveArtifact("AUDIO", "Transcribe", res.take(28), "Recorded audio", res)
                                        } else {
                                            output = res
                                        }
                                    }
                                } else {
                                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                    if (granted) {
                                        val (ok, msg) = onStartStudioRecording()
                                        output = msg
                                        statusIsError = !ok
                                    } else {
                                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f).testTag("audio_mic_capture_btn")
                        ) {
                            Icon(if (isRecordingAudio) Icons.Rounded.Stop else Icons.Rounded.Mic, "Mic", tint = if (isRecordingAudio) colors.error else colors.accent, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (isRecordingAudio) "Stop & Transcribe" else "Record Speech",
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
                                        if (ok) onSaveArtifact("AUDIO", "Polish Transcript", textInput.take(28), textInput, res)
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), color = colors.background, strokeWidth = 2.dp)
                            else Text("Format Text", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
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
            AnimatedVisibility(visible = !voiceFallbackBanner.isNullOrBlank() && tab == 0) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(voiceFallbackBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                useLocalTts = true
                                onUseLocalTtsFallback()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("audio_use_local_tts_btn")
                        ) {
                            Text("Use Local TTS", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = onOpenProviders,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                        }
                    }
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
                        if (output.contains("AI Voice API", ignoreCase = true) || output.contains("HTTP 404", ignoreCase = true)) {
                            Button(
                                onClick = {
                                    useLocalTts = true
                                    onUseLocalTtsFallback()
                                    output = "Switched to Local Android TTS fallback."
                                    statusIsError = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Use Local TTS", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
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
