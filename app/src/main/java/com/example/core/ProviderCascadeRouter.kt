package com.example.core

import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap

enum class CapabilityType(val label: String, val shortLabel: String) {
    LIVE_VOICE("Live Voice", "Voice"),
    STT("Speech-to-Text", "STT"),
    CHAT_BRAIN("Chat & Tools", "Chat"),
    TTS("Text-to-Speech", "TTS"),
    VISION("Vision", "Vision"),
    IMAGE("Image Gen", "Image"),
    VIDEO("Video Gen", "Video")
}

object SecretRedactor {
    private val keyQueryRegex = Regex("([?&](?:key|api_key|token|access_token)=)[^&\\s\"']+", RegexOption.IGNORE_CASE)
    private val bearerRegex = Regex("(Bearer\\s+|Token\\s+|xi-api-key[:=]\\s*)[A-Za-z0-9._\\-]{8,}", RegexOption.IGNORE_CASE)
    private val googleKeyRegex = Regex("AIza[0-9A-Za-z\\-_]{16,}")
    private val prefixKeyRegex = Regex("(?:sk-ant-|sk-or-|sk-|xai-|gsk_|dg_|xi-)[A-Za-z0-9._\\-]{8,}")

    fun redactSecrets(raw: String?): String {
        val input = raw.orEmpty()
        if (input.isBlank()) return ""
        return input
            .replace(keyQueryRegex, "$1[REDACTED]")
            .replace(bearerRegex, "$1[REDACTED]")
            .replace(googleKeyRegex, "[REDACTED_KEY]")
            .replace(prefixKeyRegex, "[REDACTED_KEY]")
    }
}

object ProviderCapabilityResolver {

    fun capabilitiesFor(
        provider: ProviderProfileEntity,
        discoveredModels: List<String> = emptyList()
    ): Set<CapabilityType> {
        val explicit = provider.capabilitiesCsv
            .split(',')
            .mapNotNull { token -> CapabilityType.entries.firstOrNull { it.name.equals(token.trim(), ignoreCase = true) } }
            .toSet()
        if (explicit.isNotEmpty()) return explicit

        val protocol = provider.protocol.lowercase()
        val vendor = provider.vendor.lowercase()
        val base = provider.baseUrl.lowercase()
        val allModels = (listOf(provider.modelId) + discoveredModels)
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }

