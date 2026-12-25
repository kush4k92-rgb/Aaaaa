package com.example.ui.screens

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.AutoVerifyReport
import com.example.core.ModelDiscoveryResult
import com.example.core.ProviderPresets
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shared model grouping helper so ALL fetched API models appear in searchable slot pickers,
 * organized into Recommended / Verified at the top and All Available Models below.
 */
object ProviderModelPickerHelper {
    fun buildGroupedModels(
        allFetchedModels: List<String>,
        selectedModel: String,
        verified: Boolean,
        slotKey: String
    ): Pair<List<String>, List<String>> {
        val cleanSelected = stripModelsPrefix(selectedModel)
        val combined = buildList {
            if (cleanSelected.isNotBlank()) add(cleanSelected)
            addAll(allFetchedModels.map { stripModelsPrefix(it) })
        }.filter { it.isNotBlank() }.distinct()

        val recommended = combined.filter { m ->
            (verified && m == cleanSelected) || when (slotKey) {
                "voice" -> isVoiceSlotModel(m)
                "image" -> isImageSlotModel(m)
                "video" -> isVideoSlotModel(m)
                else -> isChatSlotModel(m)
            }
        }
        val recommendedSet = recommended.toSet()
        val others = combined.filterNot { it in recommendedSet }.sorted()
        return recommended to others
    }
}

