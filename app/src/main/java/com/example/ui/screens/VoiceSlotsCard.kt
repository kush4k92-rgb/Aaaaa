package com.example.ui.screens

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.ModelDiscoveryResult
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.VoicePipelineMode
import com.example.core.voice.VoiceSlotType
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.SettingsViewModel
import kotlinx.coroutines.launch

/**
 * Compact `Voice & Intelligence Slots` card matching JARVIS 2.0 Dark Navy / Dark Slate / Neon Cyan theme.
 * Lets the user choose between:
 *  - Native Live (Speech-to-Speech via slot 1)
 *  - STT -> Brain -> TTS (slots 2, 3, 4)
 * and permanently lock each of the 4 slots to an exact saved Provider + Model ID.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceAndIntelligenceSlotsCard(
    settings: JarvisSettings,
    providers: List<ProviderProfileEntity>,
    slotHealth: Map<VoiceSlotType, com.example.core.voice.SlotHealthState> = emptyMap(),
    onPipelineModeChange: (VoicePipelineMode) -> Unit,
    onSaveLockedSlot: (VoiceSlotType, providerId: String, modelId: String, voiceId: String) -> Unit,
    onVerifySlot: suspend (VoiceSlotType) -> com.example.core.voice.SlotHealthState = {
        com.example.core.voice.SlotHealthState()
    },
    onFetchModelsForProvider: suspend (ProviderProfileEntity) -> ModelDiscoveryResult
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    var verifyingSlot by remember { mutableStateOf<VoiceSlotType?>(null) }
    val activeMode = VoicePipelineMode.fromName(settings.voicePipelineMode)
    var editingSlot by remember { mutableStateOf<VoiceSlotType?>(null) }

    JarvisCard(modifier = Modifier.fillMaxWidth().testTag("voice_intelligence_slots_card")) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Voice & Intelligence Slots",
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
                color = colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // 2-option segmented toggle for Voice Pipeline Mode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.background.copy(alpha = 0.55f))
                    .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                VoicePipelineMode.entries.forEach { mode ->
                    val selected = activeMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) colors.accent else colors.background.copy(alpha = 0f))
                            .clickable { onPipelineModeChange(mode) }
                            .testTag("pipeline_mode_${mode.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = mode.shortLabel,
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) colors.background else colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 4 slim single-line permanently locked slot rows
            VoiceSlotType.entries.forEachIndexed { idx, slotType ->
                if (idx > 0) {
                    HorizontalDivider(color = colors.border.copy(alpha = 0.4f), thickness = 0.6.dp)
                }
                val binding = settings.slotFor(slotType)
                val provName = providers.firstOrNull { it.id == binding.providerId }?.vendor.orEmpty()
                val health = slotHealth[slotType]
                val statusLabel = when {
                    health != null && health.status != com.example.core.voice.SlotVerificationStatus.UNCONFIGURED -> health.status.label
                    binding.isConfigured -> com.example.core.voice.SlotVerificationStatus.CONFIGURED.label
                    else -> com.example.core.voice.SlotVerificationStatus.UNCONFIGURED.label
                }
                val displayStatusLabel = if (
                    statusLabel == com.example.core.voice.SlotVerificationStatus.CONFIGURED.label &&
                    health?.detail?.startsWith("Auto-locked") == true
                ) "Auto-locked" else statusLabel
                val summary = when {
                    binding.isConfigured && provName.isNotBlank() -> buildString {
                        append("$provName • ${binding.modelId}")
                        if (binding.voiceId.isNotBlank()) append(" (${binding.voiceId})")
                        if (slotType == VoiceSlotType.STT) {
                            append(if (binding.isStreamingCapable) " • Live" else " • Batch")
                        }
                    }
                    binding.modelId.isNotBlank() -> binding.modelId
                    else -> "Not locked"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { editingSlot = slotType }
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .testTag("locked_slot_row_${slotType.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = if (binding.isConfigured) "Slot locked" else "Slot unlocked",
                        tint = if (binding.isConfigured) colors.accent else colors.textSecondary.copy(alpha = 0.55f),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${slotType.slotNumber}. ${slotType.displayTitle} · $displayStatusLabel",
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp),
                            color = if (health?.status == com.example.core.voice.SlotVerificationStatus.FAILED) colors.error else colors.textPrimary,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = if (binding.isConfigured) colors.accent.copy(alpha = 0.92f) else colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (binding.isConfigured) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = verifyingSlot == null) {
                                    verifyingSlot = slotType
                                    scope.launch {
                                        onVerifySlot(slotType)
                                        verifyingSlot = null
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                .testTag("verify_slot_btn_${slotType.name.lowercase()}"),
                            contentAlignment = Alignment.Center
                        ) {
                            if (verifyingSlot == slotType) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 1.8.dp,
                                    color = colors.accent
                                )
                            } else {
                                Text(
                                    text = "Verify",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.accent,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "Select provider and model",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }

    editingSlot?.let { slotType ->
        LockedSlotPickerSheet(
            slotType = slotType,
            initialSlot = settings.slotFor(slotType),
            providers = providers,
            providerModelsCacheJson = settings.providerModelsCacheJson,
            onDismiss = { editingSlot = null },
            onFetchModels = onFetchModelsForProvider,
            onConfirm = { providerId, modelId, voiceId ->
                onSaveLockedSlot(slotType, providerId, modelId, voiceId)
                editingSlot = null
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LockedSlotPickerSheet(
    slotType: VoiceSlotType,
    initialSlot: LockedModelSlot,
    providers: List<ProviderProfileEntity>,
    providerModelsCacheJson: String,
    onDismiss: () -> Unit,
    onFetchModels: suspend (ProviderProfileEntity) -> ModelDiscoveryResult,
    onConfirm: (providerId: String, modelId: String, voiceId: String) -> Unit
) {
    val colors = JarvisTheme.colors
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var selectedProviderId by remember(slotType, initialSlot, providers) {
        mutableStateOf(
            initialSlot.providerId.takeIf { id -> providers.any { it.id == id } }
                ?: providers.firstOrNull { it.isDefault }?.id
                ?: providers.firstOrNull()?.id.orEmpty()
        )
    }
    var selectedModelId by remember(slotType, initialSlot) {
        mutableStateOf(initialSlot.modelId)
    }
    var selectedVoiceId by remember(slotType, initialSlot) {
        mutableStateOf(initialSlot.voiceId)
    }
    var searchQuery by remember { mutableStateOf("") }
    var fetching by remember { mutableStateOf(false) }
    var fetchStatus by remember { mutableStateOf("") }
    var liveFetched by remember(selectedProviderId) { mutableStateOf<List<String>>(emptyList()) }

    val selectedProvider = providers.firstOrNull { it.id == selectedProviderId }
    val availableModels = remember(selectedProviderId, providerModelsCacheJson, liveFetched, selectedProvider) {
        val cached = SettingsViewModel.getProviderModelsFromCache(providerModelsCacheJson, selectedProviderId)
        buildList {
            if (selectedModelId.isNotBlank()) add(selectedModelId)
            selectedProvider?.modelId?.takeIf { it.isNotBlank() }?.let { add(it) }
            addAll(liveFetched)
            addAll(cached)
        }.map { it.trim().removePrefix("models/") }.filter { it.isNotBlank() }.distinct().sorted()
    }
    val filteredModels = remember(availableModels, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) availableModels else availableModels.filter { it.lowercase().contains(q) }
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
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${slotType.slotNumber}. ${slotType.displayTitle}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close",
                        tint = colors.textSecondary
                    )
                }
            }

            if (providers.isEmpty()) {
                Text(
                    text = "Add a provider first in Saved Providers above.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary
                )
                return@Column
            }

            // Saved Provider selection chips
            Text(
                text = "Saved Provider",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary
            )
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 120.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(providers, key = { it.id }) { p ->
                    val isSel = p.id == selectedProviderId
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                        border = BorderStroke(1.dp, if (isSel) colors.accent else colors.border),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable {
                                selectedProviderId = p.id
                                fetchStatus = ""
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = p.name.ifBlank { p.vendor },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isSel) colors.textPrimary else colors.textSecondary,
                                fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (isSel) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "Selected provider",
                                    tint = colors.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Search / manual model input + Fetch Models button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.background.copy(alpha = 0.55f))
                        .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(modifier = Modifier.weight(1f)) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "Search or type model ID",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary.copy(alpha = 0.75f),
                                maxLines = 1
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                if (it.isNotBlank()) selectedModelId = it.trim()
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                            cursorBrush = SolidColor(colors.accent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("slot_picker_search_input")
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                        .clickable(enabled = !fetching && selectedProvider != null) {
                            val targetProv = selectedProvider ?: return@clickable
                            fetching = true
                            fetchStatus = ""
                            scope.launch {
                                val res = onFetchModels(targetProv)
                                fetching = false
                                if (res.ok) {
                                    liveFetched = res.models
                                    fetchStatus = "Fetched ${res.models.size} models"
                                } else {
                                    fetchStatus = res.message.ifBlank { "Fetch failed" }
                                }
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp)
                        .testTag("slot_picker_fetch_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    if (fetching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = colors.accent
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Fetch models",
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            if (fetchStatus.isNotBlank()) {
                Text(
                    text = fetchStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            }

            // Models list
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(filteredModels, key = { it }) { m ->
                    val isSel = m == selectedModelId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSel) colors.accent.copy(alpha = 0.14f) else colors.background.copy(alpha = 0f))
                            .clickable { selectedModelId = m }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = m,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp),
                            color = if (isSel) colors.accent else colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSel) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Selected model",
                                tint = colors.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            if (slotType == VoiceSlotType.LIVE_VOICE || slotType == VoiceSlotType.TTS) {
                val activeProto = providers.firstOrNull { it.id == selectedProviderId }?.protocol.orEmpty().lowercase()
                val voiceHint = when (activeProto) {
                    "gemini" -> "e.g., Kore, Charon, Aoede"
                    "openai_compat" -> "e.g., alloy, ash, sage, nova"
                    "elevenlabs" -> "ElevenLabs voice_id"
                    "deepgram" -> "e.g., aura-asteria-en"
                    else -> "Provider voice ID"
                }
                OutlinedTextField(
                    value = selectedVoiceId,
                    onValueChange = { selectedVoiceId = it },
                    label = { Text("Voice ID (optional)") },
                    placeholder = { Text(voiceHint) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("slot_picker_voice_id_input")
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = {
                    onConfirm(
                        selectedProviderId,
                        selectedModelId.ifBlank { searchQuery.trim() },
                        selectedVoiceId.trim()
                    )
                },
                enabled = selectedProviderId.isNotBlank() && (selectedModelId.isNotBlank() || searchQuery.isNotBlank()),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.background
                ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("slot_picker_lock_save_btn")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Save & Lock Slot",
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
