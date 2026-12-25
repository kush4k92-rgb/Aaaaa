package com.example.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Launch
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SlowMotionVideo
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import com.example.core.LaunchableApp
import com.example.data.db.SkillEntity
import com.example.data.prefs.ExecutionMode
import com.example.ui.components.HudIconButton
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme

@Composable
fun ToolsControlScreen(
    installedApps: List<LaunchableApp>,
    torchEnabled: Boolean,
    mediaVolumePercent: Int,
    skills: List<SkillEntity>,
    initialTab: Int = 0,
    floatingOverlayEnabled: Boolean = false,
    autoSendMessages: Boolean = false,
    executionMode: String = ExecutionMode.FAST.name,
    onRefreshApps: () -> Unit,
    onLaunchApp: (LaunchableApp) -> Unit,
    onToggleTorch: () -> Unit,
    onSetVolume: (Int) -> Unit,
    onOpenSetting: (String) -> Unit,
    onToggleSkill: (String, Boolean) -> Unit,
    onToggleFloatingOverlay: (Boolean) -> Unit = {},
    onToggleAutoSend: (Boolean) -> Unit = {},
    onSelectExecutionMode: (String) -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var tab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var search by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HudIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack)
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("App Control & System Tools", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Text("Real PackageManager, AudioManager & CameraManager", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
            }
            if (tab == 0) {
                HudIconButton(Icons.Rounded.Refresh, "Refresh apps", onRefreshApps)
            }
        }

        SecondaryScrollableTabRow(
            selectedTabIndex = tab,
            containerColor = colors.surface,
            contentColor = colors.accent,
            edgePadding = 12.dp
        ) {
            Tab(
                selected = tab == 0,
                onClick = { tab = 0 },
                text = { Text("Apps (${installedApps.size})", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = tab == 1,
                onClick = { tab = 1 },
                text = { Text("Phone Controls", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = tab == 2,
                onClick = { tab = 2 },
                text = { Text("Skills", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
        }

        when (tab) {
            0 -> {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search installed apps...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                )
                val filtered = remember(installedApps, search) {
                    if (search.isBlank()) installedApps
                    else installedApps.filter {
                        it.label.contains(search, ignoreCase = true) || it.packageName.contains(search, ignoreCase = true)
                    }
                }
                if (filtered.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("No matching launchable apps found.", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filtered, key = { it.packageName }) { app ->
                            JarvisCard(onClick = { onLaunchApp(app) }, modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.raised)
                                            .border(1.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(app.label.take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = colors.accent)
                                    }
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(app.label, style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Icon(Icons.AutoMirrored.Rounded.Launch, "Launch ${app.label}", tint = colors.accent, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        JarvisCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (torchEnabled) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                                    contentDescription = "Flashlight",
                                    tint = if (torchEnabled) colors.accent else colors.textSecondary,
                                    modifier = Modifier.size(26.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Flashlight / Torch", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                    Text(if (torchEnabled) "ON via CameraManager" else "OFF", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Switch(
                                    checked = torchEnabled,
                                    onCheckedChange = { onToggleTorch() },
                                    colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent),
                                    modifier = Modifier.testTag("control_torch_switch")
                                )
                            }
                        }
                    }

                    item {
                        JarvisCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.AutoMirrored.Rounded.VolumeUp, "Volume", tint = colors.accent, modifier = Modifier.size(24.dp))
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text("Media Volume", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                                    Text("$mediaVolumePercent%", style = MaterialTheme.typography.labelMedium, color = colors.accent)
                                }
                                Slider(
                                    value = mediaVolumePercent.toFloat(),
                                    onValueChange = { onSetVolume(it.toInt()) },
                                    valueRange = 0f..100f,
                                    colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent)
                                )
                            }
                        }
                    }

                    item {
                        Text("App Automation & Overlay", style = MaterialTheme.typography.titleSmall, color = colors.textSecondary)
                    }

                    item {
                        JarvisCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Floating Overlay HUD", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                        Text("Shows live step status & 1-tap STOP during automation", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    }
                                    Switch(
                                        checked = floatingOverlayEnabled,
                                        onCheckedChange = onToggleFloatingOverlay,
                                        colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent),
                                        modifier = Modifier.testTag("control_overlay_switch")
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Auto-Send Messages", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                        Text("When OFF, pauses before tapping Send for safety", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    }
                                    Switch(
                                        checked = autoSendMessages,
                                        onCheckedChange = onToggleAutoSend,
                                        colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent),
                                        modifier = Modifier.testTag("control_autosend_switch")
                                    )
                                }
                            }
                        }
                    }

                    item {
                        ExecutionModeCard(
                            activeModeName = executionMode,
                            onSelectMode = onSelectExecutionMode
                        )
                    }

                    item {
                        SettingPanelRow("Permission Control Center", Icons.Rounded.Settings, onOpenPermissions)
                    }

                    item {
                        Text("Android System Panels", style = MaterialTheme.typography.titleSmall, color = colors.textSecondary)
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingPanelRow("Wi-Fi Panel", Icons.Rounded.Wifi) { onOpenSetting("wifi") }
                            SettingPanelRow("Bluetooth Settings", Icons.Rounded.Bluetooth) { onOpenSetting("bluetooth") }
                            SettingPanelRow("Display & Brightness", Icons.Rounded.Brightness6) { onOpenSetting("display") }
                            SettingPanelRow("Sound Settings", Icons.AutoMirrored.Rounded.VolumeUp) { onOpenSetting("sound") }
                            SettingPanelRow("All Android Settings", Icons.Rounded.Settings) { onOpenSetting("all") }
                        }
                    }
                }
            }

            2 -> {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(skills, key = { it.id }) { skill ->
                        JarvisCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(skill.name, style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(skill.category, style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(skill.description, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Switch(
                                    checked = skill.isEnabled,
                                    onCheckedChange = { onToggleSkill(skill.id, it) },
                                    colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExecutionModeCard(
    activeModeName: String,
    onSelectMode: (String) -> Unit
) {
    val colors = JarvisTheme.colors
    val activeMode = ExecutionMode.fromName(activeModeName)
    val options = listOf(
        Triple(ExecutionMode.SLOW, Icons.Rounded.SlowMotionVideo, "1500ms step pause"),
        Triple(ExecutionMode.FAST, Icons.Rounded.FlashOn, "350ms fast step"),
        Triple(ExecutionMode.BACKGROUND, Icons.Rounded.Layers, "Silent overlay")
    )
    JarvisCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Execution Mode",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = when (activeMode) {
                        ExecutionMode.SLOW -> "1.5s delay"
                        ExecutionMode.FAST -> "350ms delay"
                        ExecutionMode.BACKGROUND -> "Silent HUD"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.accent
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.background.copy(alpha = 0.65f))
                    .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                options.forEach { (mode, icon, desc) ->
                    val selected = activeMode == mode
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (selected) colors.accent.copy(alpha = 0.16f) else colors.background.copy(alpha = 0.0f))
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) colors.accent else colors.border.copy(alpha = 0.0f),
                                shape = RoundedCornerShape(9.dp)
                            )
                            .testTag("execution_mode_${mode.name.lowercase()}")
                            .clickable { onSelectMode(mode.name) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = "${mode.label} execution mode — $desc",
                            tint = if (selected) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) colors.accent else colors.textSecondary,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingPanelRow(label: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = JarvisTheme.colors
    JarvisCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, label, tint = colors.accent, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(12.dp))
            Text(label, style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Rounded.Launch, "Open $label", tint = colors.textSecondary, modifier = Modifier.size(18.dp))
        }
    }
}