private data class ActiveModelSheet(
    val slotKey: String,
    val title: String,
    val selectedModel: String,
    val verified: Boolean,
    val onSelect: (String) -> Unit
)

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
    onTestAndVerify: (suspend (baseUrl: String, protocol: String, modelId: String, apiKey: String?) -> AutoVerifyReport)? = null,
    onSelectCapabilitySlot: (slot: String, modelId: String) -> Unit = { _, _ -> },
    isVerifyingModels: Boolean = false,
    verifyingMediaSlot: String? = null,
    verifyProgress: String? = null,
    onReVerifyAllModels: () -> Unit = {},
    onVerifyMediaSlot: (slot: String) -> Unit = {},
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val defaultProvider = remember(providers) { providers.firstOrNull { it.isDefault } ?: providers.firstOrNull() }

    var formTab by remember { mutableIntStateOf(if (defaultProvider?.tabType == "CUSTOM") 1 else 0) }
    var selectedVendor by remember {
        mutableStateOf(
            defaultProvider?.takeIf { it.tabType == "DIRECT" }?.vendor
                ?: ProviderPresets.directVendors.first().vendor
        )
    }
    var baseUrl by remember {
        mutableStateOf(defaultProvider?.baseUrl ?: ProviderPresets.directVendors.first().baseUrl)
    }
    var protocol by remember {
        mutableStateOf(
            inferProtocol(
                defaultProvider?.baseUrl ?: ProviderPresets.directVendors.first().baseUrl,
                defaultProvider?.protocol ?: ProviderPresets.directVendors.first().protocol
            )
        )
    }
    var modelId by remember {
        mutableStateOf(
            settings.chatModelId
                .ifBlank { defaultProvider?.modelId.orEmpty() }
                .ifBlank { ProviderPresets.directVendors.first().defaultModel }
        )
    }
    var apiKey by remember { mutableStateOf("") }
    var showProviderForm by remember { mutableStateOf(false) }
    var editingProfileId by remember { mutableStateOf<String?>(null) }
    var editingProfileLabel by remember { mutableStateOf("") }
    var editingProfileHasKey by remember { mutableStateOf(false) }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var statusText by remember { mutableStateOf("") }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var lastAutoFetchKey by remember { mutableStateOf("") }
    var activeModelSheet by remember { mutableStateOf<ActiveModelSheet?>(null) }

    LaunchedEffect(settings.chatModelId) {
        if (editingProfileId == null && settings.chatModelId.isNotBlank() && isChatSlotModel(settings.chatModelId)) {
            modelId = settings.chatModelId
        }
    }

    val allKnownModels = remember(discoveredModels, settings.discoveredModelsCsv) {
        val persisted = settings.discoveredModelsCsv.split(",").map { stripModelsPrefix(it) }.filter { it.isNotBlank() }
        val fresh = discoveredModels.map { stripModelsPrefix(it) }.filter { it.isNotBlank() }
        (fresh + persisted).distinct().sorted()
    }

    LaunchedEffect(apiKey, baseUrl, protocol) {
        val trimmed = apiKey.trim()
        if (trimmed.length >= 16 && !settings.localOnly && trimmed != lastAutoFetchKey) {
            delay(700L)
            if (apiKey.trim() == trimmed && !busy) {
                lastAutoFetchKey = trimmed
                val effectiveProto = inferProtocol(baseUrl, protocol)
                protocol = effectiveProto
                busy = true
                val res = onDiscoverModels(baseUrl, effectiveProto, trimmed)
                if (!res.cancelledAsStale) {
                    if (res.ok && res.models.isNotEmpty()) {
                        discoveredModels = res.models.map { stripModelsPrefix(it) }.distinct()
                        val firstChat = discoveredModels.firstOrNull { isChatSlotModel(it) } ?: discoveredModels.first()
                        if (modelId.isBlank()) {
                            modelId = firstChat
                        }
                        statusText = "Fetched ${discoveredModels.size} live models."
                        statusIsError = false
                    } else {
                        statusText = res.message
                        statusIsError = true
                    }
                }
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(scrollState)
    ) {
        SubScreenHeader("AI Providers", "Encrypted via Android Keystore", onBack)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AnimatedVisibility(visible = settings.localOnly) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Local Only is blocking external AI calls",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.warning,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onDisableLocalOnly,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp)
                    ) {
                        Text("Turn Off", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }

            // CARD 1: Router & Mode
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Router & Mode",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )

                    val activeMode = RouterMode.fromName(settings.routerMode)
                    CompactDropdownRow(
                        labelText = "Smart Router Mode: ${activeMode.label}",
                        options = RouterMode.entries.map { it.name to "${it.label} — ${it.subtitle}" },
                        selectedKey = activeMode.name,
                        testTag = "router_mode_dropdown",
                        onSelect = { key -> onUpdateSettings { it.copy(routerMode = key) } }
                    )

                    CompactSwitchRow(
                        label = "Free Models Only",
                        checked = settings.freeModelsOnly,
                        testTag = "free_models_only_switch",
                        onCheckedChange = { v -> onUpdateSettings { it.copy(freeModelsOnly = v) } }
                    )
                    CompactSwitchRow(
                        label = "Local Only (block external network)",
                        checked = settings.localOnly,
                        testTag = "local_only_switch",
                        onCheckedChange = { v -> onUpdateSettings { it.copy(localOnly = v) } }
                    )
                }
            }

            // + Add Provider trigger button (keeps screen clean when form is collapsed)
            Button(
                onClick = {
                    if (showProviderForm && editingProfileId == null) {
                        showProviderForm = false
                        onCancelDiscovery()
                    } else {
                        onCancelDiscovery()
                        editingProfileId = null
                        editingProfileLabel = ""
                        editingProfileHasKey = false
                        formTab = 0
                        val preset = ProviderPresets.directVendors.first()
                        selectedVendor = preset.vendor
                        baseUrl = preset.baseUrl
                        protocol = preset.protocol
                        modelId = preset.defaultModel
                        apiKey = ""
                        statusText = ""
                        statusIsError = false
                        lastAutoFetchKey = ""
                        showProviderForm = true
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent.copy(alpha = 0.16f),
                    contentColor = colors.accent
                ),
                border = BorderStroke(1.2.dp, colors.accent.copy(alpha = 0.7f)),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("add_provider_btn")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "Add provider",
                    tint = colors.accent,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (showProviderForm && editingProfileId == null) "Hide Provider Form" else "Add Provider",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.accent,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            // CARD 2: Collapsible Add / Edit Provider Form (hidden by default)
            AnimatedVisibility(visible = showProviderForm) {
            JarvisCard(modifier = Modifier.fillMaxWidth().testTag("provider_form_card")) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AnimatedVisibility(visible = editingProfileId != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.accent.copy(alpha = 0.12f))
                                .border(1.dp, colors.accent.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("editing_provider_banner"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Edit,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Editing: ${editingProfileLabel.ifBlank { selectedVendor }}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.accent,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "Cancel",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textPrimary,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("cancel_edit_provider_btn")
                                    .clickable {
                                        editingProfileId = null
                                        editingProfileLabel = ""
                                        editingProfileHasKey = false
                                        apiKey = ""
                                        statusText = ""
                                        showProviderForm = false
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = if (editingProfileId != null) "Update Provider" else "Add / Configure Provider",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )

                    // Direct API / Custom API tabs
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            listOf(0 to "Direct API", 1 to "Custom API").forEach { (idx, label) ->
                                val selected = formTab == idx
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .clickable {
                                            onCancelDiscovery()
                                            formTab = idx
                                            if (idx == 0) {
                                                val preset = ProviderPresets.byVendor(selectedVendor)
                                                baseUrl = preset.baseUrl
                                                protocol = preset.protocol
                                                if (modelId.isBlank()) {
                                                    modelId = preset.defaultModel
                                                }
                                            } else {
                                                protocol = inferProtocol(baseUrl, protocol)
                                            }
                                        },
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) colors.accent else colors.textSecondary,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(vertical = 8.dp)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(if (selected) 2.5.dp else 1.dp)
                                            .background(if (selected) colors.accent else colors.border)
                                    )
                                }
                            }
                        }
                    }

                    if (formTab == 0) {
                        CompactDropdownRow(
                            labelText = "Provider: $selectedVendor",
                            options = ProviderPresets.directVendors.map { it.vendor to it.vendor },
                            selectedKey = selectedVendor,
                            testTag = "provider_vendor_dropdown",
                            onSelect = { vendorName ->
                                onCancelDiscovery()
                                val preset = ProviderPresets.byVendor(vendorName)
                                selectedVendor = preset.vendor
                                baseUrl = preset.baseUrl
                                protocol = preset.protocol
                                modelId = preset.defaultModel
                                discoveredModels = emptyList()
                                statusText = ""
                                lastAutoFetchKey = ""
                            }
                        )
                    } else {
                        val protoLabel = when (protocol) {
                            "gemini" -> "Gemini REST"
                            "anthropic" -> "Anthropic"
                            else -> "OpenAI Compatible"
                        }
                        CompactDropdownRow(
                            labelText = "Protocol: $protoLabel",
                            options = listOf(
                                "openai_compat" to "OpenAI Compatible",
                                "gemini" to "Gemini REST",
                                "anthropic" to "Anthropic"
                            ),
                            selectedKey = protocol,
                            testTag = "custom_protocol_dropdown",
                            onSelect = { picked ->
                                onCancelDiscovery()
                                protocol = inferProtocol(baseUrl, picked)
                            }
                        )
                        SlimInputField(
                            value = baseUrl,
                            onValueChange = { updated ->
                                onCancelDiscovery()
                                baseUrl = updated
                                protocol = inferProtocol(updated, protocol)
                            },
                            placeholder = "Base URL (e.g. https://api.openai.com/v1)",
                            testTag = "provider_base_url_input"
                        )
                    }

                    SlimInputField(
                        value = apiKey,
                        onValueChange = {
                            onCancelDiscovery()
                            apiKey = it
                        },
                        placeholder = if ((editingProfileId != null && editingProfileHasKey) || (editingProfileId == null && formTab == 0 && defaultProvider?.hasApiKey == true)) {
                            "Leave blank to keep encrypted key"
                        } else if (formTab == 0) {
                            "API Key (encrypted locally)"
                        } else {
                            "API Key (optional for local)"
                        },
                        isPassword = true,
                        leadingLock = true,
                        floatingLabel = "API Key (encrypted locally)",
                        testTag = "provider_api_key_input"
                    )

                    // Slim Model ID searchable picker trigger + inline Refresh icon button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val displayModel = stripModelsPrefix(modelId).ifBlank { "Select model" }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.background.copy(alpha = 0.55f))
                                .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                                .testTag("provider_model_dropdown")
                                .clickable {
                                    activeModelSheet = ActiveModelSheet(
                                        slotKey = "chat",
                                        title = "Select Model ID (${allKnownModels.size} fetched)",
                                        selectedModel = modelId,
                                        verified = settings.chatModelVerified,
                                        onSelect = { picked ->
                                            val clean = stripModelsPrefix(picked)
                                            modelId = clean
                                            onSelectCapabilitySlot("chat", clean)
                                        }
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "Model ID",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = colors.textSecondary,
                                maxLines = 1
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = displayModel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    Icons.Rounded.ArrowDropDown,
                                    contentDescription = "Choose Model ID",
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("provider_refresh_models_btn")
                                .clickable(enabled = !busy) {
                                    busy = true
                                    val effectiveProto = inferProtocol(baseUrl, protocol)
                                    protocol = effectiveProto
                                    scope.launch {
                                        val r = onDiscoverModels(baseUrl, effectiveProto, apiKey.ifBlank { null })
                                        if (!r.cancelledAsStale) {
                                            if (r.ok && r.models.isNotEmpty()) {
                                                discoveredModels = r.models.map { stripModelsPrefix(it) }.distinct()
                                                if (modelId.isBlank()) {
                                                    modelId = discoveredModels.firstOrNull { isChatSlotModel(it) }
                                                        ?: discoveredModels.first()
                                                }
                                                statusText = "Fetched ${discoveredModels.size} live models."
                                                statusIsError = false
                                            } else {
                                                statusText = r.message
                                                statusIsError = true
                                            }
                                        }
                                        busy = false
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.raised)
                                    .border(1.dp, colors.border, RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (busy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = colors.accent,
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        Icons.Rounded.Refresh,
                                        contentDescription = "Fetch models",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (statusText.isNotBlank()) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (statusIsError) colors.error else colors.success,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("provider_status_text")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                onCancelDiscovery()
                                editingProfileId = null
                                editingProfileLabel = ""
                                editingProfileHasKey = false
                                apiKey = ""
                                statusText = ""
                                statusIsError = false
                                showProviderForm = false
                            },
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, colors.border),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("provider_cancel_btn")
                        ) {
                            Text(
                                "Cancel",
                                color = colors.textSecondary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        Button(
                            onClick = {
                                val effectiveProto = inferProtocol(baseUrl, protocol)
                                val cleanModel = stripModelsPrefix(modelId)
                                val effectiveVendor = if (formTab == 0) selectedVendor else "Custom"
                                val wasEditing = editingProfileId != null
                                val targetId = editingProfileId
                                val targetName = if (wasEditing && editingProfileLabel.isNotBlank()) editingProfileLabel else effectiveVendor
                                onSaveProvider(
                                    targetId,
                                    targetName,
                                    if (formTab == 0) "DIRECT" else "CUSTOM",
                                    effectiveVendor,
                                    baseUrl,
                                    effectiveProto,
                                    cleanModel,
                                    cleanModel.contains("flash", ignoreCase = true) || cleanModel.contains(":free", ignoreCase = true),
                                    apiKey,
                                    true
                                )
                                editingProfileId = null
                                editingProfileLabel = ""
                                editingProfileHasKey = false
                                apiKey = ""
                                statusText = ""
                                statusIsError = false
                                showProviderForm = false
                            },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.background
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("provider_save_btn")
                        ) {
                            Text(
                                if (editingProfileId != null) "Update Provider" else "Save Provider",
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            }

            // Saved Providers list (prominent, editable in-place)
            JarvisCard(modifier = Modifier.fillMaxWidth().testTag("saved_providers_card")) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        "Saved Providers (${providers.size})",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (providers.isEmpty()) {
                        Text(
                            "No API keys saved yet. Tap + Add Provider above to connect directly.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    } else {
                        providers.forEachIndexed { idx, p ->
                            if (idx > 0) {
                                HorizontalDivider(color = colors.border.copy(alpha = 0.5f), thickness = 0.5.dp)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clickable { onSetDefault(p.id) }
                                    .padding(vertical = 4.dp)
                                    .testTag("saved_provider_row_${p.id}"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (p.isDefault) colors.success else colors.border)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = p.name.ifBlank { p.vendor },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (p.isDefault) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (p.isDefault) colors.textPrimary else colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = buildString {
                                            append(stripModelsPrefix(p.modelId).ifBlank { "default model" })
                                            if (p.isDefault) append(" • Active")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (p.isDefault) colors.accent else colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("edit_provider_btn_${p.id}")
                                        .clickable {
                                            onCancelDiscovery()
                                            editingProfileId = p.id
                                            editingProfileLabel = p.name.ifBlank { p.vendor }
                                            editingProfileHasKey = p.hasApiKey
                                            formTab = if (p.tabType == "CUSTOM") 1 else 0
                                            if (p.tabType == "DIRECT") {
                                                selectedVendor = p.vendor
                                            }
                                            baseUrl = p.baseUrl
                                            protocol = inferProtocol(p.baseUrl, p.protocol)
                                            modelId = stripModelsPrefix(p.modelId.ifBlank { settings.chatModelId })
                                            apiKey = ""
                                            lastAutoFetchKey = ""
                                            statusText = "Editing ${p.name.ifBlank { p.vendor }} — leave key blank to keep saved encrypted key."
                                            statusIsError = false
                                            showProviderForm = true
                                            scope.launch { scrollState.animateScrollTo(0) }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.Edit,
                                        contentDescription = "Edit provider",
                                        tint = colors.accent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("delete_provider_btn_${p.id}")
                                        .clickable {
                                            if (editingProfileId == p.id) {
                                                editingProfileId = null
                                                editingProfileLabel = ""
                                                editingProfileHasKey = false
                                                apiKey = ""
                                                showProviderForm = false
                                            }
                                            onDeleteProvider(p)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = "Delete provider",
                                        tint = colors.error.copy(alpha = 0.85f),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // CARD 3: Image & Video Model Slots ONLY (Chat, Vision & Voice run via Direct API without verification)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Image & Video Model Slots",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Chat, Vision & Voice run directly. Verify Image/Video models here.",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.textSecondary
                        )
                    }

                    AnimatedVisibility(visible = verifyingMediaSlot != null && !verifyProgress.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.raised)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                color = colors.accent,
                                strokeWidth = 2.dp
                            )
                            Text(
                                verifyProgress.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("verify_progress_text")
                            )
                        }
                    }

                    CapabilitySlotTwoRowCard(
                        slotLabel = "Image Generation Model",
                        selectedModel = settings.imageModelId,
                        verified = settings.imageModelVerified,
                        isFree = settings.imageModelFree,
                        hasFetchedModels = allKnownModels.isNotEmpty(),
                        isVerifying = verifyingMediaSlot == "image",
                        testTag = "slot_image_model_input",
                        verifyTestTag = "verify_image_model_btn",
                        onVerifyClick = { onVerifyMediaSlot("image") },
                        onClick = {
                            activeModelSheet = ActiveModelSheet(
                                slotKey = "image",
                                title = "Image Generation Model",
                                selectedModel = settings.imageModelId,
                                verified = settings.imageModelVerified,
                                onSelect = { picked ->
                                    onSelectCapabilitySlot("image", stripModelsPrefix(picked))
                                }
                            )
                        }
                    )

                    CapabilitySlotTwoRowCard(
                        slotLabel = "Video Generation Model",
                        selectedModel = settings.videoModelId,
                        verified = settings.videoModelVerified,
                        isFree = settings.videoModelFree,
                        hasFetchedModels = allKnownModels.isNotEmpty(),
                        isVerifying = verifyingMediaSlot == "video",
                        testTag = "slot_video_model_input",
                        verifyTestTag = "verify_video_model_btn",
                        onVerifyClick = { onVerifyMediaSlot("video") },
                        onClick = {
                            activeModelSheet = ActiveModelSheet(
                                slotKey = "video",
                                title = "Video Generation Model",
                                selectedModel = settings.videoModelId,
                                verified = settings.videoModelVerified,
                                onSelect = { picked ->
                                    onSelectCapabilitySlot("video", stripModelsPrefix(picked))
                                }
                            )
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
        }
    }

    activeModelSheet?.let { sheet ->
        ModelPickerBottomSheet(
            title = sheet.title,
            slotKey = sheet.slotKey,
            allModels = allKnownModels,
            selectedModel = sheet.selectedModel,
            verified = sheet.verified,
            onDismiss = { activeModelSheet = null },
            onSelect = { picked ->
                sheet.onSelect(picked)
                activeModelSheet = null
            }
        )
    }
}

@Composable
private fun CapabilitySlotTwoRowCard(
    slotLabel: String,
    selectedModel: String,
    verified: Boolean,
    isFree: Boolean,
    hasFetchedModels: Boolean,
    isVerifying: Boolean = false,
    testTag: String,
    verifyTestTag: String,
    onVerifyClick: () -> Unit,
    onClick: () -> Unit
) {
    val colors = JarvisTheme.colors
    val rawClean = stripModelsPrefix(selectedModel)
    val displayValue = when {
        rawClean.isNotBlank() -> rawClean
        hasFetchedModels -> "Tap to select model"
        else -> "Fetch models or select slot"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.background.copy(alpha = 0.55f))
            .border(1.dp, if (verified && rawClean.isNotBlank()) colors.success.copy(alpha = 0.4f) else colors.border, RoundedCornerShape(10.dp))
            .testTag(testTag)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // Top sub-row: slot label + compact Free / Verified badges
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = slotLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                color = colors.textSecondary,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            if (isFree && rawClean.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(colors.accent.copy(alpha = 0.16f))
                        .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(50))
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = "Free",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                        color = colors.accent,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            if (rawClean.isNotBlank()) {
                val badgeColor = if (verified) colors.success else colors.warning
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(badgeColor.copy(alpha = 0.16f))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(badgeColor)
                    )
                    Text(
                        text = if (verified) "Verified" else "Unverified",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                        color = badgeColor,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        // Main row: full readable model name + chevron + dedicated Verify button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = displayValue,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp),
                color = if (rawClean.isBlank()) colors.textSecondary else colors.textPrimary,
                fontWeight = if (rawClean.isNotBlank()) FontWeight.Medium else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Rounded.ArrowDropDown,
                contentDescription = "Select $slotLabel model",
                tint = colors.accent,
                modifier = Modifier.size(20.dp)
            )
            Surface(
                onClick = onVerifyClick,
                enabled = !isVerifying && rawClean.isNotBlank(),
                shape = RoundedCornerShape(50),
                color = colors.accent.copy(alpha = if (rawClean.isNotBlank()) 0.14f else 0.06f),
                border = BorderStroke(
                    1.dp,
                    if (rawClean.isNotBlank()) colors.accent.copy(alpha = 0.65f) else colors.border
                ),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag(verifyTestTag)
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isVerifying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            color = colors.accent,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Text(
                            text = "Verify",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (rawClean.isNotBlank()) colors.accent else colors.textSecondary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerBottomSheet(
    title: String,
    slotKey: String,
    allModels: List<String>,
    selectedModel: String,
    verified: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    val colors = JarvisTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val cleanSelected = stripModelsPrefix(selectedModel)

    val (recommendedAll, othersAll) = remember(allModels, cleanSelected, verified, slotKey) {
        ProviderModelPickerHelper.buildGroupedModels(allModels, cleanSelected, verified, slotKey)
    }

    val filteredRec = remember(recommendedAll, query) {
        if (query.isBlank()) recommendedAll else recommendedAll.filter { it.contains(query.trim(), ignoreCase = true) }
    }
    val filteredOthers = remember(othersAll, query) {
        if (query.isBlank()) othersAll else othersAll.filter { it.contains(query.trim(), ignoreCase = true) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        contentColor = colors.textPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${filteredRec.size + filteredOthers.size} model(s) shown",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close model picker", tint = colors.textSecondary)
                }
            }

            // Search bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.background)
                    .border(1.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            "Search all fetched models...",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                        cursorBrush = SolidColor(colors.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("model_picker_search_input")
                    )
                }
                if (query.isNotEmpty()) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Clear search",
                        tint = colors.textSecondary,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { query = "" }
                    )
                }
            }

            if (filteredRec.isEmpty() && filteredOthers.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (query.isNotBlank()) "No models match \"$query\"." else "No models fetched yet. Tap Refresh in Add / Configure Provider.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (filteredRec.isNotEmpty()) {
                        item(key = "header_recommended") {
                            Text(
                                text = "Recommended / Verified (${filteredRec.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                            )
                        }
                        items(filteredRec, key = { "rec_$it" }) { opt ->
                            ModelSheetRow(
                                modelName = opt,
                                isSelected = opt == cleanSelected,
                                verified = verified && opt == cleanSelected,
                                onClick = { onSelect(opt) }
                            )
                        }
                    }
                    if (filteredOthers.isNotEmpty()) {
                        item(key = "header_all") {
                            Text(
                                text = "All Available Models (${filteredOthers.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.textSecondary,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
                            )
                        }
                        items(filteredOthers, key = { "all_$it" }) { opt ->
                            ModelSheetRow(
                                modelName = opt,
                                isSelected = opt == cleanSelected,
                                verified = verified && opt == cleanSelected,
                                onClick = { onSelect(opt) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSheetRow(
    modelName: String,
    isSelected: Boolean,
    verified: Boolean,
    onClick: () -> Unit
) {
    val colors = JarvisTheme.colors
    val looksFree = modelName.lowercase().let {
        it.contains(":free") || it.contains("flash") || it.contains("free")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (isSelected) colors.accent.copy(alpha = 0.14f) else colors.raised.copy(alpha = 0.55f))
            .border(
                1.dp,
                if (isSelected) colors.accent.copy(alpha = 0.7f) else colors.border.copy(alpha = 0.6f),
                RoundedCornerShape(10.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = modelName,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = if (isSelected) colors.accent else colors.textPrimary,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (looksFree) {
            Text(
                text = "Free",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                color = colors.accent,
                fontWeight = FontWeight.Bold
            )
        }
        if (verified) {
            Text(
                text = "Verified",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                color = colors.success,
                fontWeight = FontWeight.Bold
            )
        }
        if (isSelected) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = "Selected",
                tint = colors.accent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CompactDropdownRow(
    labelText: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    testTag: String,
    onSelect: (String) -> Unit
) {
    val colors = JarvisTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.background.copy(alpha = 0.55f))
                .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                .testTag(testTag)
                .clickable { expanded = true }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = labelText,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Rounded.ArrowDropDown,
                contentDescription = "Expand options",
                tint = colors.textSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .background(colors.raised)
                .heightIn(max = 320.dp)
        ) {
            options.forEach { (key, display) ->
                val isSelected = key == selectedKey
                DropdownMenuItem(
                    text = {
                        Text(
                            text = display,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isSelected) colors.accent else colors.textPrimary,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(key)
                    }
                )
            }
        }
    }
}

@Composable
private fun CompactSwitchRow(
    label: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = JarvisTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.background,
                checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.textSecondary,
                uncheckedTrackColor = colors.raised,
                uncheckedBorderColor = colors.border
            )
        )
    }
}

@Composable
private fun SlimInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    testTag: String,
    isPassword: Boolean = false,
    leadingLock: Boolean = false,
    floatingLabel: String? = null
) {
    val colors = JarvisTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.background.copy(alpha = 0.55f))
            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingLock) {
            Icon(
                Icons.Rounded.Lock,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            if (!floatingLabel.isNullOrBlank()) {
                Text(
                    text = floatingLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = colors.textSecondary,
                    maxLines = 1
                )
            }
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                    cursorBrush = SolidColor(colors.accent),
                    visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(testTag)
                )
            }
        }
    }
}

private fun inferProtocol(baseUrl: String, currentProtocol: String): String {
    val l = baseUrl.trim().lowercase()
    return when {
        l.contains("generativelanguage.googleapis.com") -> "gemini"
        l.contains("api.anthropic.com") -> "anthropic"
        l.contains("api.openai.com") ||
            l.contains("api.x.ai") ||
            l.contains("api.deepseek.com") ||
            l.contains("openrouter.ai") ||
            l.contains("api.groq.com") -> "openai_compat"
        else -> currentProtocol.ifBlank { "openai_compat" }
    }
}

private fun stripModelsPrefix(raw: String): String {
    var clean = raw.trim().trimStart('/')
    while (clean.startsWith("models/", ignoreCase = true)) {
        clean = clean.substringAfter("/").trimStart('/')
    }
    return clean
}

private fun isVoiceSlotModel(m: String): Boolean {
    val l = m.lowercase()
    if (l.contains("tts") || l.contains("whisper")) return false
    return l.contains("native-audio") || l.contains("live") || l.contains("realtime")
}

private fun isImageSlotModel(m: String): Boolean {
    val l = m.lowercase()
    if (l.contains("flash-lite") || l.contains("embed") || l.contains("tts") || l.contains("veo") || l.contains("video")) return false
    return l.contains("imagen") || l.contains("image-generation") || l.contains("gpt-image") ||
        (l.contains("image") && !l.contains("vision")) || l.contains("flux") || l.contains("dall-e") ||
        l.contains("sdxl") || l.contains("stable-diffusion")
}

private fun isVideoSlotModel(m: String): Boolean {
    val l = m.lowercase()
    if (l.contains("flash-lite") || (l.contains("flash") && !l.contains("video")) || l.contains("embed") || l.contains("imagen")) return false
    return l.contains("veo") || l.contains("video") || l.contains("sora") ||
        l.contains("kling") || l.contains("runway") || l.contains("wan")
}

private fun isChatSlotModel(m: String): Boolean {
    val l = m.lowercase()
    val excluded = listOf(
        "native-audio", "live", "audio", "tts", "realtime", "speech", "whisper",
        "imagen", "image-generation", "gpt-image", "flux", "dall-e", "sdxl", "stable-diffusion",
        "veo", "video", "sora", "runway", "kling", "wan",
        "embedding", "embed", "aqa", "moderation", "robotics", "computer-use"
    )
    if (excluded.any { l.contains(it) }) return false
    if (l.contains("image") && !l.contains("vision")) return false
    return l.isNotBlank()
}
