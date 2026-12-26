package com.example.ui.vm

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.JarvisApp
import com.example.core.BackupSummary
import com.example.core.ModelDiscoveryResult
import com.example.core.StagedImport
import com.example.core.VoiceOption
import com.example.core.tools.CapabilityState
import com.example.data.db.KnowledgeDocEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.db.SkillEntity
import com.example.data.prefs.JarvisSettings
import com.example.service.BackupWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.UUID

data class CapabilityStatusItem(
    val title: String,
    val detail: String,
    val state: CapabilityState,
    val actionKey: String = ""
)

/**
 * Lifecycle-safe ViewModel for Settings (6 destinations), AI Providers, Keystore vault,
 * Intelligence & Mind (Memory/Skills/Knowledge), SAF BackupWorker, and Permission Control Center.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JarvisApp
    private val dao = app.dao
    private val vault = app.vault
    private val settingsStore = app.settingsStore
    private val speechController = app.speechController
    private val aiClient = app.aiClient
    private val backupManager = app.backupManager

    val settings: StateFlow<JarvisSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, JarvisSettings())

    val providers: StateFlow<List<ProviderProfileEntity>> = dao.observeProviders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryItemEntity>> = dao.observeMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val skills: StateFlow<List<SkillEntity>> = dao.observeSkills()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val knowledgeDocs: StateFlow<List<KnowledgeDocEntity>> = dao.observeKnowledgeDocs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val availableVoices: StateFlow<List<VoiceOption>> = speechController.availableVoices
    val audioApiReady: StateFlow<Boolean> = speechController.audioApiReady
    val speechState: StateFlow<com.example.ui.components.SessionVisualState> = speechController.state
    val voiceError: StateFlow<String?> = speechController.lastError

    private val _isVerifyingModels = MutableStateFlow(false)
    val isVerifyingModels: StateFlow<Boolean> = _isVerifyingModels.asStateFlow()

    private val _verifyingMediaSlot = MutableStateFlow<String?>(null)
    val verifyingMediaSlot: StateFlow<String?> = _verifyingMediaSlot.asStateFlow()

    private val _mediaSlotErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val mediaSlotErrors: StateFlow<Map<String, String>> = _mediaSlotErrors.asStateFlow()

    private val _verifyProgress = MutableStateFlow<String?>(null)
    val verifyProgress: StateFlow<String?> = _verifyProgress.asStateFlow()

    private val _backupSummary = MutableStateFlow<BackupSummary?>(null)
    val backupSummary: StateFlow<BackupSummary?> = _backupSummary.asStateFlow()

    private val _stagedImport = MutableStateFlow<StagedImport?>(null)
    val stagedImport: StateFlow<StagedImport?> = _stagedImport.asStateFlow()

    private val _settingsToast = MutableStateFlow<String?>(null)
    val settingsToast: StateFlow<String?> = _settingsToast.asStateFlow()

    private val crashGuard = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            _settingsToast.value = "Recovered from error: ${throwable.localizedMessage ?: "unexpected failure"}"
        }
    }

    init {
        refreshBackupSummary()
        viewModelScope.launch(crashGuard) {
            kotlinx.coroutines.flow.combine(settingsStore.settingsFlow, dao.observeProviders()) { s, list ->
                s to list
            }.collect { (s, list) ->
                val persistedHealth = s.slotHealthMap()
                if (persistedHealth.isNotEmpty()) {
                    _slotHealth.value = persistedHealth + _slotHealth.value.filterKeys { k ->
                        val live = _slotHealth.value[k]
                        live != null && live.lastCheckedAtMs > (persistedHealth[k]?.lastCheckedAtMs ?: 0L)
                    }
                }
                if (list.any { it.isEnabled }) {
                    val resolution = com.example.core.voice.VoiceSlotAutoResolver.resolveForProviderSave(
                        newlySavedProvider = null,
                        allProviders = list,
                        currentLiveSlot = s.liveVoiceSlot,
                        currentSttSlot = s.sttSlot,
                        currentBrainSlot = s.aiBrainSlot,
                        currentTtsSlot = s.ttsSlot,
                        preferredVoiceId = s.selectedVoiceId,
                        discoveredModelsLookup = { p -> getProviderModelsFromCache(s.providerModelsCacheJson, p.id) },
                        defaultBrainChatModel = s.chatModelId
                    )
                    val changed = resolution.liveVoiceSlot != s.liveVoiceSlot ||
                        resolution.sttSlot != s.sttSlot ||
                        resolution.aiBrainSlot != s.aiBrainSlot ||
                        resolution.ttsSlot != s.ttsSlot
                    if (changed) {
                        settingsStore.update { cur ->
                            var updated = cur.copy(
                                liveVoiceSlot = resolution.liveVoiceSlot,
                                sttSlot = resolution.sttSlot,
                                aiBrainSlot = resolution.aiBrainSlot,
                                ttsSlot = resolution.ttsSlot,
                                liveVoiceModelId = resolution.liveVoiceSlot.modelId.ifBlank { cur.liveVoiceModelId },
                                voiceLiveModelId = resolution.liveVoiceSlot.modelId.ifBlank { cur.voiceLiveModelId },
                                liveVoiceModelLocked = resolution.liveVoiceSlot.isConfigured,
                                chatModelId = resolution.aiBrainSlot.modelId.ifBlank { cur.chatModelId }
                            )
                            resolution.autoLockedSlots.forEach { slotType ->
                                val slot = updated.slotFor(slotType)
                                if (slot.isConfigured) {
                                    val prov = list.firstOrNull { it.id == slot.providerId }
                                    val detail = if (slotType == com.example.core.voice.VoiceSlotType.LIVE_VOICE) {
                                        "Auto-locked (${prov?.vendor ?: "Live"} • ${slot.audioFormat}/${slot.sampleRate}Hz)"
                                    } else {
                                        "Auto-locked (${prov?.vendor ?: "Provider"} • ${slot.modelId})"
                                    }
                                    val autoHealth = com.example.core.voice.SlotHealthState(
                                        status = com.example.core.voice.SlotVerificationStatus.CONFIGURED,
                                        detail = detail,
                                        lastCheckedAtMs = System.currentTimeMillis()
                                    )
                                    updated = updated.withSlotHealth(slotType, autoHealth)
                                    _slotHealth.value = _slotHealth.value + (slotType to autoHealth)
                                }
                            }
                            updated
                        }
                    }
                }
                val active = list.firstOrNull { it.isDefault } ?: list.firstOrNull()
                val activeVoiceProv = list.firstOrNull { it.id == s.liveVoiceSlot.providerId && it.isEnabled }
                    ?: list.firstOrNull { it.id == s.ttsSlot.providerId && it.isEnabled }
                    ?: active
                speechController.setResponseTimeLimitSec(s.responseTimeLimitSec)
                speechController.syncAvailableVoicesForProvider(activeVoiceProv)
                if (activeVoiceProv != null) {
                    val migratedSettings = com.example.data.prefs.SettingsDataStore.migrateLegacyGeminiVoiceIfNeeded(
                        current = s,
                        activeProviderId = activeVoiceProv.id,
                        activeProviderProtocol = activeVoiceProv.protocol
                    )
                    if (migratedSettings != s) {
                        val migratedGender = speechController.availableVoices.value
                            .firstOrNull { it.id.equals(migratedSettings.selectedVoiceId, ignoreCase = true) }
                            ?.gender ?: s.voiceGender
                        settingsStore.update { cur ->
                            val updated = com.example.data.prefs.SettingsDataStore.migrateLegacyGeminiVoiceIfNeeded(
                                current = cur,
                                activeProviderId = activeVoiceProv.id,
                                activeProviderProtocol = activeVoiceProv.protocol
                            )
                            updated.copy(voiceGender = migratedGender)
                        }
                    } else if (s.selectedVoiceId.isNotBlank()) {
                        val migratedVoice = com.example.core.voice.VoiceSanitizer.migrateVoiceForProtocol(
                            protocol = activeVoiceProv.protocol,
                            rawVoice = s.selectedVoiceId,
                            forRealtime = false,
                            fallbackModel = s.ttsSlot.modelId.ifBlank { activeVoiceProv.modelId }
                        )
                        if (!migratedVoice.equals(s.selectedVoiceId.removePrefix("api_").trim(), ignoreCase = false) ||
                            s.selectedVoiceId.startsWith("api_")
                        ) {
                            val migratedGender = speechController.availableVoices.value
                                .firstOrNull { it.id.equals(migratedVoice, ignoreCase = true) }
                                ?.gender ?: s.voiceGender
                            settingsStore.update { cur ->
                                cur.copy(
                                    selectedVoiceId = migratedVoice,
                                    voiceGender = migratedGender
                                ).withVoiceIdForProvider(activeVoiceProv.id, migratedVoice)
                            }
                        }
                    }
                }
                val bridgeProv = activeVoiceProv ?: active
                val key = bridgeProv?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
                val directVoiceModel = bridgeProv?.let {
                    if (it.id == s.liveVoiceSlot.providerId && s.liveVoiceSlot.modelId.isNotBlank()) {
                        s.liveVoiceSlot.modelId
                    } else {
                        resolveDirectVoiceModel(it.protocol, s.voiceLiveModelId)
                    }
                } ?: s.voiceLiveModelId
                val directReady = bridgeProv != null && (!key.isNullOrBlank() || bridgeProv.baseUrl.contains("localhost") || bridgeProv.baseUrl.contains("127.0.0.1"))
                speechController.updateSavedProvidersForVoiceBridge(
                    activeProvider = bridgeProv,
                    activeApiKey = key,
                    allProviders = list,
                    keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
                    voiceModelId = directVoiceModel,
                    verified = directReady || s.voiceModelVerified,
                    liveConversation = s.liveConversation
                )
            }
        }
    }

    fun clearToast() { _settingsToast.value = null }

    fun updateSettings(block: (JarvisSettings) -> JarvisSettings) {
        viewModelScope.launch(crashGuard) {
            val prev = settings.value
            settingsStore.update(block)
            val updated = settings.value
            if (updated.responseTimeLimitSec != prev.responseTimeLimitSec) {
                speechController.setResponseTimeLimitSec(updated.responseTimeLimitSec)
            }
            if (updated.selectedVoiceId != prev.selectedVoiceId && updated.selectedVoiceId.isNotBlank()) {
                val activeList = dao.getAllProvidersOnce()
                val liveProv = activeList.firstOrNull { it.id == updated.liveVoiceSlot.providerId }
                    ?: activeList.firstOrNull { it.isDefault }
                val ttsProv = activeList.firstOrNull { it.id == updated.ttsSlot.providerId }
                    ?: activeList.firstOrNull { it.isDefault }
                val newSelected = updated.selectedVoiceId.trim()
                settingsStore.update { cur ->
                    var next = cur
                    if (liveProv != null) {
                        val migratedLive = com.example.core.voice.VoiceSanitizer.migrateVoiceForProtocol(
                            liveProv.protocol, newSelected, forRealtime = true, fallbackModel = cur.liveVoiceSlot.modelId
                        )
                        next = next.withVoiceIdForProvider(liveProv.id, migratedLive)
                        if (cur.liveVoiceSlot.isConfigured) {
                            next = next.withLockedSlot(
                                com.example.core.voice.VoiceSlotType.LIVE_VOICE,
                                cur.liveVoiceSlot.copy(voiceId = migratedLive)
                            )
                        }
                    }
                    if (ttsProv != null) {
                        val migratedTts = com.example.core.voice.VoiceSanitizer.migrateVoiceForProtocol(
                            ttsProv.protocol, newSelected, forRealtime = false, fallbackModel = cur.ttsSlot.modelId
                        )
                        next = next.withVoiceIdForProvider(ttsProv.id, migratedTts)
                        if (cur.ttsSlot.isConfigured) {
                            next = next.withLockedSlot(
                                com.example.core.voice.VoiceSlotType.TTS,
                                cur.ttsSlot.copy(voiceId = migratedTts)
                            )
                        }
                    }
                    next
                }
                speechController.onSelectedVoiceChanged(newSelected)
            }
            BackupWorker.schedulePeriodic(app, updated.autoBackupEnabled)
        }
    }

    fun resetAppearance() {
        viewModelScope.launch(crashGuard) {
            settingsStore.resetAppearance()
            _settingsToast.value = "Appearance reset to default Dark Navy + Neon Cyan."
        }
    }

    fun resetVoice() {
        viewModelScope.launch(crashGuard) {
            settingsStore.resetVoice()
            _settingsToast.value = "Voice & Speech settings reset."
        }
    }

    fun toggleProviderEnabled(providerId: String, enabled: Boolean) {
        viewModelScope.launch(crashGuard) {
            dao.setProviderEnabled(providerId, enabled)
            app.cascadeRouter.invalidateProvider(providerId)
            syncVoiceBridgeNow()
        }
    }

    fun toggleProviderPin(providerId: String) {
        viewModelScope.launch(crashGuard) {
            dao.toggleProviderPin(providerId)
            app.cascadeRouter.invalidateProvider(providerId)
            syncVoiceBridgeNow()
        }
    }

    fun moveProviderPin(providerId: String, delta: Int) {
        viewModelScope.launch(crashGuard) {
            dao.moveProviderPriority(providerId, delta)
            app.cascadeRouter.invalidateProvider(providerId)
            syncVoiceBridgeNow()
        }
    }

    fun promoteProviderToPrimary(providerId: String) {
        viewModelScope.launch(crashGuard) {
            dao.promoteProviderToPrimary(providerId)
            app.cascadeRouter.invalidateProvider(providerId)
            syncVoiceBridgeNow()
        }
    }

    fun setAutoRoutingEnabled(enabled: Boolean) {
        viewModelScope.launch(crashGuard) {
            settingsStore.update { it.copy(autoRoutingEnabled = enabled) }
            if (!enabled) {
                app.cascadeRouter.clearStickyAndCooldowns()
            }
            _settingsToast.value = if (enabled) {
                "Auto Routing enabled — sequential cascade across pinned & available providers."
            } else {
                "Auto Routing disabled — strictly locked to Primary provider & model."
            }
        }
    }

    fun saveProviderVoiceId(providerId: String, voiceId: String) {
        if (providerId.isBlank()) return
        viewModelScope.launch(crashGuard) {
            val prov = dao.getAllProvidersOnce().firstOrNull { it.id == providerId }
            val sanitized = if (prov != null && voiceId.isNotBlank()) {
                com.example.core.voice.VoiceSanitizer.sanitizeForProtocol(prov.protocol, voiceId)
            } else {
                voiceId.trim()
            }
            settingsStore.update { it.withVoiceIdForProvider(providerId, sanitized) }
        }
    }

    fun saveProviderProfile(
        existingId: String?,
        name: String,
        tabType: String,
        vendor: String,
        baseUrl: String,
        protocol: String,
        modelId: String,
        isFreeModel: Boolean,
        apiKeyPlaintext: String,
        makeDefault: Boolean
    ) {
        viewModelScope.launch(crashGuard) {
            val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
            val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
            val normalizedModel = aiClient.normalizeModelId(modelId, effectiveProtocol)
            val allExisting = dao.getAllProvidersOnce()
            val matchedExisting = if (!existingId.isNullOrBlank()) {
                allExisting.firstOrNull { it.id == existingId }
            } else {
                allExisting.firstOrNull {
                    it.tabType == tabType &&
                        it.vendor.equals(vendor, ignoreCase = true) &&
                        it.baseUrl.trim().trimEnd('/').equals(normalizedUrl.trimEnd('/'), ignoreCase = true)
                }
            }
            val id = matchedExisting?.id ?: UUID.randomUUID().toString()
            val alias = matchedExisting?.keyAlias?.ifBlank { "provider_key_$id" } ?: "provider_key_$id"
            val previousKey = vault.readSecret(alias).orEmpty()
            val hadKey = (matchedExisting?.hasApiKey == true) || previousKey.isNotBlank()
            var hasKey = hadKey
            val cleanTypedKey = apiKeyPlaintext.trim()
            val isBrandNewKey = cleanTypedKey.isNotBlank() && cleanTypedKey != previousKey
            if (cleanTypedKey.isNotBlank()) {
                hasKey = vault.storeSecret(alias, cleanTypedKey)
            }

            val assignedPinOrder: Int?
            val assignedDefault: Boolean
            when {
                allExisting.isEmpty() -> {
                    assignedPinOrder = 1
                    assignedDefault = true
                }
                matchedExisting != null -> {
                    if (makeDefault && matchedExisting.pinOrder != 1) {
                        assignedPinOrder = 1
                        assignedDefault = true
                    } else {
                        assignedPinOrder = matchedExisting.pinOrder
                        assignedDefault = matchedExisting.isDefault
                    }
                }
                makeDefault && allExisting.none { it.pinOrder == 1 || it.isDefault } -> {
                    assignedPinOrder = 1
                    assignedDefault = true
                }
                makeDefault -> {
                    // Add new provider as Priority 1 only when explicitly requested
                    assignedPinOrder = 1
                    assignedDefault = true
                }
                else -> {
                    assignedPinOrder = null
                    assignedDefault = false
                }
            }
            if (assignedDefault) {
                dao.clearDefaultProvider()
            }

            val cachedModels = getProviderModelsFromCache(settings.value.providerModelsCacheJson, id)
            val resolvedCaps = com.example.core.ProviderCapabilityResolver.capabilitiesFor(
                ProviderProfileEntity(
                    id = id,
                    name = name.trim().ifEmpty { vendor },
                    tabType = tabType,
                    vendor = vendor,
                    baseUrl = normalizedUrl,
                    protocol = effectiveProtocol,
                    modelId = normalizedModel
                ),
                discoveredModels = cachedModels
            ).joinToString(",") { it.name }

            val endpointOrModelChanged = matchedExisting != null && (
                !matchedExisting.baseUrl.equals(normalizedUrl, ignoreCase = true) ||
                    !matchedExisting.modelId.equals(normalizedModel, ignoreCase = true) ||
                    isBrandNewKey
                )

            val effectiveFree = isFreeModel || aiClient.isFreeCandidate(normalizedModel, normalizedUrl)
            val savedEntity = ProviderProfileEntity(
                id = id,
                name = name.trim().ifEmpty { matchedExisting?.name?.ifBlank { vendor } ?: vendor },
                tabType = tabType,
                vendor = vendor,
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                modelId = normalizedModel,
                isFreeModel = effectiveFree,
                isDefault = assignedDefault,
                keyAlias = alias,
                hasApiKey = hasKey,
                lastTestOk = if (endpointOrModelChanged) null else matchedExisting?.lastTestOk,
                lastTestNote = if (endpointOrModelChanged) "" else matchedExisting?.lastTestNote.orEmpty(),
                updatedAt = System.currentTimeMillis(),
                isEnabled = matchedExisting?.isEnabled ?: true,
                pinOrder = assignedPinOrder,
                capabilitiesCsv = resolvedCaps,
                verifiedModelsCsv = if (endpointOrModelChanged) "" else matchedExisting?.verifiedModelsCsv.orEmpty(),
                lastLatencyMs = matchedExisting?.lastLatencyMs ?: 0L
            )
            dao.upsertProvider(savedEntity)
            if (assignedDefault && assignedPinOrder == 1) {
                dao.promoteProviderToPrimary(id)
            }
            app.cascadeRouter.invalidateProvider(id)
            val refreshedList = dao.getAllProvidersOnce()
            var autoLockedResult: com.example.core.voice.VoiceSlotAutoResolver.AutoLockResolution? = null
            // Zero-touch auto-provision & auto-lock ALL 4 slots without erasing any existing valid locked slot.
            settingsStore.update { cur ->
                val baseCur = cur.copy(
                    chatModelId = cur.chatModelId.ifBlank { normalizedModel },
                    chatModelFree = if (cur.chatModelId.isBlank() && normalizedModel.isNotBlank()) effectiveFree else cur.chatModelFree,
                    chatModelVerified = if (endpointOrModelChanged && cur.chatModelId == normalizedModel) false else cur.chatModelVerified,
                    lastModelVerifyAt = if (isBrandNewKey) System.currentTimeMillis() else cur.lastModelVerifyAt
                )
                val resolution = com.example.core.voice.VoiceSlotAutoResolver.resolveForProviderSave(
                    newlySavedProvider = savedEntity,
                    allProviders = refreshedList,
                    currentLiveSlot = baseCur.liveVoiceSlot,
                    currentSttSlot = baseCur.sttSlot,
                    currentBrainSlot = baseCur.aiBrainSlot,
                    currentTtsSlot = baseCur.ttsSlot,
                    preferredVoiceId = baseCur.selectedVoiceId,
                    discoveredModelsLookup = { p -> getProviderModelsFromCache(baseCur.providerModelsCacheJson, p.id) },
                    defaultBrainChatModel = baseCur.chatModelId
                )
                autoLockedResult = resolution
                var updated = baseCur.copy(
                    liveVoiceSlot = resolution.liveVoiceSlot,
                    sttSlot = resolution.sttSlot,
                    aiBrainSlot = resolution.aiBrainSlot,
                    ttsSlot = resolution.ttsSlot,
                    liveVoiceModelId = resolution.liveVoiceSlot.modelId.ifBlank { baseCur.liveVoiceModelId },
                    voiceLiveModelId = resolution.liveVoiceSlot.modelId.ifBlank { baseCur.voiceLiveModelId },
                    liveVoiceModelLocked = resolution.liveVoiceSlot.isConfigured,
                    chatModelId = resolution.aiBrainSlot.modelId.ifBlank { baseCur.chatModelId }
                )
                val existingHealth = updated.slotHealthMap()
                com.example.core.voice.VoiceSlotType.entries.forEach { slotType ->
                    val slot = updated.slotFor(slotType)
                    if (slot.isConfigured) {
                        val prevHealth = existingHealth[slotType]
                        val sameHashVerified = prevHealth?.status == com.example.core.voice.SlotVerificationStatus.VERIFIED &&
                            prevHealth.verifiedConfigHash == slot.configHash &&
                            !isBrandNewKey
                        if (!sameHashVerified && (slotType in resolution.autoLockedSlots || prevHealth == null)) {
                            val prov = refreshedList.firstOrNull { it.id == slot.providerId }
                            val health = com.example.core.voice.SlotHealthState(
                                status = com.example.core.voice.SlotVerificationStatus.CONFIGURED,
                                detail = "Auto-locked (${prov?.vendor ?: "Provider"} • ${slot.modelId})",
                                lastCheckedAtMs = System.currentTimeMillis()
                            )
                            updated = updated.withSlotHealth(slotType, health)
                            _slotHealth.value = _slotHealth.value + (slotType to health)
                        }
                    }
                }
                updated
            }
            val refreshedActive = refreshedList.firstOrNull { it.isDefault } ?: savedEntity
            val refreshedActiveKey = if (refreshedActive.id == savedEntity.id) {
                cleanTypedKey.ifBlank { previousKey }.ifBlank { null }
            } else {
                if (refreshedActive.keyAlias.isNotBlank()) vault.readSecret(refreshedActive.keyAlias) else null
            }
            val liveSlot = autoLockedResult?.liveVoiceSlot ?: settings.value.liveVoiceSlot
            val liveModelForActive = if (liveSlot.isConfigured) liveSlot.modelId else ""
            speechController.updateActiveVoiceConfig(
                provider = refreshedActive,
                apiKey = refreshedActiveKey,
                voiceModelId = liveModelForActive,
                verified = liveSlot.isConfigured
            )
            syncVoiceBridgeNow()
            // Quiet single-pass TTS verification on newly auto-locked or unverified configHash (no blocking popups)
            val resolvedTts = autoLockedResult?.ttsSlot
            if (resolvedTts != null && resolvedTts.isConfigured) {
                val ttsHealth = settings.value.slotHealthMap()[com.example.core.voice.VoiceSlotType.TTS]
                if (ttsHealth?.status != com.example.core.voice.SlotVerificationStatus.VERIFIED ||
                    ttsHealth.verifiedConfigHash != resolvedTts.configHash ||
                    isBrandNewKey
                ) {
                    viewModelScope.launch(Dispatchers.IO + crashGuard) {
                        verifyLockedSlot(
                            slotType = com.example.core.voice.VoiceSlotType.TTS,
                            force = false,
                            showToast = false
                        )
                    }
                }
            }
            _settingsToast.value = if (matchedExisting != null) {
                "Updated \"${savedEntity.vendor}\" (4 slots locked)."
            } else {
                "Saved \"${savedEntity.vendor}\" (4 slots auto-locked)."
            }
        }
    }

    fun setVoicePipelineMode(mode: com.example.core.voice.VoicePipelineMode) {
        viewModelScope.launch(crashGuard) {
            settingsStore.update { it.copy(voicePipelineMode = mode.name) }
            _settingsToast.value = "Voice pipeline set to ${mode.shortLabel}."
        }
    }

    private val _slotHealth = MutableStateFlow<Map<com.example.core.voice.VoiceSlotType, com.example.core.voice.SlotHealthState>>(emptyMap())
    val slotHealth: StateFlow<Map<com.example.core.voice.VoiceSlotType, com.example.core.voice.SlotHealthState>> = _slotHealth.asStateFlow()

    fun saveLockedSlot(
        slotType: com.example.core.voice.VoiceSlotType,
        providerId: String,
        modelId: String,
        voiceId: String = ""
    ) {
        val cleanPid = providerId.trim()
        val cleanMid = modelId.trim()
        if (cleanPid.isBlank() || cleanMid.isBlank()) {
            _settingsToast.value = "Select both a saved provider and model ID."
            return
        }
        viewModelScope.launch(crashGuard) {
            val prov = dao.getAllProvidersOnce().firstOrNull { it.id == cleanPid }
            val normalizedModel = com.example.core.AiProviderClient.normalizeModelIdStatic(
                cleanMid,
                prov?.protocol ?: "openai_compat"
            )
            val adapter = prov?.let { com.example.core.voice.adapters.VoiceProviderAdapterRegistry.resolve(it) }
            val streamingCapable = adapter?.capabilities?.supportsStreamingStt == true &&
                slotType == com.example.core.voice.VoiceSlotType.STT
            val baseLocked = com.example.core.voice.LockedModelSlot(
                providerId = cleanPid,
                modelId = normalizedModel,
                voiceId = voiceId.trim(),
                isStreamingCapable = streamingCapable
            )
            val locked = if (prov != null) {
                com.example.core.voice.VoiceSlotAutoResolver.enrichSlotMetadata(
                    slotType = slotType,
                    slot = baseLocked,
                    provider = prov,
                    preferredVoiceId = settings.value.selectedVoiceId
                )
            } else baseLocked
            val health = com.example.core.voice.SlotHealthState(
                status = com.example.core.voice.SlotVerificationStatus.CONFIGURED,
                detail = if (slotType == com.example.core.voice.VoiceSlotType.STT) {
                    if (streamingCapable) "Streaming STT ready" else "Batch WAV STT"
                } else "Locked (${locked.audioFormat.ifBlank { "ready" }})",
                lastCheckedAtMs = System.currentTimeMillis()
            )
            settingsStore.update { cur ->
                cur.withLockedSlot(slotType, locked).withSlotHealth(slotType, health)
            }
            _slotHealth.value = _slotHealth.value + (slotType to health)
            if (slotType == com.example.core.voice.VoiceSlotType.LIVE_VOICE && prov != null) {
                val key = if (prov.keyAlias.isNotBlank()) vault.readSecret(prov.keyAlias) else null
                speechController.updateActiveVoiceConfig(prov, key, normalizedModel, verified = true)
            }
            _settingsToast.value = "${slotType.displayTitle} locked: ${prov?.vendor ?: "Provider"} • $normalizedModel"
        }
    }

    suspend fun verifyLockedSlot(
        slotType: com.example.core.voice.VoiceSlotType,
        force: Boolean = true,
        showToast: Boolean = force
    ): com.example.core.voice.SlotHealthState {
        val currentSettings = settings.value
        val slot = currentSettings.slotFor(slotType)
        if (!slot.isConfigured) {
            val uncfg = com.example.core.voice.SlotHealthState(
                status = com.example.core.voice.SlotVerificationStatus.UNCONFIGURED,
                detail = "Lock a provider and model first."
            )
            _slotHealth.value = _slotHealth.value + (slotType to uncfg)
            return uncfg
        }
        val prov = dao.getAllProvidersOnce().firstOrNull { it.id == slot.providerId }
        if (prov == null) {
            val missing = com.example.core.voice.SlotHealthState(
                status = com.example.core.voice.SlotVerificationStatus.FAILED,
                detail = "Saved provider no longer exists."
            )
            _slotHealth.value = _slotHealth.value + (slotType to missing)
            return missing
        }
        val expectedHash = slot.configHash.ifBlank { slot.computeConfigHash(prov.protocol) }
        val persisted = currentSettings.slotHealthMap()[slotType]
        if (!force &&
            persisted != null &&
            persisted.status == com.example.core.voice.SlotVerificationStatus.VERIFIED &&
            persisted.verifiedConfigHash == expectedHash
        ) {
            _slotHealth.value = _slotHealth.value + (slotType to persisted)
            return persisted
        }
        val key = if (prov.keyAlias.isNotBlank()) vault.readSecret(prov.keyAlias).orEmpty() else ""
        val adapter = com.example.core.voice.adapters.VoiceProviderAdapterRegistry.resolve(prov)
        val rawResult = adapter.verifySlot(
            slotType = slotType,
            provider = prov,
            modelId = slot.modelId,
            apiKey = key,
            voiceId = slot.voiceId.ifBlank { currentSettings.selectedVoiceId },
            httpClient = com.example.core.voice.StreamingVoicePipeline.defaultHttpClient()
        )
        val result = if (rawResult.status == com.example.core.voice.SlotVerificationStatus.VERIFIED) {
            rawResult.copy(verifiedConfigHash = expectedHash)
        } else {
            rawResult.copy(verifiedConfigHash = "")
        }
        _slotHealth.value = _slotHealth.value + (slotType to result)
        settingsStore.update { cur -> cur.withSlotHealth(slotType, result) }
        if (showToast) {
            _settingsToast.value = "${slotType.displayTitle}: ${result.status.label} — ${result.detail}"
        }
        return result
    }

    suspend fun discoverModelsForProvider(provider: ProviderProfileEntity): ModelDiscoveryResult {
        val key = if (provider.keyAlias.isNotBlank()) vault.readSecret(provider.keyAlias) else null
        val res = aiClient.discoverModels(
            baseUrl = provider.baseUrl,
            protocol = provider.protocol,
            apiKey = key,
            localOnly = settings.value.localOnly
        )
        if (res.ok && res.models.isNotEmpty() && !res.cancelledAsStale) {
            val trimmed = res.models.take(300)
            settingsStore.update { cur ->
                val updatedCache = putProviderModelsInCache(cur.providerModelsCacheJson, provider.id, trimmed)
                val updatedPricing = putProviderPricingInCache(cur.freePricingCacheJson, provider.id, res.freeModelMap)
                cur.copy(
                    providerModelsCacheJson = updatedCache,
                    freePricingCacheJson = updatedPricing,
                    discoveredModelsCsv = (trimmed + cur.discoveredModelsCsv.split(","))
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(300)
                        .joinToString(",")
                )
            }
        }
        return res
    }

    /**
     * Verifies ONLY the Image or Video Generation model slot on demand.
     */
    fun verifyMediaSlot(slot: String) {
        val cleanSlot = slot.lowercase()
        if (cleanSlot != "image" && cleanSlot != "video") return
        viewModelScope.launch(crashGuard) {
            if (_verifyingMediaSlot.value != null) return@launch
            val active = dao.getAllProvidersOnce().let { list ->
                list.firstOrNull { it.isDefault } ?: list.firstOrNull()
            } ?: run {
                _settingsToast.value = "Add an AI Provider API key first."
                return@launch
            }
            val s = settings.value
            val targetModel = if (cleanSlot == "image") s.imageModelId else s.videoModelId
            if (targetModel.isBlank()) {
                _settingsToast.value = "Select a ${cleanSlot.replaceFirstChar { it.uppercase() }} model first."
                return@launch
            }
            val key = if (active.keyAlias.isNotBlank()) vault.readSecret(active.keyAlias).orEmpty() else ""
            _verifyingMediaSlot.value = cleanSlot
            _verifyProgress.value = "Testing ${cleanSlot.replaceFirstChar { it.uppercase() }} model..."
            try {
                val res = aiClient.verifySingleMediaModel(
                    baseUrl = active.baseUrl,
                    protocol = active.protocol,
                    slot = cleanSlot,
                    modelId = targetModel,
                    apiKey = key,
                    localOnly = s.localOnly
                )
                settingsStore.update { cur ->
                    val preserveOnTransient = !res.verified && (res.rateLimited || res.transientError) &&
                        if (cleanSlot == "image") cur.imageModelVerified else cur.videoModelVerified
                    when (cleanSlot) {
                        "image" -> cur.copy(
                            imageModelVerified = if (preserveOnTransient) true else res.verified,
                            imageModelFree = if (preserveOnTransient) cur.imageModelFree else (res.verified && res.isFree)
                        )
                        else -> cur.copy(
                            videoModelVerified = if (preserveOnTransient) true else res.verified,
                            videoModelFree = if (preserveOnTransient) cur.videoModelFree else (res.verified && res.isFree)
                        )
                    }
                }
                if (res.verified) {
                    _mediaSlotErrors.value = _mediaSlotErrors.value - cleanSlot
                } else {
                    _mediaSlotErrors.value = _mediaSlotErrors.value + (cleanSlot to res.detail)
                }
                _settingsToast.value = "${cleanSlot.replaceFirstChar { it.uppercase() }} (${res.modelId}): ${res.detail}"
            } finally {
                _verifyingMediaSlot.value = null
                _verifyProgress.value = null
            }
        }
    }

    fun reVerifyAllModels(forceRefresh: Boolean = false) {
        viewModelScope.launch(crashGuard) {
            val active = dao.getAllProvidersOnce().let { list ->
                list.firstOrNull { it.isDefault } ?: list.firstOrNull()
            } ?: run {
                _settingsToast.value = "Add an AI Provider API key first."
                return@launch
            }
            val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(active.baseUrl, active.protocol)
            val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(active.baseUrl, effectiveProtocol)
            val key = if (active.keyAlias.isNotBlank()) vault.readSecret(active.keyAlias).orEmpty() else ""
            runAutoVerify(
                providerId = active.id,
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = key,
                fallbackChatModel = settings.value.chatModelId.ifBlank { active.modelId },
                sameKeyAndEndpoint = true,
                forceRefresh = forceRefresh
            )
        }
    }

    suspend fun testAndVerifyProvider(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?
    ): com.example.core.AutoVerifyReport {
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val effectiveKey = resolveEffectiveApiKey(normalizedUrl, apiKey)
        val normalizedModel = aiClient.normalizeModelId(modelId, effectiveProtocol)

        val currentDefault = dao.getAllProvidersOnce().let { list ->
            list.firstOrNull { it.isDefault } ?: list.firstOrNull()
        }
        val storedKey = currentDefault?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias).orEmpty() else "" }.orEmpty()
        val sameKeyAndEndpoint = currentDefault != null &&
            currentDefault.baseUrl.trim().trimEnd('/').equals(normalizedUrl.trimEnd('/'), ignoreCase = true) &&
            currentDefault.protocol.equals(effectiveProtocol, ignoreCase = true) &&
            (apiKey.isNullOrBlank() || apiKey.trim() == storedKey)

        _isVerifyingModels.value = true
        _verifyProgress.value = "Verifying models in parallel..."
        return try {
            val report = aiClient.autoDiscoverAndVerifyModels(
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = effectiveKey,
                fallbackChatModel = normalizedModel,
                localOnly = settings.value.localOnly,
                forceRefresh = false,
                onProgress = { msg -> _verifyProgress.value = msg }
            )
            val toastMsg = persistVerifyReport(null, normalizedUrl, effectiveProtocol, effectiveKey, normalizedModel, report, sameKeyAndEndpoint)
            _settingsToast.value = toastMsg
            report
        } finally {
            _isVerifyingModels.value = false
        }
    }

    private suspend fun runAutoVerify(
        providerId: String,
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        fallbackChatModel: String,
        sameKeyAndEndpoint: Boolean,
        forceRefresh: Boolean
    ) {
        if (_isVerifyingModels.value) return
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanFallback = aiClient.normalizeModelId(fallbackChatModel, effectiveProtocol)
        _isVerifyingModels.value = true
        _verifyProgress.value = "Verifying models in parallel..."
        try {
            val report = aiClient.autoDiscoverAndVerifyModels(
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = apiKey,
                fallbackChatModel = cleanFallback,
                localOnly = settings.value.localOnly,
                forceRefresh = forceRefresh,
                onProgress = { msg -> _verifyProgress.value = msg }
            )
            val toastMsg = persistVerifyReport(providerId, normalizedUrl, effectiveProtocol, apiKey, cleanFallback, report, sameKeyAndEndpoint)
            _settingsToast.value = toastMsg
        } finally {
            _isVerifyingModels.value = false
        }
    }

    private suspend fun persistVerifyReport(
        providerId: String?,
        normalizedUrl: String,
        effectiveProtocol: String,
        apiKey: String?,
        fallbackChatModel: String,
        report: com.example.core.AutoVerifyReport,
        sameKeyAndEndpoint: Boolean
    ): String {
        val before = settings.value
        val merged = mergeVerifyReportWithStickyState(before, report, sameKeyAndEndpoint)
        if (merged != before) {
            settingsStore.update { cur ->
                mergeVerifyReportWithStickyState(cur, report, sameKeyAndEndpoint)
            }
        }
        val keptExistingOnError = report.rateLimited && (merged.chatModelVerified || merged.voiceModelVerified || merged.imageModelVerified || merged.videoModelVerified)

        val updatedProviders = dao.getAllProvidersOnce()
        val existing = (providerId?.let { id -> updatedProviders.firstOrNull { it.id == id } })
            ?: updatedProviders.firstOrNull { it.baseUrl.trim().trimEnd('/') == normalizedUrl.trimEnd('/') }
            ?: updatedProviders.firstOrNull { it.isDefault }
            ?: updatedProviders.firstOrNull()
        if (existing != null && merged.chatModelVerified && merged.chatModelId.isNotBlank()) {
            dao.upsertProvider(
                existing.copy(
                    protocol = effectiveProtocol,
                    baseUrl = normalizedUrl,
                    modelId = merged.chatModelId,
                    isFreeModel = merged.chatModelFree,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        speechController.updateActiveVoiceConfig(
            provider = existing,
            apiKey = apiKey,
            voiceModelId = merged.voiceLiveModelId,
            verified = merged.voiceModelVerified
        )
        return when {
            keptExistingOnError -> "Rate limited (429) — keeping existing connected model"
            report.transientError && (merged.chatModelVerified || merged.voiceModelVerified) -> "Temporary network issue — keeping existing connected model"
            else -> report.message
        }
    }

    fun selectCapabilitySlot(slot: String, modelId: String) {
        viewModelScope.launch(crashGuard) {
            val clean = modelId.trim()
            if (clean.isEmpty()) return@launch
            val isVerifiedCandidate = when (slot) {
                "image" -> aiClient.isImageCandidate(clean)
                "video" -> aiClient.isVideoCandidate(clean)
                "voice" -> aiClient.isLiveVoiceCandidate(clean)
                else -> aiClient.isChatCandidate(clean)
            }
            settingsStore.update { cur ->
                when (slot) {
                    "chat" -> cur.copy(
                        chatModelId = clean,
                        chatModelFree = aiClient.isFreeCandidate(clean),
                        chatModelVerified = cur.chatModelVerified && cur.chatModelId == clean
                    )
                    "voice" -> cur.copy(
                        voiceLiveModelId = clean,
                        voiceModelFree = aiClient.isFreeCandidate(clean),
                        voiceModelVerified = cur.voiceModelVerified && cur.voiceLiveModelId == clean
                    )
                    "image" -> cur.copy(
                        imageModelId = clean,
                        imageModelFree = aiClient.isFreeCandidate(clean),
                        imageModelVerified = isVerifiedCandidate && cur.imageModelVerified && cur.imageModelId == clean
                    )
                    "video" -> cur.copy(
                        videoModelId = clean,
                        videoModelFree = aiClient.isFreeCandidate(clean),
                        videoModelVerified = isVerifiedCandidate && cur.videoModelVerified && cur.videoModelId == clean
                    )
                    else -> cur
                }
            }
            if (slot == "image" || slot == "video") {
                _mediaSlotErrors.value = _mediaSlotErrors.value - slot
            }
            val active = dao.getAllProvidersOnce().let { list ->
                list.firstOrNull { it.isDefault } ?: list.firstOrNull()
            }
            if (slot == "chat" && active != null) {
                dao.upsertProvider(active.copy(modelId = clean, updatedAt = System.currentTimeMillis()))
            }
            if (slot == "voice") {
                val key = active?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
                speechController.updateActiveVoiceConfig(
                    provider = active,
                    apiKey = key,
                    voiceModelId = clean,
                    verified = settings.value.voiceModelVerified && settings.value.voiceLiveModelId == clean
                )
            }
        }
    }

    fun setDefaultProvider(id: String) {
        viewModelScope.launch(crashGuard) {
            dao.promoteProviderToPrimary(id)
            app.cascadeRouter.invalidateProvider(id)
            syncVoiceBridgeNow()
        }
    }

    fun deleteProvider(provider: ProviderProfileEntity) {
        viewModelScope.launch(crashGuard) {
            vault.removeSecret(provider.keyAlias)
            dao.deleteProvider(provider.id)
            app.cascadeRouter.invalidateProvider(provider.id)
            syncVoiceBridgeNow()
        }
    }

    private suspend fun syncVoiceBridgeNow() {
        val list = dao.getAllProvidersOnce()
        val s = settings.value
        val enabledList = list.filter { it.isEnabled }
        val active = enabledList.firstOrNull { it.pinOrder == 1 }
            ?: enabledList.firstOrNull { it.isDefault }
            ?: enabledList.firstOrNull()
        val key = active?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
        val directVoiceModel = active?.let {
            resolveDirectVoiceModel(it.protocol, s.voiceLiveModelId)
        } ?: s.voiceLiveModelId
        speechController.updateSavedProvidersForVoiceBridge(
            activeProvider = active,
            activeApiKey = key,
            allProviders = enabledList,
            keyLookup = { p -> if (p.keyAlias.isNotBlank()) vault.readSecret(p.keyAlias) else null },
            voiceModelId = directVoiceModel,
            verified = s.voiceModelVerified || (!key.isNullOrBlank() && directVoiceModel.isNotBlank()),
            liveConversation = s.liveConversation
        )
    }

    fun disableLocalOnly() {
        viewModelScope.launch(crashGuard) {
            settingsStore.update { it.copy(localOnly = false) }
            _settingsToast.value = "Local Only disabled — external AI requests allowed."
        }
    }

    fun cancelModelDiscovery() = aiClient.cancelStaleDiscovery()

    /**
     * Strict key resolution for form testing & discovery:
     * NEVER borrows another vendor's or default provider's key when testing an unsaved form or different host!
     */
    private fun resolveEffectiveApiKey(
        baseUrl: String,
        typedKey: String?,
        editingProviderId: String? = null
    ): String? {
        if (!typedKey.isNullOrBlank()) return typedKey.trim()
        if (editingProviderId.isNullOrBlank()) return null
        val clean = baseUrl.trim().trimEnd('/')
        val match = providers.value.firstOrNull { it.id == editingProviderId && it.keyAlias.isNotBlank() } ?: return null
        val sameHost = runCatching {
            java.net.URI(match.baseUrl.trim()).host.equals(java.net.URI(clean).host, ignoreCase = true)
        }.getOrDefault(match.baseUrl.trim().trimEnd('/').equals(clean, ignoreCase = true))
        return if (sameHost) vault.readSecret(match.keyAlias) else null
    }

    suspend fun discoverModels(
        baseUrl: String,
        protocol: String,
        apiKey: String?,
        editingProviderId: String? = null
    ): ModelDiscoveryResult {
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val effectiveKey = resolveEffectiveApiKey(normalizedUrl, apiKey, editingProviderId)
        val res = aiClient.discoverModels(normalizedUrl, effectiveProtocol, effectiveKey, localOnly = settings.value.localOnly)
        if (res.ok && res.models.isNotEmpty() && !res.cancelledAsStale) {
            val classified = aiClient.classifyModels(res.models, effectiveProtocol, normalizedUrl)
            settingsStore.update { cur ->
                val updatedCache = if (!editingProviderId.isNullOrBlank()) {
                    putProviderModelsInCache(cur.providerModelsCacheJson, editingProviderId, res.models.take(300))
                } else cur.providerModelsCacheJson
                val updatedPricing = if (!editingProviderId.isNullOrBlank() && res.freeModelMap.isNotEmpty()) {
                    putProviderPricingInCache(cur.freePricingCacheJson, editingProviderId, res.freeModelMap)
                } else cur.freePricingCacheJson
                cur.copy(
                    discoveredModelsCsv = res.models.take(300).joinToString(","),
                    providerModelsCacheJson = updatedCache,
                    freePricingCacheJson = updatedPricing,
                    chatModelId = if (cur.chatModelVerified) cur.chatModelId else cur.chatModelId.ifBlank { classified.chatCandidates.firstOrNull().orEmpty() },
                    voiceLiveModelId = if (cur.voiceModelVerified) cur.voiceLiveModelId else cur.voiceLiveModelId.ifBlank { classified.voiceCandidates.firstOrNull().orEmpty() },
                    imageModelId = if (cur.imageModelVerified) cur.imageModelId else cur.imageModelId.ifBlank { classified.imageCandidates.firstOrNull().orEmpty() },
                    videoModelId = if (cur.videoModelVerified) cur.videoModelId else cur.videoModelId.ifBlank { classified.videoCandidates.firstOrNull().orEmpty() }
                )
            }
        }
        return res
    }

    suspend fun testProviderConnection(
        baseUrl: String,
        protocol: String,
        modelId: String,
        apiKey: String?,
        editingProviderId: String? = null
    ): Pair<Boolean, String> {
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val effectiveKey = resolveEffectiveApiKey(normalizedUrl, apiKey, editingProviderId)
        val targetModel = aiClient.normalizeModelId(modelId, effectiveProtocol)
        val startedAt = System.currentTimeMillis()
        val res = aiClient.testConnection(
            baseUrl = normalizedUrl,
            protocol = effectiveProtocol,
            modelId = targetModel,
            apiKey = effectiveKey,
            localOnly = settings.value.localOnly
        )
        val latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        if (!editingProviderId.isNullOrBlank()) {
            val existing = dao.getAllProvidersOnce().firstOrNull { it.id == editingProviderId }
            if (existing != null && existing.baseUrl.trim().trimEnd('/').equals(normalizedUrl.trimEnd('/'), ignoreCase = true)) {
                dao.upsertProvider(
                    existing.copy(
                        lastTestOk = res.ok,
                        lastTestNote = com.example.core.SecretRedactor.redactSecrets(if (res.ok) "Connected (${latencyMs}ms)" else res.error),
                        lastLatencyMs = if (res.ok) latencyMs else existing.lastLatencyMs
                    )
                )
            }
        }
        return if (res.ok) {
            true to "Connected (${latencyMs}ms)"
        } else {
            false to com.example.core.SecretRedactor.redactSecrets(res.error.ifBlank { "Connection failed" })
        }
    }

    fun previewVoice(voice: VoiceOption) {
        val s = settings.value
        val enabledProviders = providers.value.filter { it.isEnabled }
        var ttsSlot = s.ttsSlot
        if (!ttsSlot.isConfigured && enabledProviders.isNotEmpty()) {
            val resolved = com.example.core.voice.VoiceSlotAutoResolver.pickBestSlotFromProviders(
                slotType = com.example.core.voice.VoiceSlotType.TTS,
                candidates = enabledProviders,
                preferredVoiceId = voice.id.ifBlank { s.selectedVoiceId },
                discoveredModelsLookup = { p -> getProviderModelsFromCache(s.providerModelsCacheJson, p.id) }
            )
            if (resolved != null) {
                ttsSlot = resolved
                viewModelScope.launch(crashGuard) {
                    settingsStore.update { cur -> cur.withLockedSlot(com.example.core.voice.VoiceSlotType.TTS, resolved) }
                }
            }
        }
        if (!ttsSlot.isConfigured) {
            speechController.latchVoiceError(
                com.example.core.voice.VoiceError.SlotNotConfigured(
                    com.example.core.voice.VoiceSlotType.TTS.displayTitle
                )
            )
            return
        }
        val prov = providers.value.firstOrNull { it.id == ttsSlot.providerId }
        if (prov == null) {
            speechController.latchVoiceError(
                com.example.core.voice.VoiceError.SlotNotConfigured(
                    com.example.core.voice.VoiceSlotType.TTS.displayTitle
                )
            )
            return
        }
        val apiKey = if (prov.keyAlias.isNotBlank()) vault.readSecret(prov.keyAlias) else null
        val speechLang = com.example.data.prefs.SpeechLanguage.fromName(s.speechLanguage)
        val deviceLang = java.util.Locale.getDefault().language.lowercase()
        val isIndic = speechLang == com.example.data.prefs.SpeechLanguage.HINDI ||
            speechLang == com.example.data.prefs.SpeechLanguage.HINGLISH ||
            speechLang == com.example.data.prefs.SpeechLanguage.BHOJPURI ||
            speechLang == com.example.data.prefs.SpeechLanguage.MARATHI ||
            (speechLang == com.example.data.prefs.SpeechLanguage.AUTO && (deviceLang == "hi" || deviceLang == "mr"))
        val sampleText = if (isIndic) {
            "नमस्ते, मैं जार्विस 2.0 हूँ। मेरी आवाज़ और गति तैयार है।"
        } else {
            "Hello, I am JARVIS 2.0. My voice and speed are ready."
        }
        val langTag = speechLang.localeTag.ifBlank { if (isIndic) "hi-IN" else "en-US" }
        speechController.speak(
            text = sampleText,
            voiceId = voice.id,
            rate = s.speechRate,
            activeProvider = prov.copy(modelId = ttsSlot.modelId),
            apiKey = apiKey,
            languageTag = langTag,
            usePreviewCache = true
        )
    }

    fun stopVoicePreview() {
        speechController.stopSpeaking()
    }

    // ---- Memory, Skills, Knowledge Base ----

    fun saveMemory(label: String, value: String, category: String = "General") {
        if (label.isBlank() || value.isBlank()) return
        viewModelScope.launch {
            dao.upsertMemory(MemoryItemEntity(UUID.randomUUID().toString(), label.trim(), value.trim(), category))
            refreshBackupSummary()
        }
    }

    fun updateMemory(id: String, label: String, value: String, category: String = "General") {
        if (id.isBlank() || label.isBlank() || value.isBlank()) return
        viewModelScope.launch {
            dao.upsertMemory(MemoryItemEntity(id, label.trim(), value.trim(), category))
            refreshBackupSummary()
        }
    }

    fun deleteMemory(id: String) { viewModelScope.launch { dao.deleteMemory(id); refreshBackupSummary() } }
    fun clearMemories() { viewModelScope.launch { dao.clearMemories(); refreshBackupSummary() } }
    fun setSkillEnabled(id: String, enabled: Boolean) { viewModelScope.launch { dao.setSkillEnabled(id, enabled) } }

    fun importCustomSkill(name: String, description: String, triggerHint: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            dao.upsertSkill(
                SkillEntity(
                    id = "custom_${UUID.randomUUID().toString().take(8)}",
                    name = name.trim(),
                    description = description.trim().ifEmpty { "User-imported custom skill." },
                    category = "Custom",
                    triggerExamples = triggerHint.trim(),
                    isEnabled = true,
                    isBuiltIn = false
                )
            )
        }
    }

    fun deleteCustomSkill(id: String) { viewModelScope.launch { dao.deleteCustomSkill(id) } }

    fun importKnowledgeUri(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val name = resolveDisplayName(context, uri)
                val mime = context.contentResolver.getType(uri) ?: "text/plain"
                val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                    val bos = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0 || total > 256_000) break
                        bos.write(buf, 0, n)
                        total += n
                    }
                    bos.toByteArray()
                } ?: ByteArray(0)
                val text = if (mime.startsWith("text/") || name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".json")) {
                    String(bytes, Charsets.UTF_8)
                } else {
                    "Indexed document ($name, ${bytes.size} bytes). Attach in Chat for multimodal Q&A."
                }
                val chunks = (text.length / 600).coerceAtLeast(1)
                dao.upsertKnowledgeDoc(
                    KnowledgeDocEntity(UUID.randomUUID().toString(), name, mime, bytes.size.toLong(), text.take(24_000), chunks)
                )
                refreshBackupSummary()
                _settingsToast.value = "Indexed \"$name\" ($chunks chunk(s))."
            }.onFailure { e ->
                _settingsToast.value = "Import failed: ${e.localizedMessage}"
            }
        }
    }

    fun deleteKnowledgeDoc(id: String) { viewModelScope.launch { dao.deleteKnowledgeDoc(id); refreshBackupSummary() } }

    // ---- SAF Backup & Restore ----

    fun refreshBackupSummary() {
        viewModelScope.launch { _backupSummary.value = backupManager.getSummary() }
    }

    fun setBackupFolder(uri: Uri) {
        val label = uri.lastPathSegment?.substringAfterLast(':') ?: "Selected Folder"
        updateSettings { it.copy(backupFolderUri = uri.toString(), backupFolderLabel = label) }
        _settingsToast.value = "Backup folder linked: $label"
    }

    fun exportAllBackup() {
        val uri = settings.value.backupFolderUri
        if (uri.isBlank()) {
            _settingsToast.value = "Select a backup folder first."
            return
        }
        viewModelScope.launch {
            backupManager.exportArchiveToFolder(uri)
                .onSuccess { msg ->
                    updateSettings { it.copy(lastBackupAt = System.currentTimeMillis()) }
                    _settingsToast.value = msg
                }
                .onFailure { e -> _settingsToast.value = "Export failed: ${e.localizedMessage}" }
        }
    }

    fun stageImportArchive(uri: Uri) {
        viewModelScope.launch {
            backupManager.stageImport(uri)
                .onSuccess { _stagedImport.value = it }
                .onFailure { e -> _settingsToast.value = "Validation failed: ${e.localizedMessage}" }
        }
    }

    fun confirmStagedImport() {
        val staged = _stagedImport.value ?: return
        viewModelScope.launch {
            val res = backupManager.applyStagedImport(staged)
            _stagedImport.value = null
            refreshBackupSummary()
            res.onSuccess { _settingsToast.value = it }
                .onFailure { _settingsToast.value = "Restore failed: ${it.localizedMessage}" }
        }
    }

    fun dismissStagedImport() { _stagedImport.value = null }

    // ---- Real OS Capability Probes (Permission Control Center) ----

    fun probeCapabilities(context: Context): List<CapabilityStatusItem> {
        val s = settings.value
        val hasMicPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasCamPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val hasContactsPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val hasPhonePerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val hasPhoneStatePerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val hasSmsPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val hasA11y = com.example.service.JarvisAccessibilityService.isEnabledInSettings(context)
        val hasOverlay = android.provider.Settings.canDrawOverlays(context)
        val hasNotifAccess = com.example.service.JarvisNotificationListenerService.isEnabledInSettings(context)
        val hasWriteSettings = android.provider.Settings.System.canWrite(context)
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        val hasCameraHw = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        val hasFlashHw = runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            cm?.cameraIdList?.any {
                cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } == true
        }.getOrDefault(false)
        val hasVoiceApi = providers.value.isNotEmpty() && !s.localOnly
        val activeProviders = providers.value

        return listOf(
            CapabilityStatusItem(
                title = "Accessibility Service (App Control)",
                detail = if (hasA11y) "Enabled — screen read, tap, type & WhatsApp automation ready" else "Not Granted — required for automated in-app typing & tapping",
                state = if (hasA11y) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "accessibility"
            ),
            CapabilityStatusItem(
                title = "Display Over Other Apps (Overlay HUD)",
                detail = if (hasOverlay) "Granted — floating mini-orb status HUD ready" else "Not Granted — needed for live automation overlay with STOP",
                state = if (hasOverlay) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "overlay"
            ),
            CapabilityStatusItem(
                title = "Notification Access",
                detail = if (hasNotifAccess) "Granted — can read/summarize active notifications on demand" else "Not Granted — enable to read incoming messages on request",
                state = if (hasNotifAccess) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "notifications"
            ),
            CapabilityStatusItem(
                title = "Contacts",
                detail = if (hasContactsPerm) "Granted — resolves contact names for calls & SMS" else "Not Granted — required for calling/messaging by name",
                state = if (hasContactsPerm) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "contacts"
            ),
            CapabilityStatusItem(
                title = "Phone, Call State & SMS",
                detail = when {
                    hasPhonePerm && hasPhoneStatePerm && hasSmsPerm -> "Granted — direct calls, AI call assistant & SMS ready"
                    hasPhonePerm && hasPhoneStatePerm -> "Calls & AI call assistant ready • SMS not granted"
                    hasPhonePerm -> "Phone granted • Grant Call State for AI Call Assistant"
                    hasSmsPerm -> "SMS granted • Phone not granted (falls back to Dialer)"
                    else -> "Not Granted — calls/SMS safely open system Dialer/Messages"
                },
                state = if (hasPhonePerm && hasPhoneStatePerm && hasSmsPerm) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "phone_sms"
            ),
            CapabilityStatusItem(
                title = "Modify System Settings",
                detail = if (hasWriteSettings) "Granted — direct brightness & display toggle control" else "Not Granted — required to adjust brightness directly",
                state = if (hasWriteSettings) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "write_settings"
            ),
            CapabilityStatusItem(
                title = "Battery Optimization Exemption",
                detail = if (ignoringBattery) "Unrestricted — background voice & automation stay reliable" else "Optimized — tap to keep JARVIS responsive in background",
                state = if (ignoringBattery) CapabilityState.READY else CapabilityState.PERMISSION_NEEDED,
                actionKey = "battery"
            ),
            CapabilityStatusItem(
                title = "Microphone & AI Voice API",
                detail = when {
                    !hasMicPerm -> "Tap Grant to allow 16kHz AudioRecord capture"
                    !hasVoiceApi -> "Mic granted — add an AI Provider API key for 100% AI Voice"
                    s.voiceModelVerified -> "Mic & Verified AI Voice model (${s.voiceLiveModelId}) ready"
                    else -> "Mic granted — run Auto-Verify in AI Providers"
                },
                state = when {
                    !hasMicPerm -> CapabilityState.PERMISSION_NEEDED
                    !hasVoiceApi -> CapabilityState.SETUP_REQUIRED
                    else -> CapabilityState.READY
                },
                actionKey = "mic"
            ),
            CapabilityStatusItem(
                title = "CameraX Live Vision",
                detail = if (!hasCameraHw) "No camera hardware on device" else if (hasCamPerm) "CameraX preview & OCR ready" else "Tap Grant when using Live Vision",
                state = when {
                    !hasCameraHw -> CapabilityState.UNSUPPORTED
                    hasCamPerm -> CapabilityState.READY
                    else -> CapabilityState.PERMISSION_NEEDED
                },
                actionKey = "camera"
            ),
            CapabilityStatusItem(
                title = "Hardware Flashlight",
                detail = if (hasFlashHw) "CameraManager torch hardware available" else "No camera flash hardware detected",
                state = if (hasFlashHw) CapabilityState.READY else CapabilityState.UNSUPPORTED
            ),
            CapabilityStatusItem(
                title = "AI Provider Routing",
                detail = when {
                    s.localOnly -> "Local Only mode active (external calls blocked)"
                    activeProviders.isEmpty() -> "Add your Direct or Custom API key in Settings"
                    else -> "${activeProviders.size} profile(s) encrypted in Keystore"
                },
                state = when {
                    s.localOnly -> CapabilityState.RESTRICTED
                    activeProviders.isEmpty() -> CapabilityState.SETUP_REQUIRED
                    else -> CapabilityState.READY
                },
                actionKey = "providers"
            ),
            CapabilityStatusItem(
                title = "SAF Backup Folder",
                detail = if (s.backupFolderUri.isNotBlank()) "Linked: ${s.backupFolderLabel}" else "Select folder in Settings → Folder Sync & Backup",
                state = if (s.backupFolderUri.isNotBlank()) CapabilityState.READY else CapabilityState.SETUP_REQUIRED,
                actionKey = "backup"
            )
        )
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "Document"

    companion object {
        /**
         * Direct API voice model resolution without requiring any pre-verification pass.
         */
        fun resolveDirectVoiceModel(protocol: String, currentVoiceModel: String): String {
            val clean = currentVoiceModel.trim()
            return when (protocol.lowercase()) {
                "gemini" -> if (com.example.core.SpeechSessionController.isLiveVoiceModel(clean)) {
                    com.example.core.AiProviderClient.normalizeModelIdStatic(clean, "gemini")
                } else {
                    com.example.core.voice.GeminiLiveWebSocketTransport.DEFAULT_GEMINI_LIVE_MODEL
                }
                "openai_compat" -> if (com.example.core.SpeechSessionController.isLiveVoiceModel(clean)) {
                    clean
                } else {
                    "gpt-4o-realtime-preview"
                }
                else -> clean
            }
        }

        /**
         * Sticky merge rule: never disconnect or clear an already-verified model when a check
         * fails due to HTTP 429, timeout, offline network, or when re-checking the same key/endpoint.
         * Only clears a slot when switching to a brand-new key/endpoint and receiving a definitive
         * non-transient failure.
         */
        fun mergeVerifyReportWithStickyState(
            current: JarvisSettings,
            report: com.example.core.AutoVerifyReport,
            sameKeyAndEndpoint: Boolean
        ): JarvisSettings {
            fun resolveSlot(
                slot: com.example.core.VerifiedSlotResult,
                curId: String,
                curVerified: Boolean,
                curFree: Boolean
            ): Triple<String, Boolean, Boolean> {
                if (slot.verified && slot.modelId.isNotBlank()) {
                    return Triple(slot.modelId, true, slot.isFree)
                }
                val preserveExisting = curVerified && curId.isNotBlank() &&
                    (sameKeyAndEndpoint || slot.rateLimited || slot.transientError || report.rateLimited || report.transientError)
                if (preserveExisting) {
                    return Triple(curId, true, curFree)
                }
                return if (!sameKeyAndEndpoint && !slot.rateLimited && !slot.transientError && !report.rateLimited && !report.transientError) {
                    Triple("", false, false)
                } else {
                    Triple(curId, curVerified, curFree)
                }
            }

            val (chatId, chatVer, chatFree) = resolveSlot(report.chat, current.chatModelId, current.chatModelVerified, current.chatModelFree)
            val (voiceId, voiceVer, voiceFree) = if (current.liveVoiceModelLocked && current.liveVoiceModelId.isNotBlank()) {
                // Locked native audio model MUST NEVER be overwritten or cleared by verification probes.
                Triple(current.liveVoiceModelId, true, current.voiceModelFree)
            } else {
                resolveSlot(report.voice, current.voiceLiveModelId, current.voiceModelVerified, current.voiceModelFree)
            }
            val (imgId, imgVer, imgFree) = resolveSlot(report.image, current.imageModelId, current.imageModelVerified, current.imageModelFree)
            val (vidId, vidVer, vidFree) = resolveSlot(report.video, current.videoModelId, current.videoModelVerified, current.videoModelFree)

            return current.copy(
                chatModelId = chatId,
                voiceLiveModelId = voiceId,
                liveVoiceModelId = if (current.liveVoiceModelLocked && current.liveVoiceModelId.isNotBlank()) current.liveVoiceModelId else voiceId,
                imageModelId = imgId,
                videoModelId = vidId,
                chatModelVerified = chatVer,
                voiceModelVerified = voiceVer,
                imageModelVerified = imgVer,
                videoModelVerified = vidVer,
                chatModelFree = chatFree,
                voiceModelFree = voiceFree,
                imageModelFree = imgFree,
                videoModelFree = vidFree,
                discoveredModelsCsv = if (report.discoveredModels.isNotEmpty()) {
                    report.discoveredModels.take(300).joinToString(",")
                } else current.discoveredModelsCsv,
                lastModelVerifyAt = System.currentTimeMillis()
            )
        }

        fun getProviderModelsFromCache(cacheJson: String, providerId: String): List<String> {
            if (cacheJson.isBlank() || providerId.isBlank()) return emptyList()
            return runCatching {
                val root = org.json.JSONObject(cacheJson)
                val arr = root.optJSONArray(providerId) ?: return@runCatching emptyList()
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
        }

        fun putProviderModelsInCache(cacheJson: String, providerId: String, models: List<String>): String {
            if (providerId.isBlank()) return cacheJson
            return runCatching {
                val root = if (cacheJson.isNotBlank()) org.json.JSONObject(cacheJson) else org.json.JSONObject()
                val arr = org.json.JSONArray()
                models.distinct().take(300).forEach { arr.put(it) }
                root.put(providerId, arr)
                root.toString()
            }.getOrDefault(cacheJson)
        }

        fun putProviderPricingInCache(pricingJson: String, providerId: String, freeMap: Map<String, Boolean>): String {
            if (providerId.isBlank() || freeMap.isEmpty()) return pricingJson
            return runCatching {
                val root = if (pricingJson.isNotBlank()) org.json.JSONObject(pricingJson) else org.json.JSONObject()
                freeMap.forEach { (modelId, isFree) ->
                    val clean = modelId.trim()
                    if (clean.isNotBlank()) {
                        root.put("$providerId::$clean", isFree)
                    }
                }
                root.toString()
            }.getOrDefault(pricingJson)
        }
    }
}
