package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.ModelDiscoveryResult
import com.example.core.ProviderPresets
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.ui.components.HudIconButton
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProvidersSettingsScreen(
    settings: JarvisSettings,
    providers: List<ProviderProfileEntity>,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onDisableLocalOnly: () -> Unit,
    onSaveProvider: (
        existingId: String?, name: String, tabType: String, vendor: String,
        baseUrl: String, protocol: String, modelId: String, isFree: Boolean,
        apiKey: String, makeDefault: Boolean
    ) -> Unit,
    onSetDefault: (String) -> Unit,
    onDeleteProvider: (ProviderProfileEntity) -> Unit,
    onCancelDiscovery: () -> Unit,
    onDiscoverModels: suspend (baseUrl: String, protocol: String, apiKey: String?) -> ModelDiscoveryResult,
    onTestConnection: suspend (baseUrl: String, protocol: String, modelId: String, apiKey: String?) -> Pair<Boolean, String>,
    isVerifyingModels: Boolean = false,
    verifyProgress: String? = null,
    onReVerifyAllModels: () -> Unit = {},
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()

    var formTab by remember { mutableIntStateOf(0) } // 0=Direct API, 1=Custom API
    var selectedVendor by remember { mutableStateOf(ProviderPresets.directVendors.first().vendor) }
    var name by remember { mutableStateOf("Gemini Flash") }
    var baseUrl by remember { mutableStateOf(ProviderPresets.directVendors.first().baseUrl) }
    var protocol by remember { mutableStateOf(ProviderPresets.directVendors.first().protocol) }
    var modelId by remember { mutableStateOf(ProviderPresets.directVendors.first().defaultModel) }
    var apiKey by remember { mutableStateOf("") }
    var isFreeModel by remember { mutableStateOf(true) }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var statusText by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val defaultProvider = providers.firstOrNull { it.isDefault } ?: providers.firstOrNull()

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("AI Providers", "Encrypted via Android Keystore", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AnimatedVisibility(visible = settings.localOnly) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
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
                            "External Test Connection & Refresh Models calls are blocked until turned off.",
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
                        Text(
                            "Turn Off Local Only",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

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
                                        Text(
                                            mode.label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (sel) colors.accent else colors.textPrimary,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(mode.subtitle, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                                    }
                                }
                            }
                        }
                    }
                    SettingSwitchRow("Free Models Only (strict)", settings.freeModelsOnly) { v ->
                        onUpdateSettings { it.copy(freeModelsOnly = v) }
                    }
                    SettingSwitchRow("Local Only (block external network)", settings.localOnly) { v ->
                        onUpdateSettings { it.copy(localOnly = v) }
                    }
                }
            }

            if (providers.isNotEmpty()) {
                Text("Saved Profiles (${providers.size})", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                providers.forEach { p ->
                    JarvisCard(onClick = { onSetDefault(p.id) }, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${p.name}${if (p.isDefault) " • DEFAULT" else ""}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (p.isDefault) colors.accent else colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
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

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Add / Configure Provider", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    SecondaryTabRow(selectedTabIndex = formTab, containerColor = colors.surface, contentColor = colors.accent) {
                        Tab(
                            selected = formTab == 0,
                            onClick = {
                                onCancelDiscovery()
                                formTab = 0
                                val preset = ProviderPresets.byVendor(selectedVendor)
                                baseUrl = preset.baseUrl
                                protocol = preset.protocol
                                modelId = preset.defaultModel
                            },
                            text = { Text("Direct API", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                        Tab(
                            selected = formTab == 1,
                            onClick = {
                                onCancelDiscovery()
                                formTab = 1
                                protocol = "openai_compat"
                            },
                            text = { Text("Custom API", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                    }

                    if (formTab == 0) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            ProviderPresets.directVendors.forEach { preset ->
                                val sel = selectedVendor == preset.vendor
                                Surface(
                                    onClick = {
                                        onCancelDiscovery()
                                        selectedVendor = preset.vendor
                                        name = preset.vendor
                                        baseUrl = preset.baseUrl
                                        protocol = preset.protocol
                                        modelId = preset.defaultModel
                                        isFreeModel = preset.defaultModel.contains(":free")
                                    },
                                    modifier = Modifier.wrapContentWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                    border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                ) {
                                    Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                                        Text(
                                            preset.vendor,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (sel) colors.accent else colors.textPrimary,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            listOf("openai_compat" to "OpenAI Compatible", "gemini" to "Gemini", "anthropic" to "Anthropic").forEach { (proto, label) ->
                                val sel = protocol == proto
                                Surface(
                                    onClick = { onCancelDiscovery(); protocol = proto },
                                    modifier = Modifier.wrapContentWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                    border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                                ) {
                                    Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (sel) colors.accent else colors.textPrimary,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }

                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Profile Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = baseUrl, onValueChange = { onCancelDiscovery(); baseUrl = it }, label = { Text("Base URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { onCancelDiscovery(); apiKey = it },
                        label = { Text(if (formTab == 0) "API Key (encrypted locally)" else "API Key (optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("provider_api_key_input")
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(value = modelId, onValueChange = { modelId = it }, label = { Text("Model ID") }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(modifier = Modifier.width(6.dp))
                        HudIconButton(Icons.Rounded.Refresh, "Discover models", onClick = {
                            if (!busy) {
                                busy = true
                                scope.launch {
                                    val r = onDiscoverModels(baseUrl, protocol, apiKey.ifBlank { null })
                                    if (!r.cancelledAsStale) {
                                        discoveredModels = r.models
                                        statusText = r.message
                                        statusIsError = r.models.isEmpty() && r.message.contains("blocked", ignoreCase = true)
                                        if (r.models.isNotEmpty() && modelId.isBlank()) modelId = r.models.first()
                                    }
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
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (statusIsError) colors.error else colors.accent
                        )
                    }

                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        val (ok, msg) = onTestConnection(baseUrl, protocol, modelId, apiKey.ifBlank { null })
                                        statusText = msg
                                        statusIsError = !ok
                                        busy = false
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            modifier = Modifier.fillMaxWidth().testTag("provider_test_btn")
                        ) {
                            if (busy) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text(
                                    "Test Connection",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                if (!busy) {
                                    busy = true
                                    scope.launch {
                                        val r = onDiscoverModels(baseUrl, protocol, apiKey.ifBlank { null })
                                        if (!r.cancelledAsStale) {
                                            discoveredModels = r.models
                                            statusText = r.message
                                            statusIsError = r.models.isEmpty()
                                            if (r.models.isNotEmpty() && modelId.isBlank()) modelId = r.models.first()
                                        }
                                        busy = false
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            modifier = Modifier.fillMaxWidth().testTag("provider_refresh_models_btn")
                        ) {
                            Text(
                                "Refresh Models",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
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
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        modifier = Modifier.fillMaxWidth().testTag("provider_save_btn")
                    ) {
                        Text(
                            "Save Provider",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Dedicated Model Capability Slots with Auto-Verify Badges & Manual Dropdown Override
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                var chatSlot by remember(settings.chatModelId) { mutableStateOf(settings.chatModelId) }
                var voiceSlot by remember(settings.voiceLiveModelId) { mutableStateOf(settings.voiceLiveModelId) }
                var imageSlot by remember(settings.imageModelId) { mutableStateOf(settings.imageModelId) }
                var videoSlot by remember(settings.videoModelId) { mutableStateOf(settings.videoModelId) }
                var slotSavedNote by remember { mutableStateOf("") }

                val persistedModels = remember(settings.discoveredModelsCsv, discoveredModels) {
                    (discoveredModels + settings.discoveredModelsCsv.split(",").filter { it.isNotBlank() }).distinct()
                }

                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Model Capability Slots",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = onReVerifyAllModels,
                            enabled = !isVerifyingModels,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("reverify_models_btn")
                        ) {
                            Text(
                                if (isVerifyingModels) "Verifying..." else "Re-Verify All",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    AnimatedVisibility(visible = isVerifyingModels || !verifyProgress.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.raised)
                                .border(1.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isVerifyingModels) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = colors.accent,
                                    strokeWidth = 2.dp
                                )
                            }
                            Text(
                                verifyProgress.orEmpty().ifBlank { "Discovering & verifying free models..." },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f).testTag("verify_progress_text")
                            )
                        }
                    }

                    Text(
                        "JARVIS automatically discovers & verifies free working models on API key save. 100% AI API voice only — no robotic Android TTS.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )

                    CapabilitySlotField(
                        label = "Chat / Vision Model ID",
                        placeholder = "Uses provider default model if blank",
                        value = chatSlot,
                        verified = settings.chatModelVerified,
                        isFree = settings.chatModelFree,
                        options = persistedModels,
                        tag = "slot_chat_model_input",
                        onChange = { chatSlot = it; slotSavedNote = "" }
                    )
                    CapabilitySlotField(
                        label = "Voice / Live TTS Model ID",
                        placeholder = "gemini-2.5-flash-preview-tts",
                        value = voiceSlot,
                        verified = settings.voiceModelVerified,
                        isFree = settings.voiceModelFree,
                        options = persistedModels.filter {
                            val l = it.lowercase()
                            l.contains("tts") || l.contains("audio") || l.contains("live") || l.contains("realtime") || l.contains("speech") || l.contains("whisper")
                        }.ifEmpty { persistedModels },
                        tag = "slot_voice_model_input",
                        onChange = { voiceSlot = it; slotSavedNote = "" }
                    )
                    CapabilitySlotField(
                        label = "Image Generation Model ID",
                        placeholder = "imagen-3.0-generate-002",
                        value = imageSlot,
                        verified = settings.imageModelVerified,
                        isFree = settings.imageModelFree,
                        options = persistedModels.filter {
                            val l = it.lowercase()
                            l.contains("imagen") || l.contains("image") || l.contains("flux") || l.contains("dall")
                        }.ifEmpty { persistedModels },
                        tag = "slot_image_model_input",
                        onChange = { imageSlot = it; slotSavedNote = "" }
                    )
                    CapabilitySlotField(
                        label = "Video Generation Model ID",
                        placeholder = "veo-2.0-generate-001",
                        value = videoSlot,
                        verified = settings.videoModelVerified,
                        isFree = settings.videoModelFree,
                        options = persistedModels.filter {
                            val l = it.lowercase()
                            l.contains("veo") || l.contains("video") || l.contains("sora") || l.contains("kling")
                        }.ifEmpty { persistedModels },
                        tag = "slot_video_model_input",
                        onChange = { videoSlot = it; slotSavedNote = "" }
                    )

                    if (slotSavedNote.isNotBlank()) {
                        Text(slotSavedNote, style = MaterialTheme.typography.bodySmall, color = colors.success)
                    }
                    Button(
                        onClick = {
                            onUpdateSettings {
                                it.copy(
                                    chatModelId = chatSlot.trim(),
                                    voiceLiveModelId = voiceSlot.trim().ifBlank { "gemini-2.5-flash-preview-tts" },
                                    imageModelId = imageSlot.trim().ifBlank { "imagen-3.0-generate-002" },
                                    videoModelId = videoSlot.trim().ifBlank { "veo-2.0-generate-001" }
                                )
                            }
                            slotSavedNote = "Model capability slots saved."
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth().testTag("save_capability_slots_btn")
                    ) {
                        Text("Save Capability Slots", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilitySlotField(
    label: String,
    placeholder: String,
    value: String,
    verified: Boolean,
    isFree: Boolean,
    options: List<String>,
    tag: String,
    onChange: (String) -> Unit
) {
    val colors = JarvisTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.textPrimary, modifier = Modifier.weight(1f))
            if (verified) {
                Text(
                    if (isFree) "Verified Free" else "Verified",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.background,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.success)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (options.isNotEmpty()) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) {
                    Text(if (expanded) "Hide List" else "Pick Model", style = MaterialTheme.typography.labelSmall, color = colors.accent)
                }
            }
        }
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            placeholder = { Text(placeholder) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag(tag)
        )
        AnimatedVisibility(visible = expanded && options.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            ) {
                options.take(12).forEach { opt ->
                    FilterChip(
                        selected = value == opt,
                        onClick = {
                            onChange(opt)
                            expanded = false
                        },
                        label = {
                            Text(
                                opt.take(30),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
        }
    }
}
