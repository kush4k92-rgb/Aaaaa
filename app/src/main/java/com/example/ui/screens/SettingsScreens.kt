package com.example.ui.screens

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.VoiceOption
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.SpeechLanguage
import com.example.ui.components.JarvisCard
import com.example.ui.components.ReactorHudCanvas
import com.example.ui.components.ReactorStyle
import com.example.ui.components.SessionVisualState
import com.example.ui.navigation.JarvisRoutes
import com.example.ui.theme.AccentPreset
import com.example.ui.theme.JarvisTheme
import com.example.ui.theme.ThemeMode

/**
 * Settings Hub with EXACTLY 6 destinations (no duplicates).
 */
@Composable
fun SettingsHubScreen(
    onOpenDestination: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    data class Dest(val title: String, val subtitle: String, val icon: ImageVector, val route: String)
    val destinations = listOf(
        Dest("1. Appearance", "Theme, swatches, 10 reactor styles & motion", Icons.Rounded.ColorLens, JarvisRoutes.SETTINGS_APPEARANCE),
        Dest("2. Voice & Speech", "Language, genuine provider voices, speed & pitch", Icons.Rounded.GraphicEq, JarvisRoutes.SETTINGS_VOICE),
        Dest("3. AI Providers", "Smart Router, Direct & Custom API keys", Icons.Rounded.Hub, JarvisRoutes.SETTINGS_PROVIDERS),
        Dest("4. Intelligence & Mind", "Instructions, Memory, Skills & Knowledge Base", Icons.Rounded.Memory, JarvisRoutes.SETTINGS_INTELLIGENCE),
        Dest("5. Vision & Attachments", "Camera/OCR preferences, formats & retention", Icons.Rounded.Visibility, JarvisRoutes.SETTINGS_VISION),
        Dest("6. Folder Sync & Backup", "SAF folder, Export All & staged Import All", Icons.Rounded.Backup, JarvisRoutes.SETTINGS_BACKUP)
    )

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Settings", "6 destinations", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            destinations.forEach { d ->
                JarvisCard(
                    onClick = { onOpenDestination(d.route) },
                    modifier = Modifier.fillMaxWidth().testTag("settings_dest_${d.route}")
                ) {
                    Row(modifier = Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.accent.copy(alpha = 0.14f))
                                .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(d.icon, d.title, tint = colors.accent, modifier = Modifier.size(21.dp))
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(d.title, style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                            Text(d.subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
fun AppearanceSettingsScreen(
    settings: JarvisSettings,
    onUpdate: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onReset: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Appearance", "Theme, accent & reactor canvas", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Live reactor preview
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().height(170.dp), contentAlignment = Alignment.Center) {
                    ReactorHudCanvas(
                        state = SessionVisualState.IDLE,
                        style = ReactorStyle.fromName(settings.reactorStyle),
                        animationEnabled = settings.animationEnabled,
                        intensity = settings.animationIntensity,
                        reduceMotion = settings.reduceMotion,
                        modifier = Modifier.size(148.dp)
                    )
                }
            }

            // Theme Mode
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Theme Mode", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemeMode.entries.forEach { mode ->
                            val sel = settings.themeMode == mode.name
                            Surface(
                                onClick = { onUpdate { it.copy(themeMode = mode.name) } },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                            ) {
                                Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(mode.label, style = MaterialTheme.typography.labelLarge, color = if (sel) colors.accent else colors.textPrimary, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }

            // Accent Color Swatches
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Accent Color", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        AccentPreset.entries.forEach { preset ->
                            val sel = settings.accentPreset == preset.name
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clickable { onUpdate { it.copy(accentPreset = preset.name) } },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(if (sel) 34.dp else 28.dp)
                                        .clip(CircleShape)
                                        .background(if (colors.isDark) preset.darkColor else preset.lightColor)
                                        .border(if (sel) 2.5.dp else 1.dp, if (sel) colors.textPrimary else colors.border, CircleShape)
                                )
                            }
                        }
                    }
                }
            }

            // 10 Reactor Styles
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reactor Style (10 Canvas Styles)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    ReactorStyle.entries.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            pair.forEach { style ->
                                val sel = settings.reactorStyle == style.name
                                Surface(
                                    onClick = { onUpdate { it.copy(reactorStyle = style.name) } },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                    border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                ) {
                                    Box(modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp), contentAlignment = Alignment.Center) {
                                        Text(style.displayName, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textPrimary, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Motion, Layout & Text Size
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingSwitchRow("Reactor Animation", settings.animationEnabled) { v -> onUpdate { it.copy(animationEnabled = v) } }
                    Text("Animation Intensity / Speed (${(settings.animationIntensity * 100).toInt()}%)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Slider(
                        value = settings.animationIntensity,
                        onValueChange = { v -> onUpdate { it.copy(animationIntensity = v) } },
                        valueRange = 0.4f..1.4f,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                    )
                    SettingSwitchRow("Reduce Motion", settings.reduceMotion) { v -> onUpdate { it.copy(reduceMotion = v) } }
                    SettingSwitchRow("Compact Layout", settings.compactLayout) { v -> onUpdate { it.copy(compactLayout = v) } }
                    Text("Text Size (${(settings.textScale * 100).toInt()}%)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Slider(
                        value = settings.textScale,
                        onValueChange = { v -> onUpdate { it.copy(textScale = v) } },
                        valueRange = 0.85f..1.2f,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                    )
                }
            }

            OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                Text("Reset Appearance")
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun VoiceSettingsScreen(
    settings: JarvisSettings,
    availableVoices: List<VoiceOption>,
    ttsReady: Boolean,
    onUpdate: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onPreviewVoice: (VoiceOption) -> Unit,
    onReset: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var genderTab by remember(settings.voiceGender) { mutableIntStateOf(if (settings.voiceGender == "MALE") 0 else 1) }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Voice & Speech", "Language & genuine provider voices", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingSwitchRow("Voice Assistant", settings.voiceAssistantEnabled) { v -> onUpdate { it.copy(voiceAssistantEnabled = v) } }
                    SettingSwitchRow("Auto Speak Responses", settings.autoSpeak) { v -> onUpdate { it.copy(autoSpeak = v) } }
                    SettingSwitchRow("Live Conversation Loop", settings.liveConversation) { v -> onUpdate { it.copy(liveConversation = v) } }
                }
            }

            // Speech Language (Auto Detect default; priority Hindi, Hinglish, Bhojpuri, English)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Speech Language", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    SpeechLanguage.entries.forEach { lang ->
                        val sel = settings.speechLanguage == lang.name
                        Surface(
                            onClick = { onUpdate { it.copy(speechLanguage = lang.name) } },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = if (sel) colors.accent.copy(alpha = 0.14f) else colors.raised,
                            border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                        ) {
                            Text(
                                lang.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (sel) colors.accent else colors.textPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }

            // AI Voice Selector (Male / Female tabs — tap to preview, NO separate Test/Stop rows)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("AI Voice Selector (tap voice to preview)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    SecondaryTabRow(selectedTabIndex = genderTab, containerColor = colors.surface, contentColor = colors.accent) {
                        Tab(selected = genderTab == 0, onClick = { genderTab = 0; onUpdate { it.copy(voiceGender = "MALE") } }, text = { Text("Male", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                        Tab(selected = genderTab == 1, onClick = { genderTab = 1; onUpdate { it.copy(voiceGender = "FEMALE") } }, text = { Text("Female", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) })
                    }
                    val targetGender = if (genderTab == 0) "MALE" else "FEMALE"
                    val filteredVoices = availableVoices.filter { it.gender == targetGender }
                    if (!ttsReady || filteredVoices.isEmpty()) {
                        Text(
                            if (!ttsReady) "Initializing device TTS engine..." else "No $targetGender voices reported by installed provider.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        filteredVoices.forEach { v ->
                            val sel = settings.selectedVoiceId == v.id
                            Surface(
                                onClick = {
                                    onUpdate { it.copy(selectedVoiceId = v.id, voiceGender = targetGender) }
                                    onPreviewVoice(v)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                            ) {
                                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(v.displayName, style = MaterialTheme.typography.bodyMedium, color = if (sel) colors.accent else colors.textPrimary)
                                        Text(v.locale, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                                    }
                                    Text("Preview", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                }
                            }
                        }
                    }
                }
            }

            // Speed & Pitch sliders (supported natively by Android TTS)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Speech Speed (${String.format("%.2f", settings.speechRate)}x)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Slider(
                        value = settings.speechRate,
                        onValueChange = { v -> onUpdate { it.copy(speechRate = v) } },
                        valueRange = 0.6f..1.6f,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                    )
                    Text("Speech Pitch (${String.format("%.2f", settings.speechPitch)}x)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Slider(
                        value = settings.speechPitch,
                        onValueChange = { v -> onUpdate { it.copy(speechPitch = v) } },
                        valueRange = 0.6f..1.5f,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                    )
                }
            }

            OutlinedButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) { Text("Reset Voice & Speech") }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun SettingSwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val colors = JarvisTheme.colors
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent)
        )
    }
}
