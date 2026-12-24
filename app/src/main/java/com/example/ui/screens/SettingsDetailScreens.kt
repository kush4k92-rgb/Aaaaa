package com.example.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.BackupSummary
import com.example.core.ModelDiscoveryResult
import com.example.core.ProviderPresets
import com.example.core.StagedImport
import com.example.data.db.KnowledgeDocEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.db.SkillEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.ui.components.HudIconButton
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ProvidersSettingsScreen(
    settings: JarvisSettings,
    providers: List<ProviderProfileEntity>,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSaveProvider: (
        existingId: String?, name: String, tabType: String, vendor: String,
        baseUrl: String, protocol: String, modelId: String, isFree: Boolean,
        apiKey: String, makeDefault: Boolean
    ) -> Unit,
    onSetDefault: (String) -> Unit,
    onDeleteProvider: (ProviderProfileEntity) -> Unit,
    onDiscoverModels: suspend (baseUrl: String, protocol: String, apiKey: String?) -> ModelDiscoveryResult,
    onTestConnection: suspend (baseUrl: String, protocol: String, modelId: String, apiKey: String?) -> Pair<Boolean, String>,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()

    var formTab by remember { mutableIntStateOf(0) } // EXACTLY 2 tabs: 0=Direct API, 1=Custom API
    var selectedVendor by remember { mutableStateOf(ProviderPresets.directVendors.first().vendor) }
    var name by remember { mutableStateOf("Gemini Flash") }
    var baseUrl by remember { mutableStateOf(ProviderPresets.directVendors.first().baseUrl) }
    var protocol by remember { mutableStateOf(ProviderPresets.directVendors.first().protocol) }
    var modelId by remember { mutableStateOf(ProviderPresets.directVendors.first().defaultModel) }
    var apiKey by remember { mutableStateOf("") }
    var isFreeModel by remember { mutableStateOf(true) }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var statusText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val defaultProvider = providers.firstOrNull { it.isDefault } ?: providers.firstOrNull()

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("AI Providers", "Encrypted via Android Keystore", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Default Provider Summary Card
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Default Provider", style = MaterialTheme.typography.labelMedium, color = colors.accent)
                    Spacer(modifier = Modifier.height(4.dp))
                    if (defaultProvider == null) {
                        Text("None configured yet. Add your own key below.", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                    } else {
                        Text("${defaultProvider.name} (${defaultProvider.vendor})", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                        Text("Model: ${defaultProvider.modelId} • Keystore: ${if (defaultProvider.hasApiKey) "Stored" else "Optional"}", style = MaterialTheme.typography.bodySmall, color = colors.success)
                    }
                }
            }

            // 4 Smart Router Modes + Free Models Only toggle
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Smart Router Mode", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    RouterMode.entries.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            pair.forEach { mode ->
                                val sel = settings.routerMode == mode.name
                                Surface(
                                    onClick = { onUpdateSettings { it.copy(routerMode = mode.name) } },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                    border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(mode.label, style = MaterialTheme.typography.labelLarge, color = if (sel) colors.accent else colors.textPrimary)
                                        Text(mode.subtitle, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                                    }
                                }
                            }
                        }
                    }
                    SettingSwitchRow("Free Models Only (strict)", settings.freeModelsOnly) { v ->
                        onUpdateSettings { it.copy(freeModelsOnly = v) }
                    }
                }
            }

            // Saved profiles list
            if (providers.isNotEmpty()) {
                Text("Saved Profiles (${providers.size})", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                providers.forEach { p ->
                    JarvisCard(onClick = { onSetDefault(p.id) }, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${p.name}${if (p.isDefault) " • DEFAULT" else ""}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (p.isDefault) colors.accent else colors.textPrimary
                                )
                                Text("${p.vendor} • ${p.modelId}${if (p.isFreeModel) " • Free" else ""}", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteProvider(p) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete provider", tint = colors.error, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }

            // Add / Edit Provider Form with EXACTLY 2 tabs: Direct API & Custom API
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Add / Configure Provider", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    TabRow(selectedTabIndex = formTab, containerColor = colors.surface, contentColor = colors.accent) {
                        Tab(selected = formTab == 0, onClick = {
                            formTab = 0
                            val preset = ProviderPresets.byVendor(selectedVendor)
                            baseUrl = preset.baseUrl
                            protocol = preset.protocol
                            modelId = preset.defaultModel
                        }, text = { Text("Direct API") })
                        Tab(selected = formTab == 1, onClick = {
                            formTab = 1
                            protocol = "openai_compat"
                        }, text = { Text("Custom API") })
                    }

                    if (formTab == 0) {
                        // Direct vendor chips (Gemini, OpenAI, Claude, Grok, DeepSeek, OpenRouter)
                        ProviderPresets.directVendors.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                row.forEach { preset ->
                                    val sel = selectedVendor == preset.vendor
                                    Surface(
                                        onClick = {
                                            selectedVendor = preset.vendor
                                            name = preset.vendor
                                            baseUrl = preset.baseUrl
                                            protocol = preset.protocol
                                            modelId = preset.defaultModel
                                            isFreeModel = preset.defaultModel.contains(":free")
                                        },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                        border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                    ) {
                                        Box(modifier = Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                            Text(preset.vendor, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textPrimary)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            listOf("openai_compat" to "OpenAI Compat", "gemini" to "Gemini", "anthropic" to "Claude").forEach { (proto, label) ->
                                val sel = protocol == proto
                                Surface(
                                    onClick = { protocol = proto },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                    border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                ) {
                                    Box(modifier = Modifier.padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                        Text(label, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textPrimary)
                                    }
                                }
                            }
                        }
                    }

                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Profile Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text("Base URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text(if (formTab == 0) "API Key (encrypted locally)" else "API Key (optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("provider_api_key_input")
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = modelId,
                            onValueChange = { modelId = it },
                            label = { Text("Model ID") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        HudIconButton(Icons.Rounded.Refresh, "Discover models", onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch {
                                    val r = onDiscoverModels(baseUrl, protocol, apiKey.ifBlank { null })
                                    discoveredModels = r.models
                                    statusText = r.message
                                    if (r.models.isNotEmpty() && modelId.isBlank()) modelId = r.models.first()
                                    busy = false
                                }
                            }
                        })
                    }

                    if (discoveredModels.isNotEmpty()) {
                        Text("Discovered Models (tap to pick):", style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                        discoveredModels.take(8).chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                pair.forEach { m ->
                                    Surface(
                                        onClick = { modelId = m },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(8.dp),
                                        color = colors.raised,
                                        border = BorderStroke(1.dp, if (modelId == m) colors.accent else colors.border)
                                    ) {
                                        Text(m, style = MaterialTheme.typography.labelSmall, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(8.dp))
                                    }
                                }
                            }
                        }
                    }

                    SettingSwitchRow("Mark as Free Model", isFreeModel) { isFreeModel = it }

                    if (statusText.isNotBlank()) {
                        Text(statusText, style = MaterialTheme.typography.bodySmall, color = colors.accent)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        val (_, msg) = onTestConnection(baseUrl, protocol, modelId, apiKey.ifBlank { null })
                                        statusText = msg
                                        busy = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            else Text("Test Connection")
                        }
                        Button(
                            onClick = {
                                onSaveProvider(
                                    null,
                                    name.ifBlank { if (formTab == 0) selectedVendor else "Custom API" },
                                    if (formTab == 0) "DIRECT" else "CUSTOM",
                                    if (formTab == 0) selectedVendor else "Custom",
                                    baseUrl,
                                    protocol,
                                    modelId,
                                    isFreeModel,
                                    apiKey,
                                    true
                                )
                                apiKey = ""
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            modifier = Modifier.weight(1f).testTag("provider_save_btn")
                        ) {
                            Text("Save", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun IntelligenceSettingsScreen(
    settings: JarvisSettings,
    memories: List<MemoryItemEntity>,
    skills: List<SkillEntity>,
    docs: List<KnowledgeDocEntity>,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSaveMemory: (label: String, value: String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onClearMemories: () -> Unit,
    onToggleSkill: (String, Boolean) -> Unit,
    onImportCustomSkill: (name: String, desc: String, hint: String) -> Unit,
    onDeleteCustomSkill: (String) -> Unit,
    onImportDocUri: (android.net.Uri) -> Unit,
    onDeleteDoc: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var instr by remember(settings.customInstructions) { mutableStateOf(settings.customInstructions) }
    var memLabel by remember { mutableStateOf("") }
    var memValue by remember { mutableStateOf("") }
    var memSearch by remember { mutableStateOf("") }
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }

    val docLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDocUri(uri)
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Intelligence & Mind", "Instructions, Memory, Skills & Knowledge", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Custom Instructions
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Custom Instructions", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedTextField(value = instr, onValueChange = { instr = it }, minLines = 3, placeholder = { Text("Tone, formatting, domain rules...") }, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { onUpdateSettings { it.copy(customInstructions = instr.trim()) } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save Instructions", fontWeight = FontWeight.Bold) }
                }
            }

            // Memory Management
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Memory (${memories.size})", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                        if (memories.isNotEmpty()) {
                            TextButton(onClick = onClearMemories) { Text("Clear All", color = colors.error) }
                        }
                    }
                    OutlinedTextField(value = memSearch, onValueChange = { memSearch = it }, placeholder = { Text("Search memory...") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = memLabel, onValueChange = { memLabel = it }, label = { Text("Key / Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = memValue, onValueChange = { memValue = it }, label = { Text("Fact / Preference") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { if (memLabel.isNotBlank() && memValue.isNotBlank()) { onSaveMemory(memLabel, memValue); memLabel = ""; memValue = "" } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save Memory", fontWeight = FontWeight.Bold) }
                    memories.filter { memSearch.isBlank() || it.label.contains(memSearch, true) || it.value.contains(memSearch, true) }.forEach { m ->
                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.raised).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(m.label, style = MaterialTheme.typography.labelLarge, color = colors.accent)
                                Text(m.value, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteMemory(m.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete memory", tint = colors.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            // Skill Registry
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Automatic Skill Registry (${skills.count { it.isEnabled }}/${skills.size} active)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedTextField(value = skillName, onValueChange = { skillName = it }, label = { Text("Import custom skill name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = skillDesc, onValueChange = { skillDesc = it }, label = { Text("Description / behavior") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { if (skillName.isNotBlank()) { onImportCustomSkill(skillName, skillDesc, ""); skillName = ""; skillDesc = "" } }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import Skill")
                    }
                    skills.forEach { s ->
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(s.name, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                Text(s.description, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (!s.isBuiltIn) {
                                Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteCustomSkill(s.id) }, contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.DeleteOutline, "Remove custom skill", tint = colors.error, modifier = Modifier.size(18.dp))
                                }
                            }
                            Switch(
                                checked = s.isEnabled,
                                onCheckedChange = { onToggleSkill(s.id, it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent)
                            )
                        }
                    }
                }
            }

            // Knowledge Base (SAF import TXT/MD/PDF/ZIP)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Knowledge Base (${docs.size} indexed)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedButton(
                        onClick = { docLauncher.launch(arrayOf("text/plain", "text/markdown", "application/pdf", "application/zip", "*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.UploadFile, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Import TXT / MD / PDF / ZIP")
                    }
                    docs.forEach { d ->
                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.raised).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(d.title, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${d.chunkCount} chunk(s) • ${d.sizeBytes} bytes", style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteDoc(d.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Remove document", tint = colors.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun VisionSettingsScreen(
    settings: JarvisSettings,
    onUpdate: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Vision & Attachments", "Camera, OCR & retention preferences", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingSwitchRow("Enable OCR Tagging", settings.ocrEnabled) { v -> onUpdate { it.copy(ocrEnabled = v) } }
                    SettingSwitchRow("Numbered Object Tracking Chips", settings.stableObjectChips) { v -> onUpdate { it.copy(stableObjectChips = v) } }
                    SettingSwitchRow("Attach Voice Context in Vision", settings.autoAttachVoiceContext) { v -> onUpdate { it.copy(autoAttachVoiceContext = v) } }
                }
            }
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Supported Formats", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Text("Images (PNG, JPG, WebP), Documents (TXT, MD, PDF, JSON, CSV), Archives (ZIP).", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Attachment Retention", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(7, 30, 90, 365).forEach { days ->
                            val sel = settings.attachmentRetentionDays == days
                            Surface(
                                onClick = { onUpdate { it.copy(attachmentRetentionDays = days) } },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                            ) {
                                Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text("${days}d", style = MaterialTheme.typography.labelLarge, color = if (sel) colors.accent else colors.textPrimary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BackupSettingsScreen(
    settings: JarvisSettings,
    summary: BackupSummary?,
    stagedImport: StagedImport?,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onFolderPicked: (android.net.Uri) -> Unit,
    onExportAll: () -> Unit,
    onStageImport: (android.net.Uri) -> Unit,
    onConfirmImport: () -> Unit,
    onDismissImport: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            onFolderPicked(uri)
        }
    }

    val importFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onStageImport(uri)
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Folder Sync & Backup", "Portable SAF archive (secrets excluded)", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingSwitchRow("Auto Backup", settings.autoBackupEnabled) { v -> onUpdateSettings { it.copy(autoBackupEnabled = v) } }
                    Text("Local Room DB saves remain always active regardless of this toggle.", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Remembered Backup Folder (SAF)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Text(
                        settings.backupFolderLabel.ifBlank { "No folder linked yet" },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (settings.backupFolderLabel.isBlank()) colors.textSecondary else colors.accent
                    )
                    OutlinedButton(onClick = { folderLauncher.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (settings.backupFolderUri.isBlank()) "Select Backup Folder" else "Change Folder")
                    }
                    if (settings.lastBackupAt > 0L) {
                        val dateStr = SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date(settings.lastBackupAt))
                        Text("Last export: $dateStr", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Included Data Summary", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    if (summary != null) {
                        Text("• ${summary.threadCount} chat threads (${summary.messageCount} messages)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• ${summary.projectCount} projects • ${summary.taskCount} tasks", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• ${summary.memoryCount} memories • ${summary.skillCount} skills • ${summary.knowledgeCount} knowledge docs", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• API keys & Keystore secrets are NEVER exported.", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onExportAll,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    modifier = Modifier.weight(1f)
                ) { Text("Export All", fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    onClick = { importFileLauncher.launch(arrayOf("application/json", "*/*")) },
                    modifier = Modifier.weight(1f)
                ) { Text("Import All") }
            }
        }
    }

    // Staged Import Validation & Conflict Preview Dialog
    stagedImport?.let { staged ->
        AlertDialog(
            onDismissRequest = onDismissImport,
            containerColor = colors.surface,
            title = { Text("Confirm Staged Restore", color = colors.textPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Archive verified (SHA-256: ${staged.checksum}...)", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    Text("Chats: ${staged.threadCount} (${staged.messageCount} msgs)", color = colors.textPrimary)
                    Text("Projects: ${staged.projectCount} • Tasks: ${staged.taskCount}", color = colors.textPrimary)
                    Text("Memories: ${staged.memoryCount}", color = colors.textPrimary)
                    Text("Detected ID conflicts to merge: ${staged.conflictCount}", color = if (staged.conflictCount > 0) colors.warning else colors.textSecondary)
                }
            },
            confirmButton = {
                Button(onClick = onConfirmImport, colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background)) {
                    Text("Merge & Restore")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissImport) { Text("Cancel", color = colors.textSecondary) }
            }
        )
    }
}
