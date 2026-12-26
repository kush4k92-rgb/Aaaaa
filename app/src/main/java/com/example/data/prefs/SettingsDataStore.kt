package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.VoicePipelineMode
import com.example.core.voice.VoiceSlotType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.jarvisDataStore: DataStore<Preferences> by preferencesDataStore(name = "jarvis_settings")

enum class RouterMode(val label: String, val subtitle: String) {
    FAST("Fast", "Low-latency replies"),
    DEEP_THINKING("Deep Thinking", "Thorough reasoning"),
    AUTO("Auto Mode", "Smart task routing"),
    VIP("VIP Response", "Maximum precision");

    companion object {
        fun fromName(name: String): RouterMode = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

enum class ExecutionMode(val label: String, val stepDelayMs: Long) {
    SLOW("Slow", 1500L),
    FAST("Fast", 350L),
    BACKGROUND("Background", 550L);

    companion object {
        fun fromName(name: String): ExecutionMode = entries.firstOrNull { it.name == name } ?: FAST
    }
}

enum class SpeechLanguage(val label: String, val localeTag: String) {
    AUTO("Auto Detect", ""),
    HINDI("Hindi (हिंदी)", "hi-IN"),
    HINGLISH("Hinglish", "en-IN"),
    BHOJPURI("Bhojpuri (भोजपुरी)", "bho-IN"),
    ENGLISH("English", "en-US"),
    MARATHI("Marathi (मराठी)", "mr-IN"),
    BENGALI("Bengali (বাংলা)", "bn-IN"),
    TAMIL("Tamil (தமிழ்)", "ta-IN"),
    TELUGU("Telugu (తెలుగు)", "te-IN"),
    GUJARATI("Gujarati (ગુજરાતી)", "gu-IN"),
    PUNJABI("Punjabi (ਪੰਜਾਬੀ)", "pa-IN"),
    URDU("Urdu (اردو)", "ur-IN"),
    SPANISH("Spanish (Español)", "es-ES"),
    FRENCH("French (Français)", "fr-FR"),
    GERMAN("German (Deutsch)", "de-DE"),
    JAPANESE("Japanese (日本語)", "ja-JP"),
    ARABIC("Arabic (العربية)", "ar-SA");

    companion object {
        fun fromName(name: String): SpeechLanguage = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

data class JarvisSettings(
    // 1. Appearance
    val themeMode: String = "DARK",
    val accentPreset: String = "CYAN",
    val reactorStyle: String = "ARC_CORE",
    val animationEnabled: Boolean = true,
    val animationIntensity: Float = 0.85f,
    val reduceMotion: Boolean = false,
    val compactLayout: Boolean = false,
    val textScale: Float = 1.0f,

    // 2. Voice & Speech
    val voiceAssistantEnabled: Boolean = true,
    val autoSpeak: Boolean = true,
    val liveConversation: Boolean = false,
    val speechLanguage: String = "AUTO",
    val voiceGender: String = "FEMALE", // MALE or FEMALE
    val selectedVoiceId: String = "",
    val speechRate: Float = 1.0f,
    val speechPitch: Float = 1.0f,
    val responseTimeLimitSec: Int = 3,

    // 3. AI Providers / Router & Dedicated Model Capability Slots
    val routerMode: String = "AUTO",
    val freeModelsOnly: Boolean = false,
    val localOnly: Boolean = false,
    val chatModelId: String = "",
    val voiceLiveModelId: String = "gemini-2.5-flash-native-audio-latest",
    val liveVoiceModelId: String = "gemini-2.5-flash-native-audio-latest",
    val liveVoiceModelLocked: Boolean = false,
    val imageModelId: String = "imagen-3.0-generate-002",
    val videoModelId: String = "veo-2.0-generate-001",
    val chatModelVerified: Boolean = false,
    val voiceModelVerified: Boolean = false,
    val imageModelVerified: Boolean = false,
    val videoModelVerified: Boolean = false,
    val chatModelFree: Boolean = false,
    val voiceModelFree: Boolean = false,
    val imageModelFree: Boolean = false,
    val videoModelFree: Boolean = false,
    val discoveredModelsCsv: String = "",
    val providerModelsCacheJson: String = "",
    val lastModelVerifyAt: Long = 0L,
    val autoRoutingEnabled: Boolean = true,
    val pinnedModelsByCapabilityJson: String = "{}",
    val verifiedModelsByCapabilityJson: String = "{}",
    val voiceIdByProviderJson: String = "{}",
    val freePricingCacheJson: String = "{}",

    // 3b. Route A: 4 Independently Selectable & Permanently Locked Voice/Brain Slots
    val voicePipelineMode: String = VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH.name,
    val liveVoiceSlot: LockedModelSlot = LockedModelSlot(),
    val sttSlot: LockedModelSlot = LockedModelSlot(),
    val aiBrainSlot: LockedModelSlot = LockedModelSlot(),
    val ttsSlot: LockedModelSlot = LockedModelSlot(),
    val slotHealthJson: String = "{}",

    // 4. Intelligence & Mind
    val customInstructions: String = "",

    // 5. Vision & Attachments
    val ocrEnabled: Boolean = true,
    val stableObjectChips: Boolean = true,
    val autoAttachVoiceContext: Boolean = true,
    val attachmentRetentionDays: Int = 30,

    // 6. Automation & Overlay
    val autoSendMessages: Boolean = false,
    val floatingOverlayEnabled: Boolean = false,
    val executionMode: String = "FAST",

    // 7. Folder Sync & Backup
    val autoBackupEnabled: Boolean = false,
    val backupFolderUri: String = "",
    val backupFolderLabel: String = "",
    val lastBackupAt: Long = 0L,

    // Profile
    val userDisplayName: String = "Operator",
    val activeThreadId: String = "default_thread"
) {
    val localOnlyMode: Boolean get() = localOnly

    fun safeNetworkTimeoutMs(isLongStory: Boolean = false): Long {
        val clamped = responseTimeLimitSec.coerceIn(1, 15)
        return if (isLongStory) maxOf(clamped * 1000L, 45_000L) else maxOf(clamped, 6) * 1000L
    }

    fun responseSpeedBadge(): String {
        val sec = responseTimeLimitSec.coerceIn(1, 15)
        return when (sec) {
            in 1..2 -> "${sec}s • Instant"
            in 3..5 -> "${sec}s • Fast"
            in 6..10 -> "${sec}s • Balanced"
            else -> "${sec}s • Detailed"
        }
    }

    fun slotFor(type: VoiceSlotType): LockedModelSlot = when (type) {
        VoiceSlotType.LIVE_VOICE -> liveVoiceSlot
        VoiceSlotType.STT -> sttSlot
        VoiceSlotType.AI_BRAIN -> aiBrainSlot
        VoiceSlotType.TTS -> ttsSlot
    }

    fun withLockedSlot(type: VoiceSlotType, slot: LockedModelSlot): JarvisSettings = when (type) {
        VoiceSlotType.LIVE_VOICE -> copy(
            liveVoiceSlot = slot,
            liveVoiceModelId = slot.modelId.ifBlank { liveVoiceModelId },
            voiceLiveModelId = slot.modelId.ifBlank { voiceLiveModelId },
            liveVoiceModelLocked = slot.isConfigured
        )
        VoiceSlotType.STT -> copy(sttSlot = slot)
        VoiceSlotType.AI_BRAIN -> copy(
            aiBrainSlot = slot,
            chatModelId = slot.modelId.ifBlank { chatModelId }
        )
        VoiceSlotType.TTS -> copy(ttsSlot = slot)
    }

    fun voiceIdForProvider(providerId: String): String {
        if (providerId.isBlank()) return selectedVoiceId
        return runCatching {
            org.json.JSONObject(voiceIdByProviderJson).optString(providerId, "")
        }.getOrDefault("").ifBlank { selectedVoiceId }
    }

    fun withVoiceIdForProvider(providerId: String, voiceId: String): JarvisSettings {
        if (providerId.isBlank()) return copy(selectedVoiceId = voiceId)
        val obj = runCatching { org.json.JSONObject(voiceIdByProviderJson) }.getOrElse { org.json.JSONObject() }
        if (voiceId.isBlank()) obj.remove(providerId) else obj.put(providerId, voiceId.trim())
        return copy(voiceIdByProviderJson = obj.toString())
    }

    fun verifiedModelsFor(providerId: String, capabilityName: String): List<String> {
        val obj = runCatching { org.json.JSONObject(verifiedModelsByCapabilityJson) }.getOrElse { org.json.JSONObject() }
        val key = "$providerId::$capabilityName"
        val raw = obj.optString(key, "")
        return raw.split(',').map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    fun withVerifiedModel(providerId: String, capabilityName: String, modelId: String): JarvisSettings {
        if (providerId.isBlank() || modelId.isBlank()) return this
        val obj = runCatching { org.json.JSONObject(verifiedModelsByCapabilityJson) }.getOrElse { org.json.JSONObject() }
        val key = "$providerId::$capabilityName"
        val existing = obj.optString(key, "")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toMutableList()
        existing.remove(modelId.trim())
        existing.add(0, modelId.trim())
        obj.put(key, existing.take(20).joinToString(","))
        return copy(verifiedModelsByCapabilityJson = obj.toString())
    }

    fun pinnedModelForCapability(providerId: String, capabilityName: String): String {
        val obj = runCatching { org.json.JSONObject(pinnedModelsByCapabilityJson) }.getOrElse { org.json.JSONObject() }
        return obj.optString("$providerId::$capabilityName", "").trim()
    }

    fun withPinnedModelForCapability(providerId: String, capabilityName: String, modelId: String): JarvisSettings {
        if (providerId.isBlank()) return this
        val obj = runCatching { org.json.JSONObject(pinnedModelsByCapabilityJson) }.getOrElse { org.json.JSONObject() }
        val key = "$providerId::$capabilityName"
        if (modelId.isBlank()) obj.remove(key) else obj.put(key, modelId.trim())
        return copy(pinnedModelsByCapabilityJson = obj.toString())
    }

    fun cachedFreeStatus(providerId: String, modelId: String): Boolean? {
        if (providerId.isBlank() || modelId.isBlank()) return null
        val obj = runCatching { org.json.JSONObject(freePricingCacheJson) }.getOrElse { org.json.JSONObject() }
        val key = "$providerId::${modelId.trim()}"
        return if (obj.has(key)) obj.optBoolean(key) else null
    }

    fun slotHealthMap(): Map<VoiceSlotType, com.example.core.voice.SlotHealthState> {
        if (slotHealthJson.isBlank() || slotHealthJson == "{}") return emptyMap()
        return runCatching {
            val root = org.json.JSONObject(slotHealthJson)
            buildMap {
                VoiceSlotType.entries.forEach { type ->
                    val obj = root.optJSONObject(type.name) ?: return@forEach
                    val status = com.example.core.voice.SlotVerificationStatus.fromName(obj.optString("status"))
                    put(
                        type,
                        com.example.core.voice.SlotHealthState(
                            status = status,
                            detail = obj.optString("detail", ""),
                            lastCheckedAtMs = obj.optLong("checkedAt", 0L),
                            verifiedConfigHash = obj.optString("verifiedHash", "")
                        )
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun withSlotHealth(
        slotType: VoiceSlotType,
        health: com.example.core.voice.SlotHealthState
    ): JarvisSettings {
        val root = runCatching { org.json.JSONObject(slotHealthJson) }.getOrElse { org.json.JSONObject() }
        root.put(
            slotType.name,
            org.json.JSONObject()
                .put("status", health.status.name)
                .put("detail", health.detail)
                .put("checkedAt", health.lastCheckedAtMs)
                .put("verifiedHash", health.verifiedConfigHash)
        )
        return copy(slotHealthJson = root.toString())
    }
}

class SettingsDataStore(private val context: Context) {
    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ACCENT_PRESET = stringPreferencesKey("accent_preset")
        val REACTOR_STYLE = stringPreferencesKey("reactor_style")
        val ANIMATION_ENABLED = booleanPreferencesKey("animation_enabled")
        val ANIMATION_INTENSITY = floatPreferencesKey("animation_intensity")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val COMPACT_LAYOUT = booleanPreferencesKey("compact_layout")
        val TEXT_SCALE = floatPreferencesKey("text_scale")

        val VOICE_ASSISTANT_ENABLED = booleanPreferencesKey("voice_assistant_enabled")
        val AUTO_SPEAK = booleanPreferencesKey("auto_speak")
        val LIVE_CONVERSATION = booleanPreferencesKey("live_conversation")
        val SPEECH_LANGUAGE = stringPreferencesKey("speech_language")
        val VOICE_GENDER = stringPreferencesKey("voice_gender")
        val SELECTED_VOICE_ID = stringPreferencesKey("selected_voice_id")
        val SPEECH_RATE = floatPreferencesKey("speech_rate")
        val SPEECH_PITCH = floatPreferencesKey("speech_pitch")
        val RESPONSE_TIME_LIMIT_SEC = intPreferencesKey("response_time_limit_sec")

        val ROUTER_MODE = stringPreferencesKey("router_mode")
        val FREE_MODELS_ONLY = booleanPreferencesKey("free_models_only")
        val LOCAL_ONLY = booleanPreferencesKey("local_only")
        val CHAT_MODEL_ID = stringPreferencesKey("chat_model_id")
        val VOICE_LIVE_MODEL_ID = stringPreferencesKey("voice_live_model_id")
        val LIVE_VOICE_MODEL_ID = stringPreferencesKey("live_voice_model_id_locked")
        val LIVE_VOICE_MODEL_LOCKED = booleanPreferencesKey("live_voice_model_locked")
        val IMAGE_MODEL_ID = stringPreferencesKey("image_model_id")
        val VIDEO_MODEL_ID = stringPreferencesKey("video_model_id")
        val CHAT_MODEL_VERIFIED = booleanPreferencesKey("chat_model_verified")
        val VOICE_MODEL_VERIFIED = booleanPreferencesKey("voice_model_verified")
        val IMAGE_MODEL_VERIFIED = booleanPreferencesKey("image_model_verified")
        val VIDEO_MODEL_VERIFIED = booleanPreferencesKey("video_model_verified")
        val CHAT_MODEL_FREE = booleanPreferencesKey("chat_model_free")
        val VOICE_MODEL_FREE = booleanPreferencesKey("voice_model_free")
        val IMAGE_MODEL_FREE = booleanPreferencesKey("image_model_free")
        val VIDEO_MODEL_FREE = booleanPreferencesKey("video_model_free")
        val DISCOVERED_MODELS_CSV = stringPreferencesKey("discovered_models_csv")
        val PROVIDER_MODELS_CACHE_JSON = stringPreferencesKey("provider_models_cache_json")
        val LAST_MODEL_VERIFY_AT = longPreferencesKey("last_model_verify_at")
        val AUTO_ROUTING_ENABLED = booleanPreferencesKey("auto_routing_enabled")
        val PINNED_MODELS_BY_CAPABILITY_JSON = stringPreferencesKey("pinned_models_by_capability_json")
        val VERIFIED_MODELS_BY_CAPABILITY_JSON = stringPreferencesKey("verified_models_by_capability_json")
        val VOICE_ID_BY_PROVIDER_JSON = stringPreferencesKey("voice_id_by_provider_json")
        val FREE_PRICING_CACHE_JSON = stringPreferencesKey("free_pricing_cache_json")
        val VOICE_PIPELINE_MODE = stringPreferencesKey("voice_pipeline_mode")
        val SLOT_LIVE_VOICE_PROVIDER_ID = stringPreferencesKey("slot_live_voice_provider_id")
        val SLOT_LIVE_VOICE_MODEL_ID = stringPreferencesKey("slot_live_voice_model_id")
        val SLOT_STT_PROVIDER_ID = stringPreferencesKey("slot_stt_provider_id")
        val SLOT_STT_MODEL_ID = stringPreferencesKey("slot_stt_model_id")
        val SLOT_AI_BRAIN_PROVIDER_ID = stringPreferencesKey("slot_ai_brain_provider_id")
        val SLOT_AI_BRAIN_MODEL_ID = stringPreferencesKey("slot_ai_brain_model_id")
        val SLOT_TTS_PROVIDER_ID = stringPreferencesKey("slot_tts_provider_id")
        val SLOT_TTS_MODEL_ID = stringPreferencesKey("slot_tts_model_id")
        val SLOT_LIVE_VOICE_VOICE_ID = stringPreferencesKey("slot_live_voice_voice_id")
        val SLOT_TTS_VOICE_ID = stringPreferencesKey("slot_tts_voice_id")
        val SLOT_STT_STREAMING_CAPABLE = booleanPreferencesKey("slot_stt_streaming_capable")
        val SLOT_LIVE_VOICE_FORMAT = stringPreferencesKey("slot_live_voice_format")
        val SLOT_LIVE_VOICE_RATE = intPreferencesKey("slot_live_voice_rate")
        val SLOT_LIVE_VOICE_HASH = stringPreferencesKey("slot_live_voice_hash")
        val SLOT_STT_FORMAT = stringPreferencesKey("slot_stt_format")
        val SLOT_STT_RATE = intPreferencesKey("slot_stt_rate")
        val SLOT_STT_HASH = stringPreferencesKey("slot_stt_hash")
        val SLOT_AI_BRAIN_HASH = stringPreferencesKey("slot_ai_brain_hash")
        val SLOT_TTS_FORMAT = stringPreferencesKey("slot_tts_format")
        val SLOT_TTS_RATE = intPreferencesKey("slot_tts_rate")
        val SLOT_TTS_HASH = stringPreferencesKey("slot_tts_hash")
        val SLOT_HEALTH_JSON = stringPreferencesKey("slot_health_json")
        val CUSTOM_INSTRUCTIONS = stringPreferencesKey("custom_instructions")

        val OCR_ENABLED = booleanPreferencesKey("ocr_enabled")
        val STABLE_OBJECT_CHIPS = booleanPreferencesKey("stable_object_chips")
        val AUTO_ATTACH_VOICE_CONTEXT = booleanPreferencesKey("auto_attach_voice_context")
        val ATTACHMENT_RETENTION_DAYS = intPreferencesKey("attachment_retention_days")

        val AUTO_SEND_MESSAGES = booleanPreferencesKey("auto_send_messages")
        val FLOATING_OVERLAY_ENABLED = booleanPreferencesKey("floating_overlay_enabled")
        val EXECUTION_MODE = stringPreferencesKey("execution_mode")

        val AUTO_BACKUP_ENABLED = booleanPreferencesKey("auto_backup_enabled")
        val BACKUP_FOLDER_URI = stringPreferencesKey("backup_folder_uri")
        val BACKUP_FOLDER_LABEL = stringPreferencesKey("backup_folder_label")
        val LAST_BACKUP_AT = longPreferencesKey("last_backup_at")

        val USER_DISPLAY_NAME = stringPreferencesKey("user_display_name")
        val ACTIVE_THREAD_ID = stringPreferencesKey("active_thread_id")
    }

    private fun readSettings(p: Preferences) = JarvisSettings(
        themeMode = p[Keys.THEME_MODE] ?: "DARK",
        accentPreset = p[Keys.ACCENT_PRESET] ?: "CYAN",
        reactorStyle = p[Keys.REACTOR_STYLE] ?: "ARC_CORE",
        animationEnabled = p[Keys.ANIMATION_ENABLED] ?: true,
        animationIntensity = p[Keys.ANIMATION_INTENSITY] ?: 0.85f,
        reduceMotion = p[Keys.REDUCE_MOTION] ?: false,
        compactLayout = p[Keys.COMPACT_LAYOUT] ?: false,
        textScale = p[Keys.TEXT_SCALE] ?: 1.0f,
        voiceAssistantEnabled = p[Keys.VOICE_ASSISTANT_ENABLED] ?: true,
        autoSpeak = p[Keys.AUTO_SPEAK] ?: true,
        liveConversation = p[Keys.LIVE_CONVERSATION] ?: false,
        speechLanguage = p[Keys.SPEECH_LANGUAGE] ?: "AUTO",
        voiceGender = p[Keys.VOICE_GENDER] ?: "FEMALE",
        selectedVoiceId = p[Keys.SELECTED_VOICE_ID] ?: "",
        speechRate = p[Keys.SPEECH_RATE] ?: 1.0f,
        speechPitch = p[Keys.SPEECH_PITCH] ?: 1.0f,
        responseTimeLimitSec = (p[Keys.RESPONSE_TIME_LIMIT_SEC] ?: 3).coerceIn(1, 15),
        routerMode = p[Keys.ROUTER_MODE] ?: "AUTO",
        freeModelsOnly = p[Keys.FREE_MODELS_ONLY] ?: false,
        localOnly = p[Keys.LOCAL_ONLY] ?: false,
        chatModelId = p[Keys.CHAT_MODEL_ID] ?: "",
        voiceLiveModelId = p[Keys.VOICE_LIVE_MODEL_ID] ?: "gemini-2.5-flash-native-audio-latest",
        liveVoiceModelId = p[Keys.LIVE_VOICE_MODEL_ID] ?: p[Keys.VOICE_LIVE_MODEL_ID] ?: "gemini-2.5-flash-native-audio-latest",
        liveVoiceModelLocked = p[Keys.LIVE_VOICE_MODEL_LOCKED] ?: false,
        imageModelId = p[Keys.IMAGE_MODEL_ID] ?: "imagen-3.0-generate-002",
        videoModelId = p[Keys.VIDEO_MODEL_ID] ?: "veo-2.0-generate-001",
        chatModelVerified = p[Keys.CHAT_MODEL_VERIFIED] ?: false,
        voiceModelVerified = p[Keys.VOICE_MODEL_VERIFIED] ?: false,
        imageModelVerified = p[Keys.IMAGE_MODEL_VERIFIED] ?: false,
        videoModelVerified = p[Keys.VIDEO_MODEL_VERIFIED] ?: false,
        chatModelFree = p[Keys.CHAT_MODEL_FREE] ?: false,
        voiceModelFree = p[Keys.VOICE_MODEL_FREE] ?: false,
        imageModelFree = p[Keys.IMAGE_MODEL_FREE] ?: false,
        videoModelFree = p[Keys.VIDEO_MODEL_FREE] ?: false,
        discoveredModelsCsv = p[Keys.DISCOVERED_MODELS_CSV] ?: "",
        providerModelsCacheJson = p[Keys.PROVIDER_MODELS_CACHE_JSON] ?: "",
        lastModelVerifyAt = p[Keys.LAST_MODEL_VERIFY_AT] ?: 0L,
        autoRoutingEnabled = p[Keys.AUTO_ROUTING_ENABLED] ?: true,
        pinnedModelsByCapabilityJson = p[Keys.PINNED_MODELS_BY_CAPABILITY_JSON] ?: "{}",
        verifiedModelsByCapabilityJson = p[Keys.VERIFIED_MODELS_BY_CAPABILITY_JSON] ?: "{}",
        voiceIdByProviderJson = p[Keys.VOICE_ID_BY_PROVIDER_JSON] ?: "{}",
        freePricingCacheJson = p[Keys.FREE_PRICING_CACHE_JSON] ?: "{}",
        voicePipelineMode = p[Keys.VOICE_PIPELINE_MODE] ?: VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH.name,
        liveVoiceSlot = LockedModelSlot(
            providerId = p[Keys.SLOT_LIVE_VOICE_PROVIDER_ID] ?: "",
            modelId = p[Keys.SLOT_LIVE_VOICE_MODEL_ID] ?: p[Keys.LIVE_VOICE_MODEL_ID] ?: "",
            voiceId = p[Keys.SLOT_LIVE_VOICE_VOICE_ID] ?: "",
            audioFormat = p[Keys.SLOT_LIVE_VOICE_FORMAT] ?: "",
            sampleRate = p[Keys.SLOT_LIVE_VOICE_RATE] ?: 0,
            configHash = p[Keys.SLOT_LIVE_VOICE_HASH] ?: ""
        ),
        sttSlot = LockedModelSlot(
            providerId = p[Keys.SLOT_STT_PROVIDER_ID] ?: "",
            modelId = p[Keys.SLOT_STT_MODEL_ID] ?: "",
            isStreamingCapable = p[Keys.SLOT_STT_STREAMING_CAPABLE] ?: false,
            audioFormat = p[Keys.SLOT_STT_FORMAT] ?: "",
            sampleRate = p[Keys.SLOT_STT_RATE] ?: 0,
            configHash = p[Keys.SLOT_STT_HASH] ?: ""
        ),
        aiBrainSlot = LockedModelSlot(
            providerId = p[Keys.SLOT_AI_BRAIN_PROVIDER_ID] ?: "",
            modelId = p[Keys.SLOT_AI_BRAIN_MODEL_ID] ?: p[Keys.CHAT_MODEL_ID] ?: "",
            configHash = p[Keys.SLOT_AI_BRAIN_HASH] ?: ""
        ),
        ttsSlot = LockedModelSlot(
            providerId = p[Keys.SLOT_TTS_PROVIDER_ID] ?: "",
            modelId = p[Keys.SLOT_TTS_MODEL_ID] ?: "",
            voiceId = p[Keys.SLOT_TTS_VOICE_ID] ?: "",
            audioFormat = p[Keys.SLOT_TTS_FORMAT] ?: "",
            sampleRate = p[Keys.SLOT_TTS_RATE] ?: 0,
            configHash = p[Keys.SLOT_TTS_HASH] ?: ""
        ),
        slotHealthJson = p[Keys.SLOT_HEALTH_JSON] ?: "{}",
        customInstructions = p[Keys.CUSTOM_INSTRUCTIONS] ?: "",
        ocrEnabled = p[Keys.OCR_ENABLED] ?: true,
        stableObjectChips = p[Keys.STABLE_OBJECT_CHIPS] ?: true,
        autoAttachVoiceContext = p[Keys.AUTO_ATTACH_VOICE_CONTEXT] ?: true,
        attachmentRetentionDays = p[Keys.ATTACHMENT_RETENTION_DAYS] ?: 30,
        autoSendMessages = p[Keys.AUTO_SEND_MESSAGES] ?: false,
        floatingOverlayEnabled = p[Keys.FLOATING_OVERLAY_ENABLED] ?: false,
        executionMode = p[Keys.EXECUTION_MODE] ?: "FAST",
        autoBackupEnabled = p[Keys.AUTO_BACKUP_ENABLED] ?: false,
        backupFolderUri = p[Keys.BACKUP_FOLDER_URI] ?: "",
        backupFolderLabel = p[Keys.BACKUP_FOLDER_LABEL] ?: "",
        lastBackupAt = p[Keys.LAST_BACKUP_AT] ?: 0L,
        userDisplayName = p[Keys.USER_DISPLAY_NAME] ?: "Operator",
        activeThreadId = p[Keys.ACTIVE_THREAD_ID] ?: "default_thread"
    )

    val settingsFlow: Flow<JarvisSettings> = context.jarvisDataStore.data.map { readSettings(it) }

    suspend fun update(block: (JarvisSettings) -> JarvisSettings) {
        context.jarvisDataStore.edit { p ->
            val updated = block(readSettings(p))
            p[Keys.THEME_MODE] = updated.themeMode
            p[Keys.ACCENT_PRESET] = updated.accentPreset
            p[Keys.REACTOR_STYLE] = updated.reactorStyle
            p[Keys.ANIMATION_ENABLED] = updated.animationEnabled
            p[Keys.ANIMATION_INTENSITY] = updated.animationIntensity
            p[Keys.REDUCE_MOTION] = updated.reduceMotion
            p[Keys.COMPACT_LAYOUT] = updated.compactLayout
            p[Keys.TEXT_SCALE] = updated.textScale
            p[Keys.VOICE_ASSISTANT_ENABLED] = updated.voiceAssistantEnabled
            p[Keys.AUTO_SPEAK] = updated.autoSpeak
            p[Keys.LIVE_CONVERSATION] = updated.liveConversation
            p[Keys.SPEECH_LANGUAGE] = updated.speechLanguage
            p[Keys.VOICE_GENDER] = updated.voiceGender
            p[Keys.SELECTED_VOICE_ID] = updated.selectedVoiceId
            p[Keys.SPEECH_RATE] = updated.speechRate
            p[Keys.SPEECH_PITCH] = updated.speechPitch
            p[Keys.RESPONSE_TIME_LIMIT_SEC] = updated.responseTimeLimitSec.coerceIn(1, 15)
            p[Keys.ROUTER_MODE] = updated.routerMode
            p[Keys.FREE_MODELS_ONLY] = updated.freeModelsOnly
            p[Keys.LOCAL_ONLY] = updated.localOnly
            p[Keys.CHAT_MODEL_ID] = updated.chatModelId
            p[Keys.VOICE_LIVE_MODEL_ID] = updated.voiceLiveModelId
            p[Keys.LIVE_VOICE_MODEL_ID] = updated.liveVoiceModelId
            p[Keys.LIVE_VOICE_MODEL_LOCKED] = updated.liveVoiceModelLocked
            p[Keys.IMAGE_MODEL_ID] = updated.imageModelId
            p[Keys.VIDEO_MODEL_ID] = updated.videoModelId
            p[Keys.CHAT_MODEL_VERIFIED] = updated.chatModelVerified
            p[Keys.VOICE_MODEL_VERIFIED] = updated.voiceModelVerified
            p[Keys.IMAGE_MODEL_VERIFIED] = updated.imageModelVerified
            p[Keys.VIDEO_MODEL_VERIFIED] = updated.videoModelVerified
            p[Keys.CHAT_MODEL_FREE] = updated.chatModelFree
            p[Keys.VOICE_MODEL_FREE] = updated.voiceModelFree
            p[Keys.IMAGE_MODEL_FREE] = updated.imageModelFree
            p[Keys.VIDEO_MODEL_FREE] = updated.videoModelFree
            p[Keys.DISCOVERED_MODELS_CSV] = updated.discoveredModelsCsv
            p[Keys.PROVIDER_MODELS_CACHE_JSON] = updated.providerModelsCacheJson
            p[Keys.LAST_MODEL_VERIFY_AT] = updated.lastModelVerifyAt
            p[Keys.AUTO_ROUTING_ENABLED] = updated.autoRoutingEnabled
            p[Keys.PINNED_MODELS_BY_CAPABILITY_JSON] = updated.pinnedModelsByCapabilityJson
            p[Keys.VERIFIED_MODELS_BY_CAPABILITY_JSON] = updated.verifiedModelsByCapabilityJson
            p[Keys.VOICE_ID_BY_PROVIDER_JSON] = updated.voiceIdByProviderJson
            p[Keys.FREE_PRICING_CACHE_JSON] = updated.freePricingCacheJson
            p[Keys.VOICE_PIPELINE_MODE] = updated.voicePipelineMode
            p[Keys.SLOT_LIVE_VOICE_PROVIDER_ID] = updated.liveVoiceSlot.providerId
            p[Keys.SLOT_LIVE_VOICE_MODEL_ID] = updated.liveVoiceSlot.modelId
            p[Keys.SLOT_LIVE_VOICE_VOICE_ID] = updated.liveVoiceSlot.voiceId
            p[Keys.SLOT_LIVE_VOICE_FORMAT] = updated.liveVoiceSlot.audioFormat
            p[Keys.SLOT_LIVE_VOICE_RATE] = updated.liveVoiceSlot.sampleRate
            p[Keys.SLOT_LIVE_VOICE_HASH] = updated.liveVoiceSlot.configHash
            p[Keys.SLOT_STT_PROVIDER_ID] = updated.sttSlot.providerId
            p[Keys.SLOT_STT_MODEL_ID] = updated.sttSlot.modelId
            p[Keys.SLOT_STT_STREAMING_CAPABLE] = updated.sttSlot.isStreamingCapable
            p[Keys.SLOT_STT_FORMAT] = updated.sttSlot.audioFormat
            p[Keys.SLOT_STT_RATE] = updated.sttSlot.sampleRate
            p[Keys.SLOT_STT_HASH] = updated.sttSlot.configHash
            p[Keys.SLOT_AI_BRAIN_PROVIDER_ID] = updated.aiBrainSlot.providerId
            p[Keys.SLOT_AI_BRAIN_MODEL_ID] = updated.aiBrainSlot.modelId
            p[Keys.SLOT_AI_BRAIN_HASH] = updated.aiBrainSlot.configHash
            p[Keys.SLOT_TTS_PROVIDER_ID] = updated.ttsSlot.providerId
            p[Keys.SLOT_TTS_MODEL_ID] = updated.ttsSlot.modelId
            p[Keys.SLOT_TTS_VOICE_ID] = updated.ttsSlot.voiceId
            p[Keys.SLOT_TTS_FORMAT] = updated.ttsSlot.audioFormat
            p[Keys.SLOT_TTS_RATE] = updated.ttsSlot.sampleRate
            p[Keys.SLOT_TTS_HASH] = updated.ttsSlot.configHash
            p[Keys.SLOT_HEALTH_JSON] = updated.slotHealthJson
            p[Keys.CUSTOM_INSTRUCTIONS] = updated.customInstructions
            p[Keys.OCR_ENABLED] = updated.ocrEnabled
            p[Keys.STABLE_OBJECT_CHIPS] = updated.stableObjectChips
            p[Keys.AUTO_ATTACH_VOICE_CONTEXT] = updated.autoAttachVoiceContext
            p[Keys.ATTACHMENT_RETENTION_DAYS] = updated.attachmentRetentionDays
            p[Keys.AUTO_SEND_MESSAGES] = updated.autoSendMessages
            p[Keys.FLOATING_OVERLAY_ENABLED] = updated.floatingOverlayEnabled
            p[Keys.EXECUTION_MODE] = updated.executionMode
            p[Keys.AUTO_BACKUP_ENABLED] = updated.autoBackupEnabled
            p[Keys.BACKUP_FOLDER_URI] = updated.backupFolderUri
            p[Keys.BACKUP_FOLDER_LABEL] = updated.backupFolderLabel
            p[Keys.LAST_BACKUP_AT] = updated.lastBackupAt
            p[Keys.USER_DISPLAY_NAME] = updated.userDisplayName
            p[Keys.ACTIVE_THREAD_ID] = updated.activeThreadId
        }
    }

    suspend fun resetAppearance() = update {
        it.copy(
            themeMode = "DARK",
            accentPreset = "CYAN",
            reactorStyle = "ARC_CORE",
            animationEnabled = true,
            animationIntensity = 0.85f,
            reduceMotion = false,
            compactLayout = false,
            textScale = 1.0f
        )
    }

    suspend fun resetVoice() = update {
        it.copy(
            voiceAssistantEnabled = true,
            autoSpeak = true,
            liveConversation = false,
            speechLanguage = "AUTO",
            voiceGender = "FEMALE",
            selectedVoiceId = "",
            speechRate = 1.0f,
            speechPitch = 1.0f,
            responseTimeLimitSec = 3
        )
    }

    suspend fun resetRouting() = update {
        it.copy(
            routerMode = "AUTO",
            freeModelsOnly = false,
            localOnly = false
        )
    }

    companion object {
        /**
         * Non-destructive upgrade migration: fills blank slot bindings from legacy saved
         * provider/model settings so existing users keep working without losing keys or
         * ever overwriting an already-locked slot.
         */
        fun migrateLegacySlotsIfBlank(
            current: JarvisSettings,
            defaultProviderId: String,
            defaultProviderProtocol: String,
            defaultProviderModelId: String
        ): JarvisSettings {
            if (defaultProviderId.isBlank()) return current
            val isGemini = defaultProviderProtocol.equals("gemini", ignoreCase = true)
            val newLive = if (current.liveVoiceSlot.isConfigured) {
                current.liveVoiceSlot
            } else {
                val legacyLiveModel = current.liveVoiceSlot.modelId
                    .ifBlank { current.liveVoiceModelId }
                    .ifBlank { if (isGemini) "gemini-2.5-flash-native-audio-latest" else "" }
                if (legacyLiveModel.isNotBlank()) LockedModelSlot(defaultProviderId, legacyLiveModel) else current.liveVoiceSlot
            }
            val newBrain = if (current.aiBrainSlot.isConfigured) {
                current.aiBrainSlot
            } else {
                val legacyBrainModel = current.aiBrainSlot.modelId
                    .ifBlank { current.chatModelId }
                    .ifBlank { defaultProviderModelId }
                if (legacyBrainModel.isNotBlank()) LockedModelSlot(defaultProviderId, legacyBrainModel) else current.aiBrainSlot
            }
            val newStt = if (current.sttSlot.isConfigured) {
                current.sttSlot
            } else {
                current.sttSlot
            }
            val newTts = if (current.ttsSlot.isConfigured) {
                current.ttsSlot
            } else {
                current.ttsSlot
            }
            return current.copy(
                liveVoiceSlot = newLive,
                aiBrainSlot = newBrain,
                sttSlot = newStt,
                ttsSlot = newTts
            )
        }

        /**
         * Auto-migrates legacy saved voice IDs when Gemini is the active provider so Live WebSocket
         * setup never fails with Error 1007:
         * - Onyx -> Charon
         * - Echo -> Puck
         * - Alloy / Nova / Shimmer -> Kore
         * Preserves valid core Gemini Live voices untouched.
         */
        fun migrateLegacyGeminiVoiceIfNeeded(
            current: JarvisSettings,
            activeProviderId: String,
            activeProviderProtocol: String
        ): JarvisSettings {
            if (!activeProviderProtocol.equals("gemini", ignoreCase = true)) return current
            var next = current
            val rawSelected = current.selectedVoiceId.trim()
            if (rawSelected.isNotEmpty()) {
                val migratedSelected = com.example.core.voice.GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(rawSelected)
                if (!migratedSelected.equals(rawSelected, ignoreCase = false)) {
                    next = next.copy(selectedVoiceId = migratedSelected)
                }
            }
            if (activeProviderId.isNotBlank()) {
                val perProv = runCatching {
                    org.json.JSONObject(next.voiceIdByProviderJson).optString(activeProviderId, "")
                }.getOrDefault("").trim()
                if (perProv.isNotEmpty()) {
                    val migratedPerProv = com.example.core.voice.GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(perProv)
                    if (!migratedPerProv.equals(perProv, ignoreCase = false)) {
                        next = next.withVoiceIdForProvider(activeProviderId, migratedPerProv)
                    }
                }
            }
            val slotVoice = next.liveVoiceSlot.voiceId.trim()
            if (slotVoice.isNotEmpty() && (activeProviderId.isBlank() || next.liveVoiceSlot.providerId == activeProviderId)) {
                val migratedSlotVoice = com.example.core.voice.GeminiLiveWebSocketTransport.resolveGeminiLiveVoice(slotVoice)
                if (!migratedSlotVoice.equals(slotVoice, ignoreCase = false)) {
                    next = next.copy(liveVoiceSlot = next.liveVoiceSlot.copy(voiceId = migratedSlotVoice))
                }
            }
            return next
        }
    }
}
