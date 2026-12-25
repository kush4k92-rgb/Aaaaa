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
                val active = list.firstOrNull { it.isDefault } ?: list.firstOrNull()
                val key = active?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
                speechController.updateActiveVoiceConfig(
                    provider = active,
                    apiKey = key,
                    voiceModelId = s.voiceLiveModelId,
                    verified = s.voiceModelVerified
                )
            }
        }
    }

    fun clearToast() { _settingsToast.value = null }

    fun updateSettings(block: (JarvisSettings) -> JarvisSettings) {
        viewModelScope.launch(crashGuard) {
            settingsStore.update(block)
            val updated = settings.value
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
                allExisting.firstOrNull { it.tabType == tabType && it.vendor.equals(vendor, ignoreCase = true) }
            }
            val id = matchedExisting?.id ?: UUID.randomUUID().toString()
            val alias = matchedExisting?.keyAlias?.ifBlank { "provider_key_$id" } ?: "provider_key_$id"
            val hadKey = (matchedExisting?.hasApiKey == true) || vault.hasSecret(alias)
            var hasKey = hadKey
            val cleanTypedKey = apiKeyPlaintext.trim()
            if (cleanTypedKey.isNotBlank()) {
                hasKey = vault.storeSecret(alias, cleanTypedKey)
            }
            val makeProfileDefault = makeDefault || allExisting.isEmpty()
            if (makeProfileDefault) {
                dao.clearDefaultProvider()
            }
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
                isDefault = makeProfileDefault,
                keyAlias = alias,
                hasApiKey = hasKey,
                updatedAt = System.currentTimeMillis()
            )
            dao.upsertProvider(savedEntity)
            if (normalizedModel.isNotBlank()) {
                settingsStore.update { cur ->
                    cur.copy(chatModelId = normalizedModel, chatModelFree = effectiveFree)
                }
            }
            val effectiveKey = cleanTypedKey.ifBlank { vault.readSecret(alias).orEmpty() }
            speechController.updateActiveVoiceConfig(
                provider = savedEntity,
                apiKey = effectiveKey.ifBlank { null },
                voiceModelId = settings.value.voiceLiveModelId,
                verified = settings.value.voiceModelVerified
            )
            _settingsToast.value = if (matchedExisting != null) {
                "Updated \"${savedEntity.vendor}\". Verifying models..."
            } else {
                "Saved \"${savedEntity.vendor}\". Verifying models..."
            }
            runAutoVerify(
                providerId = id,
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = effectiveKey,
                fallbackChatModel = normalizedModel
            )
        }
    }

    fun reVerifyAllModels() {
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
                fallbackChatModel = settings.value.chatModelId.ifBlank { active.modelId }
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

        _isVerifyingModels.value = true
        _verifyProgress.value = "Discovering & verifying models..."
        return try {
            val report = aiClient.autoDiscoverAndVerifyModels(
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = effectiveKey,
                fallbackChatModel = normalizedModel,
                localOnly = settings.value.localOnly,
                onProgress = { msg -> _verifyProgress.value = msg }
            )
            persistVerifyReport(null, normalizedUrl, effectiveProtocol, effectiveKey, normalizedModel, report)
            _settingsToast.value = report.message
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
        fallbackChatModel: String
    ) {
        if (_isVerifyingModels.value) return
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val cleanFallback = aiClient.normalizeModelId(fallbackChatModel, effectiveProtocol)
        _isVerifyingModels.value = true
        _verifyProgress.value = "Discovering & verifying free models..."
        try {
            val report = aiClient.autoDiscoverAndVerifyModels(
                baseUrl = normalizedUrl,
                protocol = effectiveProtocol,
                apiKey = apiKey,
                fallbackChatModel = cleanFallback,
                localOnly = settings.value.localOnly,
                onProgress = { msg -> _verifyProgress.value = msg }
            )
            persistVerifyReport(providerId, normalizedUrl, effectiveProtocol, apiKey, cleanFallback, report)
            _settingsToast.value = report.message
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
        report: com.example.core.AutoVerifyReport
    ) {
        if (report.discoveredModels.isNotEmpty() || report.chat.verified || report.voice.verified || report.image.verified || report.video.verified) {
            settingsStore.update { cur ->
                cur.copy(
                    chatModelId = if (report.chat.verified) report.chat.modelId else "",
                    voiceLiveModelId = if (report.voice.verified) report.voice.modelId else "",
                    imageModelId = if (report.image.verified) report.image.modelId else "",
                    videoModelId = if (report.video.verified) report.video.modelId else "",
                    chatModelVerified = report.chat.verified,
                    voiceModelVerified = report.voice.verified,
                    imageModelVerified = report.image.verified,
                    videoModelVerified = report.video.verified,
                    chatModelFree = report.chat.verified && report.chat.isFree,
                    voiceModelFree = report.voice.verified && report.voice.isFree,
                    imageModelFree = report.image.verified && report.image.isFree,
                    videoModelFree = report.video.verified && report.video.isFree,
                    discoveredModelsCsv = if (report.discoveredModels.isNotEmpty()) {
                        report.discoveredModels.take(300).joinToString(",")
                    } else cur.discoveredModelsCsv,
                    lastModelVerifyAt = System.currentTimeMillis()
                )
            }
        }
        val updatedProviders = dao.getAllProvidersOnce()
        val existing = (providerId?.let { id -> updatedProviders.firstOrNull { it.id == id } })
            ?: updatedProviders.firstOrNull { it.baseUrl.trim().trimEnd('/') == normalizedUrl.trimEnd('/') }
            ?: updatedProviders.firstOrNull { it.isDefault }
            ?: updatedProviders.firstOrNull()
        if (existing != null && report.chat.verified && report.chat.modelId.isNotBlank()) {
            dao.upsertProvider(
                existing.copy(
                    protocol = effectiveProtocol,
                    baseUrl = normalizedUrl,
                    modelId = report.chat.modelId,
                    isFreeModel = report.chat.isFree,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        speechController.updateActiveVoiceConfig(
            provider = existing,
            apiKey = apiKey,
            voiceModelId = if (report.voice.verified) report.voice.modelId else "",
            verified = report.voice.verified
        )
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
        viewModelScope.launch(crashGuard) { dao.setDefaultProvider(id) }
    }

    fun deleteProvider(provider: ProviderProfileEntity) {
        viewModelScope.launch(crashGuard) {
            vault.removeSecret(provider.keyAlias)
            dao.deleteProvider(provider.id)
        }
    }

    fun disableLocalOnly() {
        viewModelScope.launch(crashGuard) {
            settingsStore.update { it.copy(localOnly = false) }
            _settingsToast.value = "Local Only disabled — external AI requests allowed."
        }
    }

    fun cancelModelDiscovery() = aiClient.cancelStaleDiscovery()

    private fun resolveEffectiveApiKey(baseUrl: String, typedKey: String?): String? {
        if (!typedKey.isNullOrBlank()) return typedKey.trim()
        val clean = baseUrl.trim().trimEnd('/')
        val match = providers.value.firstOrNull { it.baseUrl.trim().trimEnd('/') == clean && it.keyAlias.isNotBlank() }
            ?: providers.value.firstOrNull { it.isDefault && it.keyAlias.isNotBlank() }
        return match?.let { vault.readSecret(it.keyAlias) }
    }

    suspend fun discoverModels(baseUrl: String, protocol: String, apiKey: String?): ModelDiscoveryResult {
        val effectiveProtocol = aiClient.resolveProtocolForBaseUrl(baseUrl, protocol)
        val normalizedUrl = aiClient.normalizeBaseUrlForProtocol(baseUrl, effectiveProtocol)
        val effectiveKey = resolveEffectiveApiKey(normalizedUrl, apiKey)
        val res = aiClient.discoverModels(normalizedUrl, effectiveProtocol, effectiveKey, localOnly = settings.value.localOnly)
        if (res.ok && res.models.isNotEmpty() && !res.cancelledAsStale) {
            val classified = aiClient.classifyModels(res.models, effectiveProtocol, normalizedUrl)
            settingsStore.update { cur ->
                cur.copy(
                    discoveredModelsCsv = res.models.take(300).joinToString(","),
                    chatModelId = cur.chatModelId.ifBlank { classified.chatCandidates.firstOrNull().orEmpty() },
                    voiceLiveModelId = if (cur.voiceModelVerified) cur.voiceLiveModelId else classified.voiceCandidates.firstOrNull().orEmpty().ifBlank { cur.voiceLiveModelId },
                    imageModelId = if (cur.imageModelVerified) cur.imageModelId else classified.imageCandidates.firstOrNull().orEmpty().ifBlank { cur.imageModelId },
                    videoModelId = if (cur.videoModelVerified) cur.videoModelId else classified.videoCandidates.firstOrNull().orEmpty().ifBlank { cur.videoModelId }
                )
            }
        }
        return res
    }

    suspend fun testProviderConnection(baseUrl: String, protocol: String, modelId: String, apiKey: String?): Pair<Boolean, String> {
        val report = testAndVerifyProvider(baseUrl, protocol, modelId, apiKey)
        return report.ok to report.message
    }

    fun previewVoice(voice: VoiceOption) {
        val s = settings.value
        val activeProv = providers.value.firstOrNull { it.isDefault } ?: providers.value.firstOrNull()
        val effectiveProv = activeProv?.copy(modelId = s.voiceLiveModelId.ifBlank { activeProv.modelId })
        val key = activeProv?.let { if (it.keyAlias.isNotBlank()) vault.readSecret(it.keyAlias) else null }
        speechController.speak(
            text = "JARVIS 2.0 voice check. System ready.",
            voiceId = voice.id,
            rate = s.speechRate,
            activeProvider = effectiveProv,
            apiKey = key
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
}