        return when {
            protocol == "elevenlabs" || vendor.contains("eleven") || base.contains("elevenlabs.io") ->
                setOf(CapabilityType.TTS, CapabilityType.STT)
            protocol == "deepgram" || vendor.contains("deepgram") || base.contains("deepgram.com") ->
                setOf(CapabilityType.STT, CapabilityType.TTS)
            protocol == "anthropic" || vendor.contains("claude") || base.contains("anthropic.com") ->
                setOf(CapabilityType.CHAT_BRAIN, CapabilityType.VISION)
            protocol == "gemini" || base.contains("generativelanguage.googleapis.com") -> buildSet {
                add(CapabilityType.CHAT_BRAIN)
                add(CapabilityType.VISION)
                add(CapabilityType.LIVE_VOICE)
                add(CapabilityType.TTS)
                add(CapabilityType.STT)
                if (allModels.any { it.contains("imagen") || it.contains("image") } || allModels.isEmpty()) {
                    add(CapabilityType.IMAGE)
                }
                if (allModels.any { it.contains("veo") || it.contains("video") } || allModels.isEmpty()) {
                    add(CapabilityType.VIDEO)
                }
            }
            vendor.contains("groq") || base.contains("api.groq.com") ->
                setOf(CapabilityType.CHAT_BRAIN, CapabilityType.STT, CapabilityType.VISION)
            vendor.contains("deepseek") || base.contains("api.deepseek.com") ->
                setOf(CapabilityType.CHAT_BRAIN)
            vendor.contains("grok") || base.contains("api.x.ai") ->
                setOf(CapabilityType.CHAT_BRAIN, CapabilityType.VISION, CapabilityType.IMAGE)
            vendor.contains("openrouter") || base.contains("openrouter.ai") -> buildSet {
                add(CapabilityType.CHAT_BRAIN)
                add(CapabilityType.VISION)
                if (allModels.any { it.contains("image") || it.contains("flux") || it.contains("dall") }) {
                    add(CapabilityType.IMAGE)
                }
            }
            vendor.contains("openai") || base.contains("api.openai.com") ->
                setOf(
                    CapabilityType.CHAT_BRAIN,
                    CapabilityType.VISION,
                    CapabilityType.LIVE_VOICE,
                    CapabilityType.STT,
                    CapabilityType.TTS,
                    CapabilityType.IMAGE,
                    CapabilityType.VIDEO
                )
            else -> buildSet {
                // Custom endpoint
                add(CapabilityType.CHAT_BRAIN)
                if (allModels.any { it.contains("vision") || it.contains("vl") || it.contains("4o") || it.contains("gemini") || it.contains("claude") }) {
                    add(CapabilityType.VISION)
                }
                if (allModels.any { it.contains("realtime") || it.contains("live") || it.contains("native-audio") }) {
                    add(CapabilityType.LIVE_VOICE)
                }
                if (allModels.any { it.contains("whisper") || it.contains("stt") || it.contains("transcri") }) {
                    add(CapabilityType.STT)
                }
                if (allModels.any { it.contains("tts") || it.contains("speech") || it.contains("voice") }) {
                    add(CapabilityType.TTS)
                }
                if (allModels.any { it.contains("image") || it.contains("flux") || it.contains("sdxl") || it.contains("dall") || it.contains("imagen") }) {
                    add(CapabilityType.IMAGE)
                }
                if (allModels.any { it.contains("video") || it.contains("veo") || it.contains("sora") || it.contains("kling") }) {
                    add(CapabilityType.VIDEO)
                }
            }
        }
    }

    fun capabilitySummaryText(provider: ProviderProfileEntity): String {
        val caps = capabilitiesFor(provider)
        val ordered = listOf(
            CapabilityType.CHAT_BRAIN,
            CapabilityType.LIVE_VOICE,
            CapabilityType.VISION,
            CapabilityType.STT,
            CapabilityType.TTS,
            CapabilityType.IMAGE,
            CapabilityType.VIDEO
        )
        return ordered.filter { it in caps }.joinToString(" · ") { it.shortLabel }
    }

    fun supportsCapability(provider: ProviderProfileEntity, capability: CapabilityType): Boolean =
        capability in capabilitiesFor(provider)

    fun isModelCompatibleForCapability(modelId: String, capability: CapabilityType, protocol: String): Boolean {
        val l = modelId.trim().lowercase()
        if (l.isBlank()) return false
        return when (capability) {
            CapabilityType.CHAT_BRAIN -> {
                val excluded = listOf(
                    "native-audio", "live", "realtime", "tts", "whisper", "transcribe",
                    "imagen", "gpt-image", "dall-e", "flux", "sdxl", "veo", "sora",
                    "embed", "embedding", "moderation", "aqa"
                )
                excluded.none { l.contains(it) } && !(l.contains("image") && !l.contains("vision"))
            }
            CapabilityType.VISION -> {
                val excluded = listOf(
                    "tts", "whisper", "transcribe", "imagen", "veo", "sora",
                    "embed", "embedding", "moderation", "aqa"
                )
                if (excluded.any { l.contains(it) }) return false
                when (protocol.lowercase()) {
                    "gemini", "anthropic" -> !l.contains("deepseek-chat")
                    else -> l.contains("vision") || l.contains("vl") || l.contains("4o") ||
                        l.contains("gpt-4") || l.contains("gpt-5") || l.contains("claude") ||
                        l.contains("gemini") || l.contains("grok") || l.contains("llama-3.2") ||
                        l.contains("qwen") || l.contains("pixtral")
                }
            }
            CapabilityType.LIVE_VOICE ->
                !l.contains("tts") && !l.contains("whisper") &&
                    (l.contains("native-audio") || l.contains("live") || l.contains("realtime"))
            CapabilityType.STT ->
                l.contains("whisper") || l.contains("transcribe") || l.contains("nova") ||
                    l.contains("scribe") || l.contains("stt") ||
                    (protocol.equals("gemini", true) && (l.contains("flash") || l.contains("gemini")))
            CapabilityType.TTS ->
                l.contains("tts") || l.contains("speech") || l.contains("eleven") ||
                    l.contains("aura") || (protocol.equals("gemini", true) && l.contains("tts"))
            CapabilityType.IMAGE ->
                l.contains("imagen") || l.contains("image") || l.contains("flux") ||
                    l.contains("dall") || l.contains("sdxl") || l.contains("stable-diffusion")
            CapabilityType.VIDEO ->
                l.contains("veo") || l.contains("video") || l.contains("sora") ||
                    l.contains("kling") || l.contains("runway") || l.contains("luma")
        }
    }
}

