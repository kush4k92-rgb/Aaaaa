package com.example.ui.screens

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.tools.ToolResult
import com.example.data.db.StudioArtifactEntity
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.launch

/**
 * Exactly 4 AI Studios inside the Studios Bottom Tab:
 * 1. Image Studio (Generate / Edit)
 * 2. Video Studio (Generate / Edit with trim/caption timeline)
 * 3. Audio Studio (Text-to-Speech / Transcribe / Edit Audio)
 * 4. App & Web Studio (App/Web tabs, Design Chat, Preview, Code viewer with EXACTLY two outputs:
 *    UI Design Code & Complete Source Code + Export)
 */
@Composable
fun StudiosScreen(
    artifacts: List<StudioArtifactEntity>,
    onGenerateWithProvider: suspend (prompt: String, systemHint: String) -> Pair<Boolean, String>,
    onSpeakText: (String) -> Unit,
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

        // 2x2 Selector grid for the 4 canonical studios
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StudioSelectorTile("Image Studio", Icons.Rounded.Image, selectedStudio == 0, { selectedStudio = 0 }, Modifier.weight(1f).testTag("studio_tab_image"))
            StudioSelectorTile("Video Studio", Icons.Rounded.Movie, selectedStudio == 1, { selectedStudio = 1 }, Modifier.weight(1f).testTag("studio_tab_video"))
        }
        Spacer(modifier = Modifier.height(10.dp))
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
            2 -> AudioStudioPanel(onGenerateWithProvider, onSpeakText, onSaveArtifact)
            3 -> AppWebStudioPanel(onGenerateWithProvider, onSaveProject, onExportZip)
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
                        Text("${art.studioType} • ${art.mode} — ${art.title}", style = MaterialTheme.typography.labelLarge, color = colors.accent)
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
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (selected) colors.accent else colors.textPrimary, fontWeight = FontWeight.SemiBold)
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
            TabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Generate") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Edit") })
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
                        Text(ratio, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textSecondary)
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
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                else Text(if (tab == 0) "Generate with Provider" else "Run Edit Plan", fontWeight = FontWeight.Bold)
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
            TabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Generate") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Edit") })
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
                modifier = Modifier.fillMaxWidth()
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                else Text(if (tab == 0) "Generate Shot Plan" else "Apply Edit Script", fontWeight = FontWeight.Bold)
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
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSpeakText: (String) -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) } // 0=TTS, 1=Transcribe, 2=Edit Audio
    var textInput by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            TabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Text-to-Speech") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Transcribe") })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Edit Audio") })
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = textInput,
                onValueChange = { textInput = it },
                label = {
                    Text(
                        when (tab) {
                            0 -> "Enter script to speak aloud"
                            1 -> "Notes / transcript context"
                            else -> "Audio edit / cleanup instructions"
                        }
                    )
                },
                minLines = 3,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(12.dp))
            when (tab) {
                0 -> Button(
                    onClick = {
                        if (textInput.isNotBlank()) {
                            onSpeakText(textInput)
                            onSaveArtifact("AUDIO", "TTS", textInput.take(28), textInput, "Spoken via device TTS voice engine.")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Speak via Voice Engine", fontWeight = FontWeight.Bold)
                }
                else -> Button(
                    onClick = {
                        if (textInput.isNotBlank() && !busy) {
                            busy = true
                            scope.launch {
                                val mode = if (tab == 1) "Transcribe" else "Edit Audio"
                                val (ok, res) = onGenerate(textInput, "You are Audio Studio engineer. Format clean transcript or audio post-production chain.")
                                output = res
                                busy = false
                                if (ok) onSaveArtifact("AUDIO", mode, textInput.take(28), textInput, res)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                    else Text(if (tab == 1) "Process Transcript" else "Generate Edit Chain", fontWeight = FontWeight.Bold)
                }
            }
            if (output.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(output, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
            }
        }
    }
}

@Composable
private fun AppWebStudioPanel(
    onGenerate: suspend (String, String) -> Pair<Boolean, String>,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onExportZip: suspend (String, String, String) -> ToolResult
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var platformTab by remember { mutableIntStateOf(0) } // 0=App, 1=Web
    var viewTab by remember { mutableIntStateOf(0) } // 0=Design Chat, 1=Preview, 2=Code
    var codeOutputTab by remember { mutableIntStateOf(0) } // EXACTLY 2: 0=UI Design Code, 1=Complete Source Code
    var projectTitle by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var uiDesignCode by remember { mutableStateOf("") }
    var completeSourceCode by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            TabRow(selectedTabIndex = platformTab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = platformTab == 0, onClick = { platformTab = 0 }, text = { Text("App Builder") })
                Tab(selected = platformTab == 1, onClick = { platformTab = 1 }, text = { Text("Web Builder") })
            }
            Spacer(modifier = Modifier.height(8.dp))
            TabRow(selectedTabIndex = viewTab, containerColor = colors.raised, contentColor = colors.accent) {
                Tab(selected = viewTab == 0, onClick = { viewTab = 0 }, text = { Text("Design Chat") })
                Tab(selected = viewTab == 1, onClick = { viewTab = 1 }, text = { Text("Preview") })
                Tab(selected = viewTab == 2, onClick = { viewTab = 2 }, text = { Text("Code") })
            }
            Spacer(modifier = Modifier.height(12.dp))

            when (viewTab) {
                0 -> {
                    OutlinedTextField(
                        value = projectTitle,
                        onValueChange = { projectTitle = it },
                        label = { Text("Project name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text(if (platformTab == 0) "Describe your Compose Android app UI & logic" else "Describe your responsive web app") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (prompt.isNotBlank() && !busy) {
                                busy = true
                                scope.launch {
                                    val stack = if (platformTab == 0) "Kotlin Jetpack Compose Material 3" else "HTML + Tailwind CSS + JS"
                                    val (_, uiRes) = onGenerate(
                                        "Generate ONLY the UI Design Code ($stack) for: $prompt",
                                        "Return clean, ready-to-paste UI layout code only."
                                    )
                                    val (_, fullRes) = onGenerate(
                                        "Generate Complete Source Code ($stack) including state management and components for: $prompt",
                                        "Return complete, modular, buildable source code."
                                    )
                                    uiDesignCode = uiRes
                                    completeSourceCode = fullRes
                                    busy = false
                                    viewTab = 2
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                        else Text("Generate App/Web Code", fontWeight = FontWeight.Bold)
                    }
                }

                1 -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.background)
                            .border(1.dp, colors.accent.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = projectTitle.ifBlank { if (platformTab == 0) "Compose Preview" else "Web Preview" },
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.accent
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = if (uiDesignCode.isBlank()) "Run Design Chat first to populate the live blueprint preview." else "Blueprint generated (${uiDesignCode.length} chars UI • ${completeSourceCode.length} chars full source).",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary
                            )
                        }
                    }
                }

                2 -> {
                    // EXACTLY TWO code outputs as required
                    TabRow(selectedTabIndex = codeOutputTab, containerColor = colors.surface, contentColor = colors.accent) {
                        Tab(selected = codeOutputTab == 0, onClick = { codeOutputTab = 0 }, text = { Text("UI Design Code") })
                        Tab(selected = codeOutputTab == 1, onClick = { codeOutputTab = 1 }, text = { Text("Complete Source Code") })
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    val codeText = if (codeOutputTab == 0) uiDesignCode else completeSourceCode
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.background)
                            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Text(
                            text = codeText.ifBlank { "// No code generated yet. Use Design Chat to generate." },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = colors.textPrimary
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val title = projectTitle.ifBlank { if (platformTab == 0) "App Blueprint" else "Web Blueprint" }
                                onSaveProject(title, "APP_WEB", prompt.take(80), uiDesignCode, completeSourceCode)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Save, null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Save Project")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val title = projectTitle.ifBlank { if (platformTab == 0) "JarvisApp" else "JarvisWeb" }
                                    val res = onExportZip(
                                        title,
                                        uiDesignCode.ifBlank { "// No UI Design Code generated yet." },
                                        completeSourceCode.ifBlank { "// No Complete Source Code generated yet." }
                                    )
                                    val contentUriStr = res.contentUri
                                    if (res.ok && !contentUriStr.isNullOrBlank()) {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/zip"
                                            putExtra(Intent.EXTRA_SUBJECT, "$title Project Archive (.zip)")
                                            putExtra(Intent.EXTRA_STREAM, Uri.parse(contentUriStr))
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Export Project ZIP"))
                                    } else {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "$title Source")
                                            putExtra(Intent.EXTRA_TEXT, codeText.ifBlank { res.summary })
                                        }
                                        context.startActivity(Intent.createChooser(share, "Export Source Code"))
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).testTag("studio_export_zip_btn")
                        ) {
                            Icon(Icons.Rounded.Share, null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Export")
                        }
                    }
                }
            }
        }
    }
}
