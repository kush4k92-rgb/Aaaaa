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
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PushPin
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

private val ActiveGreenDot = Color(0xFF22C55E)

@OptIn(ExperimentalMaterial3Api::class)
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
    onDiscoverModels: suspend (baseUrl: String, protocol: String, apiKey: String?, editingProviderId: String?) -> ModelDiscoveryResult,
    onTestConnection: suspend (baseUrl: String, protocol: String, modelId: String, apiKey: String?, editingProviderId: String?) -> Pair<Boolean, String>,
    onToggleAutoRouting: (Boolean) -> Unit = { v -> onUpdateSettings { it.copy(autoRoutingEnabled = v) } },
    onToggleProviderEnabled: (id: String, enabled: Boolean) -> Unit = { _, _ -> },
    onToggleProviderPin: (id: String) -> Unit = {},
    onMoveProviderPin: (id: String, delta: Int) -> Unit = { _, _ -> },
    onSaveProviderVoiceId: (providerId: String, voiceId: String) -> Unit = { _, _ -> },
    @Suppress("UNUSED_PARAMETER")
    onTestAndVerify: (suspend (baseUrl: String, protocol: String, modelId: String, apiKey: String?) -> AutoVerifyReport)? = null,
    onSelectCapabilitySlot: (slot: String, modelId: String) -> Unit = { _, _ -> },
    @Suppress("UNUSED_PARAMETER")
    isVerifyingModels: Boolean = false,
    verifyingMediaSlot: String? = null,
    mediaSlotErrors: Map<String, String> = emptyMap(),
    @Suppress("UNUSED_PARAMETER")
    verifyProgress: String? = null,
    @Suppress("UNUSED_PARAMETER")
    onReVerifyAllModels: () -> Unit = {},
    onVerifyMediaSlot: (slot: String) -> Unit = {},
    onPipelineModeChange: (com.example.core.voice.VoicePipelineMode) -> Unit = {},
    slotHealth: Map<com.example.core.voice.VoiceSlotType, com.example.core.voice.SlotHealthState> = emptyMap(),
    onSaveLockedSlot: (com.example.core.voice.VoiceSlotType, providerId: String, modelId: String, voiceId: String) -> Unit = { _, _, _, _ -> },
    onVerifySlot: suspend (com.example.core.voice.VoiceSlotType) -> com.example.core.voice.SlotHealthState = {
        com.example.core.voice.SlotHealthState()
    },
    onFetchModelsForProvider: suspend (ProviderProfileEntity) -> ModelDiscoveryResult = { ModelDiscoveryResult(false, emptyList(), "Not wired") },
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()

    // Modal Bottom Sheet state for Add / Edit Provider
    var showProviderSheet by remember { mutableStateOf(false) }
    var editingProfileId by remember { mutableStateOf<String?>(null) }
    var editingProfileLabel by remember { mutableStateOf("") }
    var editingProfileHasKey by remember { mutableStateOf(false) }
    var formTab by remember { mutableIntStateOf(0) }
    var selectedVendor by remember { mutableStateOf(ProviderPresets.directVendors.first().vendor) }
    var baseUrl by remember { mutableStateOf(ProviderPresets.directVendors.first().baseUrl) }
    var protocol by remember { mutableStateOf(ProviderPresets.directVendors.first().protocol) }
    var modelId by remember { mutableStateOf(ProviderPresets.directVendors.first().defaultModel) }
    var apiKey by remember { mutableStateOf("") }
    var formVoiceId by remember { mutableStateOf("") }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchingModels by remember { mutableStateOf(false) }
    var testingConnection by remember { mutableStateOf(false) }
    var testStatusText by remember { mutableStateOf("") }
    var testStatusOk by remember { mutableStateOf<Boolean?>(null) }

    var activeModelSheet by remember { mutableStateOf<ActiveModelSheet?>(null) }

    val allKnownModels = remember(discoveredModels, settings.discoveredModelsCsv) {
        val persisted = settings.discoveredModelsCsv.split(",").map { stripModelsPrefix(it) }.filter { it.isNotBlank() }
        val fresh = discoveredModels.map { stripModelsPrefix(it) }.filter { it.isNotBlank() }
        (fresh + persisted).distinct().sorted()
    }

    fun openAddProviderSheet() {
        onCancelDiscovery()
        val preset = ProviderPresets.directVendors.first()
        editingProfileId = null
        editingProfileLabel = ""
        editingProfileHasKey = false
        formTab = 0
        selectedVendor = preset.vendor
        baseUrl = preset.baseUrl
        protocol = preset.protocol
        modelId = preset.defaultModel.let(::stripModelsPrefix)
        apiKey = ""
        formVoiceId = ""
        discoveredModels = emptyList()
        testStatusText = ""
        testStatusOk = null
        fetchingModels = false
        testingConnection = false
        showProviderSheet = true
    }

    fun openEditProviderSheet(p: ProviderProfileEntity) {
        onCancelDiscovery()
        editingProfileId = p.id
        editingProfileLabel = p.name.ifBlank { p.vendor }
        editingProfileHasKey = p.hasApiKey
        formTab = if (p.tabType == "CUSTOM") 1 else 0
        if (p.tabType == "DIRECT") {
            selectedVendor = ProviderPresets.directVendors
                .firstOrNull { it.vendor.equals(p.vendor, ignoreCase = true) }?.vendor
                ?: p.vendor
        }
        baseUrl = p.baseUrl
        protocol = inferProtocol(p.baseUrl, p.protocol)
        modelId = stripModelsPrefix(p.modelId.ifBlank { settings.chatModelId })
        apiKey = ""
        formVoiceId = settings.voiceIdForProvider(p.id)
        discoveredModels = emptyList()
        testStatusText = p.lastTestNote
        testStatusOk = p.lastTestOk
        fetchingModels = false
        testingConnection = false
        showProviderSheet = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(scrollState)
    ) {
        SubScreenHeader("AI Providers", "Encrypted via Keystore", onBack)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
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
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.heightIn(min = 36.dp)
                    ) {
                        Text("Turn Off", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }

            // CARD 1: Router & Mode
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Router & Mode",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )

                    val activeMode = RouterMode.fromName(settings.routerMode)
                    CompactDropdownRow(
                        labelText = "Smart Router: ${activeMode.label}",
                        options = RouterMode.entries.map { it.name to it.label },
                        selectedKey = activeMode.name,
                        testTag = "router_mode_dropdown",
                        onSelect = { key -> onUpdateSettings { it.copy(routerMode = key) } }
                    )

                    CompactSwitchRow(
                        label = "Auto Routing",
                        checked = settings.autoRoutingEnabled,
                        testTag = "auto_routing_switch",
                        onCheckedChange = onToggleAutoRouting
                    )
                    CompactSwitchRow(
                        label = "Free Models Only",
                        checked = settings.freeModelsOnly,
                        testTag = "free_models_only_switch",
                        onCheckedChange = { v -> onUpdateSettings { it.copy(freeModelsOnly = v) } }
                    )
                    CompactSwitchRow(
                        label = "Local Only",
                        checked = settings.localOnly,
                        testTag = "local_only_switch",
                        onCheckedChange = { v -> onUpdateSettings { it.copy(localOnly = v) } }
                    )
                }
            }

            // CARD 2: Saved Providers
            val pinnedIdsOrdered = remember(providers) {
                providers.filter { it.pinOrder != null }
                    .sortedBy { it.pinOrder ?: Int.MAX_VALUE }
                    .map { it.id }
            }
            JarvisCard(modifier = Modifier.fillMaxWidth().testTag("saved_providers_card")) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Saved Providers (${providers.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                            color = colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        // Compact solid Neon Cyan + Add pill with 48dp minimum touch target
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("add_provider_btn")
                                .clickable { openAddProviderSheet() },
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.accent)
                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = "Add provider",
                                    tint = colors.background,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Add",
                                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                                    color = colors.background,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    if (providers.isEmpty()) {
                        Text(
                            text = "No providers added yet. Tap + Add to connect.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        providers.forEachIndexed { idx, p ->
                            if (idx > 0) {
                                HorizontalDivider(color = colors.border.copy(alpha = 0.55f), thickness = 0.6.dp)
                            }
                            val pinIdx = pinnedIdsOrdered.indexOf(p.id)
                            val isPinned = pinIdx >= 0
                            val isPrimary = p.isEnabled && (p.pinOrder == 1 || (pinnedIdsOrdered.isEmpty() && p.isDefault))
                            val dotColor = when {
                                !p.isEnabled -> colors.border
                                isPrimary -> ActiveGreenDot
                                isPinned -> colors.accent
                                else -> colors.textSecondary
                            }
                            val badgeLabel = when {
                                !p.isEnabled -> "Off"
                                isPinned -> "Priority ${p.pinOrder}"
                                p.isDefault && pinnedIdsOrdered.isEmpty() -> "Primary"
                                else -> "Available"
                            }
                            val badgeColor = when {
                                !p.isEnabled -> colors.textSecondary
                                isPrimary -> ActiveGreenDot
                                isPinned -> colors.accent
                                else -> colors.textSecondary
                            }
                            val capSummary = remember(p.capabilitiesCsv, p.protocol, p.vendor, p.modelId) {
                                com.example.core.ProviderCapabilityResolver.capabilitySummaryText(p)
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp)
                                    .testTag("saved_provider_row_${p.id}"),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .minimumInteractiveComponentSize()
                                        .clickable { onSetDefault(p.id) },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier.size(18.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isPrimary) {
                                            Box(
                                                modifier = Modifier
                                                    .size(16.dp)
                                                    .clip(CircleShape)
                                                    .background(ActiveGreenDot.copy(alpha = 0.28f))
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(dotColor)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = p.name.ifBlank { p.vendor },
                                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.5.sp),
                                        fontWeight = if (isPrimary) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (p.isEnabled) colors.textPrimary else colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(badgeColor.copy(alpha = 0.14f))
                                            .border(0.8.dp, badgeColor.copy(alpha = 0.45f), RoundedCornerShape(50))
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                            .testTag("provider_priority_badge_${p.id}")
                                    ) {
                                        Text(
                                            text = badgeLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                            color = badgeColor,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Switch(
                                        checked = p.isEnabled,
                                        onCheckedChange = { enabled -> onToggleProviderEnabled(p.id, enabled) },
                                        modifier = Modifier.testTag("provider_enabled_switch_${p.id}"),
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = colors.background,
                                            checkedTrackColor = colors.accent,
                                            uncheckedThumbColor = colors.textSecondary,
                                            uncheckedTrackColor = colors.raised,
                                            uncheckedBorderColor = colors.border
                                        )
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 28.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = buildString {
                                            append(stripModelsPrefix(p.modelId).ifBlank { "default" })
                                            if (capSummary.isNotBlank()) append(" • ").append(capSummary)
                                            if (p.lastLatencyMs > 0L && p.isEnabled) append(" • ${p.lastLatencyMs}ms")
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isPinned && pinIdx > 0) {
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("move_up_provider_btn_${p.id}")
                                                .clickable { onMoveProviderPin(p.id, -1) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ArrowUpward,
                                                contentDescription = "Move priority up",
                                                tint = colors.accent,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    if (isPinned && pinIdx < pinnedIdsOrdered.lastIndex) {
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("move_down_provider_btn_${p.id}")
                                                .clickable { onMoveProviderPin(p.id, 1) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ArrowDownward,
                                                contentDescription = "Move priority down",
                                                tint = colors.textSecondary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("pin_provider_btn_${p.id}")
                                            .clickable { onToggleProviderPin(p.id) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (isPinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                                            contentDescription = if (isPinned) "Unpin priority" else "Pin priority",
                                            tint = if (isPinned) colors.accent else colors.textSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("edit_provider_btn_${p.id}")
                                            .clickable { openEditProviderSheet(p) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Edit,
                                            contentDescription = "Edit provider",
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("delete_provider_btn_${p.id}")
                                            .clickable {
                                                if (editingProfileId == p.id) {
                                                    showProviderSheet = false
                                                    editingProfileId = null
                                                }
                                                onDeleteProvider(p)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.DeleteOutline,
                                            contentDescription = "Delete provider",
                                            tint = Color(0xFFE05263),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // CARD 2B: Route A — Voice & Intelligence Slots (4 Permanently Locked Slots)
            VoiceAndIntelligenceSlotsCard(
                settings = settings,
                providers = providers,
                slotHealth = slotHealth,
                onPipelineModeChange = onPipelineModeChange,
                onSaveLockedSlot = onSaveLockedSlot,
                onVerifySlot = onVerifySlot,
                onFetchModelsForProvider = onFetchModelsForProvider
            )

            // CARD 3: Media Models
            JarvisCard(modifier = Modifier.fillMaxWidth().testTag("media_models_card")) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Media Models",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )

                    MediaModelSlimRow(
                        label = "Image",
                        selectedModel = settings.imageModelId,
                        verified = settings.imageModelVerified,
                        isVerifying = verifyingMediaSlot == "image",
                        errorText = mediaSlotErrors["image"],
                        placeholder = "Select image model",
                        dropdownTag = "slot_image_model_input",
                        verifyTag = "verify_image_model_btn",
                        onOpenPicker = {
                            activeModelSheet = ActiveModelSheet(
                                slotKey = "image",
                                title = "Image Model",
                                selectedModel = settings.imageModelId,
                                verified = settings.imageModelVerified,
                                onSelect = { picked ->
                                    onSelectCapabilitySlot("image", stripModelsPrefix(picked))
                                }
                            )
                        },
                        onVerify = { onVerifyMediaSlot("image") }
                    )

                    MediaModelSlimRow(
                        label = "Video",
                        selectedModel = settings.videoModelId,
                        verified = settings.videoModelVerified,
                        isVerifying = verifyingMediaSlot == "video",
                        errorText = mediaSlotErrors["video"],
                        placeholder = "Select video model",
                        dropdownTag = "slot_video_model_input",
                        verifyTag = "verify_video_model_btn",
                        onOpenPicker = {
                            activeModelSheet = ActiveModelSheet(
                                slotKey = "video",
                                title = "Video Model",
                                selectedModel = settings.videoModelId,
                                verified = settings.videoModelVerified,
                                onSelect = { picked ->
                                    onSelectCapabilitySlot("video", stripModelsPrefix(picked))
                                }
                            )
                        },
                        onVerify = { onVerifyMediaSlot("video") }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    // ADD / EDIT PROVIDER MODAL BOTTOM SHEET
    if (showProviderSheet) {
        AddEditProviderSheet(
            isEditing = editingProfileId != null,
            hasExistingKey = editingProfileId != null && editingProfileHasKey,
            formTab = formTab,
            selectedVendor = selectedVendor,
            protocol = protocol,
            baseUrl = baseUrl,
            apiKey = apiKey,
            modelId = modelId,
            voiceId = formVoiceId,
            fetchingModels = fetchingModels,
            testingConnection = testingConnection,
            testStatusText = testStatusText,
            testStatusOk = testStatusOk,
            onTabChange = { idx ->
                onCancelDiscovery()
                formTab = idx
                discoveredModels = emptyList()
                testStatusText = ""
                testStatusOk = null
                if (idx == 0) {
                    val preset = ProviderPresets.byVendor(selectedVendor)
                    baseUrl = preset.baseUrl
                    protocol = preset.protocol
                    if (modelId.isBlank()) modelId = preset.defaultModel
                } else {
                    protocol = inferProtocol(baseUrl, protocol)
                }
            },
            onVendorSelect = { vendorName ->
                onCancelDiscovery()
                val preset = ProviderPresets.byVendor(vendorName)
                selectedVendor = preset.vendor
                baseUrl = preset.baseUrl
                protocol = preset.protocol
                modelId = preset.defaultModel
                formVoiceId = ""
                discoveredModels = emptyList()
                testStatusText = ""
                testStatusOk = null
            },
            onProtocolSelect = { picked ->
                onCancelDiscovery()
                protocol = inferProtocol(baseUrl, picked)
                discoveredModels = emptyList()
                testStatusText = ""
                testStatusOk = null
            },
            onBaseUrlChange = { updated ->
                onCancelDiscovery()
                baseUrl = updated
                protocol = inferProtocol(updated, protocol)
                discoveredModels = emptyList()
                testStatusText = ""
                testStatusOk = null
            },
            onApiKeyChange = { updated ->
                onCancelDiscovery()
                apiKey = updated
                testStatusText = ""
                testStatusOk = null
            },
            onVoiceIdChange = { updated ->
                formVoiceId = updated
            },
            onOpenModelPicker = {
                activeModelSheet = ActiveModelSheet(
                    slotKey = "chat",
                    title = "Select Model ID",
                    selectedModel = modelId,
                    verified = false,
                    onSelect = { picked ->
                        modelId = stripModelsPrefix(picked)
                        testStatusText = ""
                        testStatusOk = null
                    }
                )
            },
            onRefreshModels = {
                if (!fetchingModels) {
                    fetchingModels = true
                    testStatusText = ""
                    testStatusOk = null
                    val effectiveProto = inferProtocol(baseUrl, protocol)
                    protocol = effectiveProto
                    val editId = editingProfileId
                    scope.launch {
                        val res = onDiscoverModels(baseUrl, effectiveProto, apiKey.ifBlank { null }, editId)
                        if (!res.cancelledAsStale) {
                            if (res.ok && res.models.isNotEmpty()) {
                                discoveredModels = res.models.map { stripModelsPrefix(it) }.distinct()
                                if (modelId.isBlank()) {
                                    modelId = discoveredModels.firstOrNull { isChatSlotModel(it) }
                                        ?: discoveredModels.first()
                                }
                                testStatusOk = true
                                testStatusText = "Fetched ${discoveredModels.size} models"
                            } else {
                                testStatusOk = false
                                testStatusText = res.message.ifBlank { "Could not fetch models" }
                            }
                        }
                        fetchingModels = false
                    }
                }
            },
            onTest = {
                if (!testingConnection) {
                    testingConnection = true
                    testStatusText = ""
                    testStatusOk = null
                    val effectiveProto = inferProtocol(baseUrl, protocol)
                    protocol = effectiveProto
                    val cleanModel = stripModelsPrefix(modelId)
                    val editId = editingProfileId
                    scope.launch {
                        val (ok, message) = onTestConnection(
                            baseUrl,
                            effectiveProto,
                            cleanModel,
                            apiKey.ifBlank { null },
                            editId
                        )
                        testStatusOk = ok
                        testStatusText = message.ifBlank { if (ok) "Connected" else "Connection failed" }
                        testingConnection = false
                    }
                }
            },
            onSave = {
                val effectiveProto = inferProtocol(baseUrl, protocol)
                val cleanModel = stripModelsPrefix(modelId)
                val effectiveVendor = if (formTab == 0) selectedVendor else "Custom"
                val targetId = editingProfileId
                val targetName = if (targetId != null && editingProfileLabel.isNotBlank()) {
                    editingProfileLabel
                } else {
                    effectiveVendor
                }
                val isCurrentPrimary = targetId != null &&
                    providers.firstOrNull { it.id == targetId }?.let { it.pinOrder == 1 || it.isDefault } == true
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
                    providers.isEmpty() || isCurrentPrimary
                )
                if (targetId != null && formVoiceId.isNotBlank()) {
                    onSaveProviderVoiceId(targetId, formVoiceId)
                }
                showProviderSheet = false
                editingProfileId = null
                editingProfileLabel = ""
                editingProfileHasKey = false
                apiKey = ""
                formVoiceId = ""
                testStatusText = ""
                testStatusOk = null
            },
            onDismiss = {
                onCancelDiscovery()
                showProviderSheet = false
                editingProfileId = null
                editingProfileLabel = ""
                editingProfileHasKey = false
                apiKey = ""
                formVoiceId = ""
                testStatusText = ""
                testStatusOk = null
            }
        )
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddEditProviderSheet(
    isEditing: Boolean,
    hasExistingKey: Boolean,
    formTab: Int,
    selectedVendor: String,
    protocol: String,
    baseUrl: String,
    apiKey: String,
    modelId: String,
    voiceId: String,
    fetchingModels: Boolean,
    testingConnection: Boolean,
    testStatusText: String,
    testStatusOk: Boolean?,
    onTabChange: (Int) -> Unit,
    onVendorSelect: (String) -> Unit,
    onProtocolSelect: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onVoiceIdChange: (String) -> Unit,
    onOpenModelPicker: () -> Unit,
    onRefreshModels: () -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = JarvisTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF0E1A2B),
        contentColor = colors.textPrimary,
        scrimColor = Color.Black.copy(alpha = 0.62f),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(42.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.border.copy(alpha = 0.9f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("provider_form_card")
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header row: title + close button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isEditing) "Edit Provider" else "Add Provider",
                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                    color = colors.textPrimary,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("close_provider_sheet_btn")
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Tabs: Direct API | Custom API with Neon Cyan active underline
            Row(modifier = Modifier.fillMaxWidth()) {
                listOf(0 to "Direct API", 1 to "Custom API").forEach { (idx, label) ->
                    val selected = formTab == idx
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag(if (idx == 0) "tab_direct_api" else "tab_custom_api")
                            .clickable { onTabChange(idx) },
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                            color = if (selected) colors.textPrimary else colors.textSecondary,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(vertical = 10.dp)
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

            if (formTab == 0) {
                // Direct API Tab: 3 slim fields (Provider, API Key, Model ID)
                LabeledField(label = "Provider") {
                    CompactDropdownRow(
                        labelText = selectedVendor,
                        options = ProviderPresets.directVendors.map { it.vendor to it.vendor },
                        selectedKey = selectedVendor,
                        testTag = "provider_vendor_dropdown",
                        onSelect = onVendorSelect
                    )
                }

                LabeledField(label = "API Key") {
                    SlimInputField(
                        value = apiKey,
                        onValueChange = onApiKeyChange,
                        placeholder = if (isEditing && hasExistingKey) {
                            "Leave blank to keep existing key"
                        } else {
                            "Paste encrypted API key..."
                        },
                        isPassword = true,
                        leadingLock = true,
                        testTag = "provider_api_key_input"
                    )
                }
            } else {
                // Custom API Tab: 4 slim fields (Protocol, Base URL, API Key (optional), Model ID)
                val protoLabel = when (protocol) {
                    "gemini" -> "Gemini REST"
                    "anthropic" -> "Anthropic"
                    "elevenlabs" -> "ElevenLabs"
                    "deepgram" -> "Deepgram"
                    else -> "OpenAI Compatible"
                }
                LabeledField(label = "Protocol") {
                    CompactDropdownRow(
                        labelText = "Protocol: $protoLabel",
                        options = listOf(
                            "openai_compat" to "OpenAI Compatible",
                            "gemini" to "Gemini REST",
                            "anthropic" to "Anthropic",
                            "elevenlabs" to "ElevenLabs",
                            "deepgram" to "Deepgram"
                        ),
                        selectedKey = protocol,
                        testTag = "custom_protocol_dropdown",
                        onSelect = onProtocolSelect
                    )
                }

                LabeledField(label = "Base URL") {
                    SlimInputField(
                        value = baseUrl,
                        onValueChange = onBaseUrlChange,
                        placeholder = "https://openrouter.ai/api/v1",
                        testTag = "provider_base_url_input"
                    )
                }

                LabeledField(label = "API Key (optional)") {
                    SlimInputField(
                        value = apiKey,
                        onValueChange = onApiKeyChange,
                        placeholder = if (isEditing && hasExistingKey) {
                            "Leave blank to keep existing key"
                        } else {
                            "Paste encrypted API key..."
                        },
                        isPassword = true,
                        leadingLock = true,
                        testTag = "provider_api_key_input"
                    )
                }
            }

            if (isEditing && (protocol == "gemini" || protocol == "elevenlabs" || protocol == "deepgram" || baseUrl.contains("api.openai.com", true))) {
                val suggestedVoices = when {
                    protocol == "gemini" -> com.example.core.voice.VoiceSanitizer.GEMINI_ALLOWED_VOICES
                    protocol == "deepgram" -> listOf("aura-asteria-en", "aura-luna-en", "aura-orion-en", "aura-arcas-en")
                    protocol == "elevenlabs" -> com.example.core.voice.VoiceSanitizer.ELEVENLABS_DEFAULT_VOICES.toList()
                    else -> com.example.core.voice.VoiceSanitizer.OPENAI_REALTIME_ALLOWED_VOICES
                }
                LabeledField(label = "Provider Voice") {
                    CompactDropdownRow(
                        labelText = voiceId.ifBlank { "Default (${suggestedVoices.first()})" },
                        options = suggestedVoices.map { it to it },
                        selectedKey = voiceId.ifBlank { suggestedVoices.first() },
                        testTag = "provider_voice_dropdown",
                        onSelect = onVoiceIdChange
                    )
                }
            }

            // Model ID searchable dropdown + inline Refresh icon button
            LabeledField(label = "Model ID") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val displayModel = stripModelsPrefix(modelId).ifBlank { "Select model" }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.background.copy(alpha = 0.45f))
                            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                            .testTag("provider_model_dropdown")
                            .clickable(onClick = onOpenModelPicker)
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = displayModel,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Choose Model ID",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("provider_refresh_models_btn")
                            .clickable(enabled = !fetchingModels, onClick = onRefreshModels),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.raised.copy(alpha = 0.7f))
                                .border(1.dp, colors.border, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (fetchingModels) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = colors.accent,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh models",
                                    tint = colors.textPrimary.copy(alpha = 0.85f),
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Optional inline Test status pill (only visible after tapping Test or Refresh)
            AnimatedVisibility(visible = testStatusText.isNotBlank() && testStatusOk != null) {
                val ok = testStatusOk == true
                val statusColor = if (ok) ActiveGreenDot else colors.error
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(statusColor.copy(alpha = 0.14f))
                        .border(1.dp, statusColor.copy(alpha = 0.55f), RoundedCornerShape(50))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("provider_status_text"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = testStatusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // Bottom Action Row: Outlined Cyan Test | Solid Cyan Save/Update Provider
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onTest,
                    enabled = !testingConnection,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.4.dp, colors.accent),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("provider_test_btn")
                ) {
                    if (testingConnection) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = colors.accent,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = if (testingConnection) "Testing" else "Test",
                        color = colors.accent,
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                Button(
                    onClick = onSave,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.background
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("provider_save_btn")
                ) {
                    Text(
                        text = if (isEditing) "Update Provider" else "Save Provider",
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun LabeledField(
    label: String,
    content: @Composable () -> Unit
) {
    val colors = JarvisTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
            color = colors.textSecondary,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        content()
    }
}

@Composable
private fun MediaModelSlimRow(
    label: String,
    selectedModel: String,
    verified: Boolean,
    isVerifying: Boolean,
    errorText: String?,
    placeholder: String,
    dropdownTag: String,
    verifyTag: String,
    onOpenPicker: () -> Unit,
    onVerify: () -> Unit
) {
    val colors = JarvisTheme.colors
    val cleanModel = stripModelsPrefix(selectedModel)
    val pillAccent = when {
        verified && cleanModel.isNotBlank() && errorText.isNullOrBlank() -> ActiveGreenDot
        !errorText.isNullOrBlank() -> colors.error
        else -> colors.accent
    }
    val pillLabel = when {
        verified && cleanModel.isNotBlank() && errorText.isNullOrBlank() -> "Verified"
        else -> "Verify"
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
            color = colors.textSecondary,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.background.copy(alpha = 0.45f))
                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                    .testTag(dropdownTag)
                    .clickable(onClick = onOpenPicker)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = cleanModel.ifBlank { placeholder },
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                    color = if (cleanModel.isBlank()) colors.textSecondary else colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Select $label model",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            // Outlined Neon Cyan Verify pill (turns green Verified after passing)
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag(verifyTag)
                    .clickable(enabled = !isVerifying && cleanModel.isNotBlank(), onClick = onVerify),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = pillAccent.copy(alpha = if (cleanModel.isNotBlank()) 0.08f else 0.03f),
                    border = BorderStroke(
                        1.3.dp,
                        if (cleanModel.isNotBlank()) pillAccent else colors.border
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 38.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isVerifying) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                color = colors.accent,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text(
                                text = pillLabel,
                                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                                color = if (cleanModel.isNotBlank()) pillAccent else colors.textSecondary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }
        if (!errorText.isNullOrBlank()) {
            Text(
                text = errorText,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 2.dp)
            )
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
                .padding(bottom = 22.dp),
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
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
                            "Search fetched models...",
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
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clickable { query = "" },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Clear search",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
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
                        text = if (query.isNotBlank()) "No models match \"$query\"." else "No models fetched yet. Tap Refresh in Add Provider.",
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
                                text = "Recommended (${filteredRec.size})",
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
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp),
            color = if (isSelected) colors.accent else colors.textPrimary,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (looksFree) {
            Text(
                text = "Free",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = colors.accent,
                fontWeight = FontWeight.Bold
            )
        }
        if (verified) {
            Text(
                text = "Verified",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = ActiveGreenDot,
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
                .heightIn(min = 46.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.background.copy(alpha = 0.45f))
                .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                .testTag(testTag)
                .clickable { expanded = true }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = labelText,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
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
                            style = MaterialTheme.typography.bodyMedium,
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
            .heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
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
    leadingLock: Boolean = false
) {
    val colors = JarvisTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.background.copy(alpha = 0.45f))
            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingLock) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                    color = colors.textSecondary.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = colors.textPrimary,
                    fontSize = 14.5.sp
                ),
                cursorBrush = SolidColor(colors.accent),
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(testTag)
            )
        }
    }
}

private fun inferProtocol(baseUrl: String, currentProtocol: String): String {
    val l = baseUrl.trim().lowercase()
    return when {
        l.contains("generativelanguage.googleapis.com") -> "gemini"
        l.contains("api.anthropic.com") -> "anthropic"
        l.contains("api.elevenlabs.io") -> "elevenlabs"
        l.contains("api.deepgram.com") -> "deepgram"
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