data class CascadeTarget(
    val provider: ProviderProfileEntity,
    val modelId: String,
    val tier: Int,
    val apiKey: String?
)

data class CascadeAttempt(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val tier: Int,
    val success: Boolean,
    val httpCode: Int = 0,
    val errorCategory: String = "",
    val errorMessage: String = "",
    val latencyMs: Long = 0L
)

data class CascadeResult<T>(
    val ok: Boolean,
    val value: T? = null,
    val winningProvider: ProviderProfileEntity? = null,
    val winningModelId: String = "",
    val attempts: List<CascadeAttempt> = emptyList(),
    val summaryError: String = ""
)

data class StepOutcome<T>(
    val ok: Boolean,
    val value: T? = null,
    val httpCode: Int = 0,
    val errorCategory: String = "",
    val errorMessage: String = "",
    val retryAfterSeconds: Int? = null,
    val nonRecoverablePolicyBlock: Boolean = false
)

/**
 * Deterministic 4-Tier Sequential Waterfall Router for JARVIS 2.0.
 *
 * Strictly sequential (ZERO parallel broadcast fan-out):
 * - Tier 1: Primary pinned model on Priority 1 provider (stay sticky once working).
 * - Tier 2: Other compatible verified/discovered models on Priority 1 provider.
 * - Tier 3: Other pinned providers in ascending priority order (`pinOrder = 2 -> 3 -> ...`),
 *           each trying its pinned model first, then compatible models.
 * - Tier 4: Remaining enabled unpinned `Available` providers supporting the capability.
 */
