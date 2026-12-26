package com.example.ui.screens

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.sp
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
 * Settings Hub with 7 destinations (no duplicates).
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
        Dest("6. Folder Sync & Backup", "SAF folder, Export All & staged Import All", Icons.Rounded.Backup, JarvisRoutes.SETTINGS_BACKUP),
        Dest("7. App Control & System Tools", "Installed apps, Phone Controls & Skills", Icons.Rounded.GridView, JarvisRoutes.TOOLS)
    )

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Settings", "7 destinations", onBack)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceSettingsScreen(
    settings: JarvisSettings,
    availableVoices: List<VoiceOption>,
    audioApiReady: Boolean,
    speechState: SessionVisualState = SessionVisualState.IDLE,
    voiceError: String? = null,
    onUpdate: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onPreviewVoice: (VoiceOption) -> Unit,
    onStopPreview: () -> Unit = {},
    onReset: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var genderTab by remember(settings.voiceGender) {
        mutableIntStateOf(if (settings.voiceGender == "MALE") 0 else 1)
    }
    var languageMenuExpanded by remember { mutableStateOf(false) }
    var playingVoiceId by remember { mutableStateOf<String?>(null) }
    var sawSpeaking by remember { mutableStateOf(false) }
    var previewAttempted by remember { mutableStateOf(false) }

    LaunchedEffect(speechState) {
        if (speechState == SessionVisualState.SPEAKING) {
            sawSpeaking = true
        } else if (sawSpeaking || speechState == SessionVisualState.ERROR || speechState == SessionVisualState.INTERRUPTED) {
            playingVoiceId = null
            sawSpeaking = false
        }
    }

    LaunchedEffect(voiceError) {
        if (!voiceError.isNullOrBlank() && previewAttempted) {
            playingVoiceId = null
            sawSpeaking = false
        }
    }

    val selectedLanguage = remember(settings.speechLanguage) {
        SpeechLanguage.fromName(settings.speechLanguage)
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (languageMenuExpanded) 180f else 0f,
        label = "lang_chevron"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
    ) {
        SubScreenHeader("Voice & Speech", "Language & genuine provider voices", onBack)
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Card 1: Core Voice Toggles
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    VoiceCompactSwitchRow(
                        label = "Voice Assistant",
                        checked = settings.voiceAssistantEnabled,
                        testTag = "voice_toggle_assistant"
                    ) { v -> onUpdate { it.copy(voiceAssistantEnabled = v) } }
                    VoiceCompactSwitchRow(
                        label = "Auto Speak Responses",
                        checked = settings.autoSpeak,
                        testTag = "voice_toggle_auto_speak"
                    ) { v -> onUpdate { it.copy(autoSpeak = v) } }
                    VoiceCompactSwitchRow(
                        label = "Live Conversation Loop",
                        checked = settings.liveConversation,
                        testTag = "voice_toggle_live_loop"
                    ) { v -> onUpdate { it.copy(liveConversation = v) } }
                }
            }

            // Card 2: Speech Language (Slim Dropdown)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Speech Language",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.raised)
                                .border(
                                    1.dp,
                                    if (languageMenuExpanded) colors.accent else colors.border,
                                    RoundedCornerShape(10.dp)
                                )
                                .testTag("speech_language_dropdown")
                                .clickable { languageMenuExpanded = true }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = selectedLanguage.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "Select speech language",
                                tint = colors.textSecondary,
                                modifier = Modifier
                                    .size(20.dp)
                                    .rotate(chevronRotation)
                            )
                        }
                        DropdownMenu(
                            expanded = languageMenuExpanded,
                            onDismissRequest = { languageMenuExpanded = false },
                            modifier = Modifier
                                .fillMaxWidth(0.86f)
                                .background(colors.surface)
                                .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                        ) {
                            SpeechLanguage.entries.forEach { lang ->
                                val sel = settings.speechLanguage == lang.name
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = lang.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (sel) colors.accent else colors.textPrimary,
                                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    onClick = {
                                        onUpdate { it.copy(speechLanguage = lang.name) }
                                        languageMenuExpanded = false
                                    },
                                    modifier = Modifier.testTag("speech_lang_option_${lang.name.lowercase()}")
                                )
                            }
                        }
                    }
                }
            }

            // Card 2b: Response Speed Target (1s–15s safe tuning slider)
            JarvisCard(modifier = Modifier.fillMaxWidth().testTag("response_speed_card")) {
                val targetSec = settings.responseTimeLimitSec.coerceIn(1, 15)
                var sliderSec by remember(targetSec) { mutableIntStateOf(targetSec) }
                val badgeText = remember(sliderSec) {
                    when (sliderSec) {
                        in 1..2 -> "${sliderSec}s • Instant"
                        in 3..5 -> "${sliderSec}s • Fast"
                        in 6..10 -> "${sliderSec}s • Balanced"
                        else -> "${sliderSec}s • Detailed"
                    }
                }
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Response Time Target",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(colors.accent.copy(alpha = 0.16f))
                                .border(1.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(50))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                .testTag("response_speed_badge")
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                    Slider(
                        value = sliderSec.toFloat(),
                        onValueChange = { raw ->
                            val snapped = kotlin.math.round(raw).toInt().coerceIn(1, 15)
                            if (snapped != sliderSec) {
                                sliderSec = snapped
                            }
                        },
                        onValueChangeFinished = {
                            onUpdate { it.copy(responseTimeLimitSec = sliderSec.coerceIn(1, 15)) }
                        },
                        valueRange = 1f..15f,
                        steps = 13,
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.border,
                            activeTickColor = colors.background.copy(alpha = 0.45f),
                            inactiveTickColor = colors.textSecondary.copy(alpha = 0.25f)
                        ),
                        modifier = Modifier.testTag("response_speed_slider")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        listOf("1s", "5s", "10s", "15s").forEach { label ->
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary
                            )
                        }
                    }
                }
            }

            // Card 3: AI Voices (Slim single-line rows + circular cyan Play/Stop button)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "AI Voices",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    SecondaryTabRow(
                        selectedTabIndex = genderTab,
                        containerColor = colors.surface,
                        contentColor = colors.accent,
                        indicator = {
                            TabRowDefaults.SecondaryIndicator(
                                modifier = Modifier.tabIndicatorOffset(genderTab, matchContentSize = false),
                                height = 2.dp,
                                color = colors.accent
                            )
                        },
                        divider = {
                            HorizontalDivider(thickness = 1.dp, color = colors.border)
                        }
                    ) {
                        Tab(
                            selected = genderTab == 0,
                            onClick = {
                                genderTab = 0
                                onUpdate { it.copy(voiceGender = "MALE") }
                            },
                            modifier = Modifier.testTag("voice_tab_male"),
                            text = {
                                Text(
                                    "Male",
                                    color = if (genderTab == 0) colors.accent else colors.textSecondary,
                                    fontWeight = if (genderTab == 0) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                        Tab(
                            selected = genderTab == 1,
                            onClick = {
                                genderTab = 1
                                onUpdate { it.copy(voiceGender = "FEMALE") }
                            },
                            modifier = Modifier.testTag("voice_tab_female"),
                            text = {
                                Text(
                                    "Female",
                                    color = if (genderTab == 1) colors.accent else colors.textSecondary,
                                    fontWeight = if (genderTab == 1) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }

                    val targetGender = if (genderTab == 0) "MALE" else "FEMALE"
                    val filteredVoices = remember(availableVoices, targetGender) {
                        availableVoices.filter { it.gender == targetGender }
                    }
                    if (filteredVoices.isEmpty()) {
                        Text(
                            if (!audioApiReady) {
                                "Configure & auto-verify an AI Voice model in AI Providers."
                            } else {
                                "No $targetGender voices available."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            filteredVoices.forEach { v ->
                                val sel = settings.selectedVoiceId == v.id
                                val isPlaying = playingVoiceId == v.id
                                val label = remember(v.displayName) { formatConciseVoiceLabel(v.displayName) }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 44.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (sel) colors.accent.copy(alpha = 0.14f) else colors.raised)
                                        .border(
                                            width = if (sel) 1.5.dp else 1.dp,
                                            color = if (sel) colors.accent else colors.border,
                                            shape = RoundedCornerShape(10.dp)
                                        )
                                        .testTag("voice_row_${v.id}")
                                        .clickable {
                                            onUpdate { it.copy(selectedVoiceId = v.id, voiceGender = targetGender) }
                                        }
                                        .padding(start = 12.dp, end = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontSize = 14.sp,
                                        color = if (sel) colors.accent else colors.textPrimary,
                                        fontWeight = if (sel) FontWeight.Medium else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("voice_play_btn_${v.id}")
                                            .clickable {
                                                onUpdate { it.copy(selectedVoiceId = v.id, voiceGender = targetGender) }
                                                if (isPlaying) {
                                                    playingVoiceId = null
                                                    sawSpeaking = false
                                                    onStopPreview()
                                                } else {
                                                    previewAttempted = true
                                                    sawSpeaking = false
                                                    playingVoiceId = v.id
                                                    onPreviewVoice(v)
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(26.dp)
                                                .clip(CircleShape)
                                                .background(colors.accent),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                                contentDescription = if (isPlaying) "Stop voice sample" else "Play voice sample",
                                                tint = colors.background,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (previewAttempted && !voiceError.isNullOrBlank()) {
                        Text(
                            text = voiceError,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("voice_error_text")
                        )
                    }
                }
            }

            // Card 4: Audio Properties (Speech Adjustments)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        "Audio Properties (Speech Adjustments)",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    Text(
                        "Speech Speed (${String.format("%.2f", settings.speechRate)}x)",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                    Slider(
                        value = settings.speechRate,
                        onValueChange = { v -> onUpdate { it.copy(speechRate = v) } },
                        valueRange = 0.6f..1.6f,
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.border
                        ),
                        modifier = Modifier.testTag("voice_speed_slider")
                    )
                    Text(
                        "Speech Pitch (${String.format("%.2f", settings.speechPitch)}x)",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                    Slider(
                        value = settings.speechPitch,
                        onValueChange = { v -> onUpdate { it.copy(speechPitch = v) } },
                        valueRange = 0.6f..1.5f,
                        colors = SliderDefaults.colors(
                            thumbColor = colors.accent,
                            activeTrackColor = colors.accent,
                            inactiveTrackColor = colors.border
                        ),
                        modifier = Modifier.testTag("voice_pitch_slider")
                    )
                }
            }

            OutlinedButton(
                onClick = onReset,
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .testTag("voice_reset_btn")
            ) {
                Text("Reset Voice & Speech", color = colors.textSecondary, style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

private fun formatConciseVoiceLabel(raw: String): String {
    val clean = raw.trim()
    val withoutVendorPrefix = if (clean.startsWith("Gemini Voice", true) || clean.startsWith("Provider Voice", true)) {
        clean.substringAfter("•", missingDelimiterValue = clean).trim()
    } else {
        clean
    }
    val parenStart = withoutVendorPrefix.indexOf('(')
    val parenEnd = withoutVendorPrefix.indexOf(')')
    return if (parenStart > 0 && parenEnd > parenStart) {
        val name = withoutVendorPrefix.substring(0, parenStart).trim()
        val tone = withoutVendorPrefix.substring(parenStart + 1, parenEnd).trim()
        "$name • $tone"
    } else {
        withoutVendorPrefix
    }
}

@Composable
private fun VoiceCompactSwitchRow(
    label: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = JarvisTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable { onCheckedChange(!checked) }
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textPrimary,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.background,
                checkedTrackColor = colors.accent,
                checkedBorderColor = colors.accent,
                uncheckedThumbColor = colors.textSecondary,
                uncheckedTrackColor = colors.raised,
                uncheckedBorderColor = colors.border
            )
        )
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
