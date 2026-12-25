package com.example.core.voice.adapters

import com.example.core.voice.SlotHealthState
import com.example.core.voice.SlotResult
import com.example.core.voice.SlotVerificationStatus
import com.example.core.voice.SynthesizedAudio
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceSlotType
import com.example.data.db.ProviderProfileEntity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale

data class ProviderVoicePreset(
    val id: String,
    val label: String,
    val gender: String = ""
)

data class ProviderCapabilities(
    val supportsNativeLive: Boolean,
    val supportsStreamingStt: Boolean,
    val supportsBatchStt: Boolean,
    val supportsAiBrain: Boolean,
    val supportsTts: Boolean,
    val supportsIncrementalTtsStream: Boolean = false,
    val sttSampleRateHz: Int = 16000,
    val ttsSampleRateHz: Int = 24000,
    val defaultVoices: List<ProviderVoicePreset> = emptyList()
)

/**
 * Clean contract for provider-specific auth, URLs, streaming schemas, voice IDs,
 * and real capability verification. Every provider uses its authentic API format
 * rather than assuming OpenAI compatibility.
 */
interface VoiceProviderAdapter {
    val providerKey: String
    val displayName: String
    val capabilities: ProviderCapabilities

    fun normalizedBaseUrl(rawBaseUrl: String): String
    fun authHeaders(apiKey: String): Map<String, String>

    fun buildChatStreamRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        systemPrompt: String,
        userText: String,
        history: List<Pair<String, String>> = emptyList(),
        maxTokens: Int = 2048,
        preferLowLatency: Boolean = true
    ): SlotResult<Request>

    fun extractStreamDelta(sseData: String): String

    fun buildTtsRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        text: String,
        voiceId: String
    ): SlotResult<Request>

    fun parseTtsResponse(
        rawBytes: ByteArray,
        contentType: String,
        modelId: String
    ): SlotResult<SynthesizedAudio>

    fun buildBatchSttRequest(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String = ""
    ): SlotResult<Request>

    fun parseBatchSttResponse(rawBody: String, modelId: String): SlotResult<String>

    fun buildStreamingSttUrl(
        baseUrl: String,
        modelId: String,
        sampleRateHz: Int = 16000,
        languageTag: String = ""
    ): String? = null

    /**
     * Real capability-specific API verification probe (never returns Verified merely
     * because model listing or saving succeeded).
     */
    suspend fun verifySlot(
        slotType: VoiceSlotType,
        provider: ProviderProfileEntity,
        modelId: String,
        apiKey: String,
        voiceId: String,
        httpClient: OkHttpClient
    ): SlotHealthState
}

object VoiceProviderAdapterRegistry {
    private val gemini = GeminiVoiceAdapter()
    private val openAi = OpenAiVoiceAdapter()
    private val claude = ClaudeVoiceAdapter()
    private val deepSeek = DeepSeekVoiceAdapter()
    private val openRouter = OpenRouterVoiceAdapter()
    private val groq = GroqVoiceAdapter()
    private val elevenLabs = ElevenLabsVoiceAdapter()
    private val deepgram = DeepgramVoiceAdapter()

    fun allAdapters(): List<VoiceProviderAdapter> = listOf(
        gemini, openAi, claude, deepSeek, openRouter, groq, elevenLabs, deepgram
    )

    fun resolve(provider: ProviderProfileEntity): VoiceProviderAdapter {
        val vendor = provider.vendor.lowercase(Locale.ROOT)
        val url = provider.baseUrl.lowercase(Locale.ROOT)
        val protocol = provider.protocol.lowercase(Locale.ROOT)

        return when {
            protocol == "gemini" || vendor.contains("gemini") || url.contains("generativelanguage.googleapis.com") -> gemini
            protocol == "anthropic" || vendor.contains("claude") || vendor.contains("anthropic") || url.contains("api.anthropic.com") -> claude
            vendor.contains("elevenlabs") || vendor.contains("eleven labs") || url.contains("api.elevenlabs.io") -> elevenLabs
            vendor.contains("deepgram") || url.contains("api.deepgram.com") -> deepgram
            vendor.contains("groq") || url.contains("api.groq.com") -> groq
            vendor.contains("deepseek") || url.contains("api.deepseek.com") -> deepSeek
            vendor.contains("openrouter") || url.contains("openrouter.ai") -> openRouter
            vendor.contains("openai") || url.contains("api.openai.com") -> openAi
            else -> CustomOpenAiCompatAdapter(provider.name.ifBlank { provider.vendor.ifBlank { "Custom API" } })
        }
    }

    fun isSlotSupported(adapter: VoiceProviderAdapter, slotType: VoiceSlotType): Boolean = when (slotType) {
        VoiceSlotType.LIVE_VOICE -> adapter.capabilities.supportsNativeLive
        VoiceSlotType.STT -> adapter.capabilities.supportsStreamingStt || adapter.capabilities.supportsBatchStt
        VoiceSlotType.AI_BRAIN -> adapter.capabilities.supportsAiBrain
        VoiceSlotType.TTS -> adapter.capabilities.supportsTts
    }

    fun unsupportedReason(adapter: VoiceProviderAdapter, slotType: VoiceSlotType): String =
        "${adapter.displayName} does not support ${slotType.displayTitle} natively."
}

internal fun failHealth(reason: String): SlotHealthState = SlotHealthState(
    status = SlotVerificationStatus.FAILED,
    detail = reason,
    lastCheckedAtMs = System.currentTimeMillis()
)

internal fun verifiedHealth(detail: String): SlotHealthState = SlotHealthState(
    status = SlotVerificationStatus.VERIFIED,
    detail = detail,
    lastCheckedAtMs = System.currentTimeMillis()
)