class ProviderCascadeRouter(
    private val aiClient: AiProviderClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val stickyWorkingTarget = ConcurrentHashMap<String, Pair<String, String>>()
    private val targetCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val providerAuthCooldownUntilMs = ConcurrentHashMap<String, Long>()

    fun clearStickyAndCooldowns() {
        stickyWorkingTarget.clear()
        targetCooldownUntilMs.clear()
        providerAuthCooldownUntilMs.clear()
    }

    fun invalidateProvider(providerId: String) {
        if (providerId.isBlank()) return
        stickyWorkingTarget.entries.removeIf { it.value.first == providerId }
        targetCooldownUntilMs.keys.removeIf { it.startsWith("$providerId::") }
        providerAuthCooldownUntilMs.remove(providerId)
    }

    fun currentStickyModel(capability: CapabilityType): Pair<String, String>? =
        stickyWorkingTarget[capability.name]

    fun buildSequentialPlan(
        capability: CapabilityType,
        providers: List<ProviderProfileEntity>,
        settings: JarvisSettings,
        keyLookup: (ProviderProfileEntity) -> String?,
        discoveredModelsForProvider: (ProviderProfileEntity) -> List<String> = { emptyList() },
        preferredModelOverride: String? = null,
        preferredProviderIdOverride: String? = null
    ): List<CascadeTarget> {
        val enabled = providers.filter { it.isEnabled }
        if (enabled.isEmpty()) return emptyList()

        // Sort providers deterministically: Pinned (1..N), then Legacy Default, then Available
        val pinnedProviders = enabled
            .filter { it.pinOrder != null }
            .sortedWith(compareBy<ProviderProfileEntity> { it.pinOrder ?: Int.MAX_VALUE }.thenByDescending { it.isDefault })
        val availableProviders = enabled
            .filter { it.pinOrder == null }
            .sortedWith(
                compareByDescending<ProviderProfileEntity> { it.isDefault }
                    .thenBy { if (it.lastLatencyMs > 0L) it.lastLatencyMs else Long.MAX_VALUE }
                    .thenByDescending { it.updatedAt }
            )

        val effectivePinned = if (pinnedProviders.isNotEmpty()) {
            pinnedProviders
        } else {
            // Legacy fallback if DB hasn't had explicit pinOrder assigned on any row yet
            val primary = availableProviders.firstOrNull()
            if (primary != null) listOf(primary) else emptyList()
        }
        val remainingAvailable = availableProviders.filter { avail -> effectivePinned.none { it.id == avail.id } }

        val plan = mutableListOf<CascadeTarget>()
        val seenKeys = hashSetOf<String>()

        fun appendTarget(provider: ProviderProfileEntity, rawModel: String, tier: Int) {
            val cleanModel = aiClient.normalizeModelId(rawModel, provider.protocol)
            if (cleanModel.isBlank()) return
            if (!ProviderCapabilityResolver.supportsCapability(provider, capability)) return
            if (!ProviderCapabilityResolver.isModelCompatibleForCapability(cleanModel, capability, provider.protocol)) return
            val candidateEntity = provider.copy(modelId = cleanModel)
            if (settings.localOnly && !aiClient.isLoopbackBaseUrl(provider.baseUrl)) return
            if (settings.freeModelsOnly && !aiClient.isModelFreeForPolicy(candidateEntity, settings)) return
            val apiKey = keyLookup(provider)?.trim()
            if (apiKey.isNullOrBlank() && !aiClient.isLoopbackBaseUrl(provider.baseUrl)) return

            val dedupKey = "${provider.id}::${cleanModel.lowercase()}"
            if (seenKeys.add(dedupKey)) {
                plan.add(CascadeTarget(candidateEntity, cleanModel, tier, apiKey))
            }
        }

        fun primaryModelFor(provider: ProviderProfileEntity): String {
            val pinnedCapModel = settings.pinnedModelForCapability(provider.id, capability.name)
            if (pinnedCapModel.isNotBlank()) return pinnedCapModel
            return when (capability) {
                CapabilityType.LIVE_VOICE -> {
                    val slot = settings.liveVoiceSlot
                    if (slot.providerId == provider.id && slot.modelId.isNotBlank()) slot.modelId
                    else if (provider.isDefault && settings.liveVoiceModelId.isNotBlank()) settings.liveVoiceModelId
                    else defaultModelForCapability(provider, capability)
                }
                CapabilityType.STT -> {
                    val slot = settings.sttSlot
                    if (slot.providerId == provider.id && slot.modelId.isNotBlank()) slot.modelId
                    else defaultModelForCapability(provider, capability)
                }
                CapabilityType.TTS -> {
                    val slot = settings.ttsSlot
                    if (slot.providerId == provider.id && slot.modelId.isNotBlank()) slot.modelId
                    else defaultModelForCapability(provider, capability)
                }
                CapabilityType.IMAGE -> {
                    if (provider.isDefault && settings.imageModelId.isNotBlank()) settings.imageModelId
                    else defaultModelForCapability(provider, capability)
                }
                CapabilityType.VIDEO -> {
                    if (provider.isDefault && settings.videoModelId.isNotBlank()) settings.videoModelId
                    else defaultModelForCapability(provider, capability)
                }
                CapabilityType.CHAT_BRAIN, CapabilityType.VISION -> {
                    if (provider.modelId.isNotBlank()) provider.modelId
                    else if (provider.isDefault && settings.chatModelId.isNotBlank()) settings.chatModelId
                    else defaultModelForCapability(provider, capability)
                }
            }
        }

        fun compatibleExtrasFor(provider: ProviderProfileEntity): List<String> {
            val verifiedFromPrefs = settings.verifiedModelsFor(provider.id, capability.name)
            val verifiedFromEntity = provider.verifiedModelsCsv.split(',').map { it.trim() }.filter { it.isNotBlank() }
            val discovered = discoveredModelsForProvider(provider)
            val defaults = defaultFallbacksForCapability(provider, capability)
            return (verifiedFromPrefs + verifiedFromEntity + discovered + defaults)
                .map { aiClient.normalizeModelId(it, provider.protocol) }
                .filter { it.isNotBlank() }
                .distinct()
        }

        // Strict Manual Mode when Auto Routing is disabled:
        // Only allow the explicit preferred target or Priority 1 provider's primary model.
        if (!settings.autoRoutingEnabled) {
            val manualProvider = if (!preferredProviderIdOverride.isNullOrBlank()) {
                enabled.firstOrNull { it.id == preferredProviderIdOverride }
            } else {
                effectivePinned.firstOrNull() ?: availableProviders.firstOrNull()
            }
            if (manualProvider != null) {
                val manualModel = preferredModelOverride?.takeIf { it.isNotBlank() } ?: primaryModelFor(manualProvider)
                appendTarget(manualProvider, manualModel, tier = 1)
            }
            return plan
        }

        val sticky = stickyWorkingTarget[capability.name]
        val priorityOne = if (!preferredProviderIdOverride.isNullOrBlank()) {
            effectivePinned.firstOrNull { it.id == preferredProviderIdOverride }
                ?: enabled.firstOrNull { it.id == preferredProviderIdOverride }
                ?: effectivePinned.firstOrNull()
        } else {
            effectivePinned.firstOrNull()
        }

        // Tier 1: Sticky target if it is on Priority 1 provider (or explicit override), then Priority 1 primary model
        if (!preferredModelOverride.isNullOrBlank() && priorityOne != null) {
            appendTarget(priorityOne, preferredModelOverride, tier = 1)
        }
        if (sticky != null && priorityOne != null && sticky.first == priorityOne.id) {
            appendTarget(priorityOne, sticky.second, tier = 1)
        }
        if (priorityOne != null) {
            appendTarget(priorityOne, primaryModelFor(priorityOne), tier = 1)
            // Tier 2: Other compatible verified/discovered models on Priority 1 provider
            compatibleExtrasFor(priorityOne).forEach { model ->
                appendTarget(priorityOne, model, tier = 2)
            }
        }

        // Tier 3: Other pinned providers (Priority 2 -> Priority 3 -> ...)
        val otherPinned = effectivePinned.filter { it.id != priorityOne?.id }
        otherPinned.forEach { pinned ->
            if (sticky != null && sticky.first == pinned.id) {
                appendTarget(pinned, sticky.second, tier = 3)
            }
            appendTarget(pinned, primaryModelFor(pinned), tier = 3)
            compatibleExtrasFor(pinned).forEach { model ->
                appendTarget(pinned, model, tier = 3)
            }
        }

        // Tier 4: Other enabled unpinned Available providers
        remainingAvailable.forEach { avail ->
            appendTarget(avail, primaryModelFor(avail), tier = 4)
            compatibleExtrasFor(avail).forEach { model ->
                appendTarget(avail, model, tier = 4)
            }
        }

        return plan
    }

    suspend fun <T> executeSequential(
        capability: CapabilityType,
        providers: List<ProviderProfileEntity>,
        settings: JarvisSettings,
        keyLookup: (ProviderProfileEntity) -> String?,
        discoveredModelsForProvider: (ProviderProfileEntity) -> List<String> = { emptyList() },
        preferredModelOverride: String? = null,
        preferredProviderIdOverride: String? = null,
        onAttemptStatus: ((String) -> Unit)? = null,
        block: suspend (CascadeTarget) -> StepOutcome<T>
    ): CascadeResult<T> {
        val fullPlan = buildSequentialPlan(
            capability = capability,
            providers = providers,
            settings = settings,
            keyLookup = keyLookup,
            discoveredModelsForProvider = discoveredModelsForProvider,
            preferredModelOverride = preferredModelOverride,
            preferredProviderIdOverride = preferredProviderIdOverride
        )
        if (fullPlan.isEmpty()) {
            val reason = when {
                providers.none { it.isEnabled } -> "No enabled AI provider configured."
                settings.localOnly -> "Blocked by Local Only mode: no local loopback provider enabled."
                settings.freeModelsOnly -> "No free-tier provider/model available for ${capability.label} under Free Models Only."
                else -> "No compatible enabled provider with an API key supports ${capability.label}."
            }
            return CascadeResult(ok = false, summaryError = reason)
        }

        val now = clockMs()
        val nonCooled = fullPlan.filter { target ->
            val authCooldown = providerAuthCooldownUntilMs[target.provider.id] ?: 0L
            val targetCooldown = targetCooldownUntilMs["${target.provider.id}::${target.modelId.lowercase()}"] ?: 0L
            now >= authCooldown && now >= targetCooldown
        }
        // If everything is temporarily in cooldown, allow trying Tier 1 -> Tier 4 anyway so user isn't hard-locked.
        val executionQueue = if (nonCooled.isNotEmpty()) nonCooled else fullPlan
        val attempts = mutableListOf<CascadeAttempt>()

        for ((index, target) in executionQueue.withIndex()) {
            if (index > 0) {
                onAttemptStatus?.invoke("Switching to ${target.provider.name} (${target.modelId})...")
            }
            val started = clockMs()
            var outcome: StepOutcome<T> = try {
                block(target)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                StepOutcome(
                    ok = false,
                    errorCategory = "EXCEPTION",
                    errorMessage = SecretRedactor.redactSecrets(t.localizedMessage ?: "Network failure")
                )
            }

            // Single fast transient retry for HTTP 502 Bad Gateway before cascading away
            if (!outcome.ok && outcome.httpCode == 502) {
                delay(300L)
                outcome = try {
                    block(target)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    StepOutcome(
                        ok = false,
                        httpCode = 502,
                        errorCategory = "HTTP_502",
                        errorMessage = SecretRedactor.redactSecrets(t.localizedMessage ?: "Bad Gateway (502)")
                    )
                }
            }

            val elapsed = (clockMs() - started).coerceAtLeast(0L)
            val safeError = SecretRedactor.redactSecrets(outcome.errorMessage)
            attempts.add(
                CascadeAttempt(
                    providerId = target.provider.id,
                    providerName = target.provider.name,
                    modelId = target.modelId,
                    tier = target.tier,
                    success = outcome.ok,
                    httpCode = outcome.httpCode,
                    errorCategory = outcome.errorCategory,
                    errorMessage = safeError,
                    latencyMs = elapsed
                )
            )

            if (outcome.ok && outcome.value != null) {
                // Keep successful target sticky for subsequent turns
                stickyWorkingTarget[capability.name] = target.provider.id to target.modelId
                targetCooldownUntilMs.remove("${target.provider.id}::${target.modelId.lowercase()}")
                providerAuthCooldownUntilMs.remove(target.provider.id)
                return CascadeResult(
                    ok = true,
                    value = outcome.value,
                    winningProvider = target.provider,
                    winningModelId = target.modelId,
                    attempts = attempts
                )
            }

            applyCooldown(target, outcome)
            if (outcome.nonRecoverablePolicyBlock) {
                break
            }
        }

        val lastError = attempts.lastOrNull()?.errorMessage.orEmpty()
        val summary = if (attempts.size <= 1) {
            lastError.ifBlank { "${capability.label} request failed." }
        } else {
            "Tried ${attempts.size} model/provider candidates (${attempts.joinToString(" → ") { "${it.providerName}:${it.modelId}" }}). Last error: $lastError"
        }
        return CascadeResult(
            ok = false,
            attempts = attempts,
            summaryError = SecretRedactor.redactSecrets(summary)
        )
    }

    private fun applyCooldown(target: CascadeTarget, outcome: StepOutcome<*>) {
        val now = clockMs()
        val key = "${target.provider.id}::${target.modelId.lowercase()}"
        // Clear stale sticky pointer if it failed
        val currentSticky = stickyWorkingTarget[target.provider.id]
        if (currentSticky != null && currentSticky.first == target.provider.id && currentSticky.second.equals(target.modelId, true)) {
            stickyWorkingTarget.values.removeIf { it.first == target.provider.id && it.second.equals(target.modelId, true) }
        }
        stickyWorkingTarget.entries.removeIf {
            it.value.first == target.provider.id && it.value.second.equals(target.modelId, true)
        }

        when (outcome.httpCode) {
            401, 403 -> providerAuthCooldownUntilMs[target.provider.id] = now + 300_000L
            402 -> targetCooldownUntilMs[key] = now + 120_000L
            404 -> targetCooldownUntilMs[key] = now + 600_000L
            429 -> {
                val retrySec = (outcome.retryAfterSeconds ?: 60).coerceIn(5, 300)
                targetCooldownUntilMs[key] = now + (retrySec * 1000L)
            }
            503 -> targetCooldownUntilMs[key] = now + 30_000L
            408, 500, 502, 504 -> targetCooldownUntilMs[key] = now + 20_000L
            else -> if (outcome.errorCategory == "TIMEOUT" || outcome.errorCategory == "NETWORK") {
                targetCooldownUntilMs[key] = now + 15_000L
            }
        }
    }

    private fun defaultModelForCapability(provider: ProviderProfileEntity, capability: CapabilityType): String {
        val protocol = provider.protocol.lowercase()
        val vendor = provider.vendor.lowercase()
        return when (capability) {
            CapabilityType.CHAT_BRAIN -> provider.modelId.ifBlank {
                when {
                    protocol == "gemini" -> "gemini-2.5-flash"
                    protocol == "anthropic" -> "claude-3-5-sonnet-latest"
                    vendor.contains("groq") -> "llama-3.3-70b-versatile"
                    vendor.contains("deepseek") -> "deepseek-chat"
                    vendor.contains("grok") -> "grok-2-latest"
                    vendor.contains("openrouter") -> "meta-llama/llama-3.3-70b-instruct:free"
                    else -> "gpt-4o-mini"
                }
            }
            CapabilityType.VISION -> when {
                protocol == "gemini" -> if (provider.modelId.contains("gemini", true)) provider.modelId else "gemini-2.5-flash"
                protocol == "anthropic" -> provider.modelId.ifBlank { "claude-3-5-sonnet-latest" }
                vendor.contains("grok") -> "grok-2-vision-1212"
                else -> if (ProviderCapabilityResolver.isModelCompatibleForCapability(provider.modelId, capability, protocol)) provider.modelId else "gpt-4o-mini"
            }
            CapabilityType.LIVE_VOICE -> when {
                protocol == "gemini" -> "gemini-2.5-flash-native-audio-latest"
                protocol == "openai_compat" -> "gpt-4o-realtime-preview"
                else -> ""
            }
            CapabilityType.STT -> when {
                protocol == "gemini" -> "gemini-2.5-flash"
                protocol == "deepgram" -> "nova-2"
                protocol == "elevenlabs" -> "scribe_v1"
                vendor.contains("groq") -> "whisper-large-v3-turbo"
                else -> "whisper-1"
            }
            CapabilityType.TTS -> when {
                protocol == "elevenlabs" -> "eleven_multilingual_v2"
                protocol == "deepgram" -> "aura-asteria-en"
                protocol == "gemini" -> "gemini-2.5-flash-preview-tts"
                else -> "gpt-4o-mini-tts"
            }
            CapabilityType.IMAGE -> when {
                protocol == "gemini" -> "imagen-3.0-generate-002"
                vendor.contains("grok") -> "grok-2-image"
                else -> "gpt-image-1"
            }
            CapabilityType.VIDEO -> when {
                protocol == "gemini" -> "veo-2.0-generate-001"
                else -> "sora"
            }
        }
    }

    private fun defaultFallbacksForCapability(provider: ProviderProfileEntity, capability: CapabilityType): List<String> {
        val protocol = provider.protocol.lowercase()
        val vendor = provider.vendor.lowercase()
        return when (capability) {
            CapabilityType.CHAT_BRAIN -> when {
                protocol == "gemini" -> listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-pro")
                protocol == "anthropic" -> listOf("claude-3-5-sonnet-latest", "claude-3-5-haiku-latest")
                vendor.contains("groq") -> listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
                vendor.contains("openrouter") -> listOf("meta-llama/llama-3.3-70b-instruct:free")
                vendor.contains("openai") -> listOf("gpt-4o-mini", "gpt-4o")
                else -> emptyList()
            }
            CapabilityType.VISION -> when {
                protocol == "gemini" -> listOf("gemini-2.5-flash", "gemini-2.0-flash")
                protocol == "anthropic" -> listOf("claude-3-5-sonnet-latest")
                vendor.contains("openai") -> listOf("gpt-4o-mini", "gpt-4o")
                else -> emptyList()
            }
            CapabilityType.LIVE_VOICE -> when {
                protocol == "gemini" -> listOf("gemini-2.5-flash-native-audio-latest", "gemini-2.0-flash-live-001")
                protocol == "openai_compat" && vendor.contains("openai") -> listOf("gpt-4o-realtime-preview", "gpt-4o-mini-realtime-preview")
                else -> emptyList()
            }
            CapabilityType.STT -> when {
                protocol == "gemini" -> listOf("gemini-2.5-flash", "gemini-2.0-flash")
                vendor.contains("groq") -> listOf("whisper-large-v3-turbo", "whisper-large-v3")
                protocol == "openai_compat" -> listOf("whisper-1", "gpt-4o-mini-transcribe")
                protocol == "deepgram" -> listOf("nova-2")
                protocol == "elevenlabs" -> listOf("scribe_v1")
                else -> emptyList()
            }
            CapabilityType.TTS -> when {
                protocol == "elevenlabs" -> listOf("eleven_multilingual_v2", "eleven_flash_v2_5")
                protocol == "gemini" -> listOf("gemini-2.5-flash-preview-tts")
                protocol == "openai_compat" -> listOf("gpt-4o-mini-tts", "tts-1")
                protocol == "deepgram" -> listOf("aura-asteria-en")
                else -> emptyList()
            }
            CapabilityType.IMAGE -> when {
                protocol == "gemini" -> listOf("imagen-3.0-generate-002", "gemini-2.0-flash-exp-image-generation")
                vendor.contains("openai") -> listOf("gpt-image-1", "dall-e-3")
                else -> emptyList()
            }
            CapabilityType.VIDEO -> when {
                protocol == "gemini" -> listOf("veo-2.0-generate-001")
                else -> emptyList()
            }
        }
    }
}
