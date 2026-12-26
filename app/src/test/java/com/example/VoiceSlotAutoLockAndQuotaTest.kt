package com.example

import com.example.core.AiProviderClient
import com.example.core.CapabilityType
import com.example.core.ProviderCascadeRouter
import com.example.core.StepOutcome
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.SlotHealthState
import com.example.core.voice.SlotVerificationStatus
import com.example.core.voice.VoiceSlotAutoResolver
import com.example.core.voice.VoiceSlotType
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSlotAutoLockAndQuotaTest {

    private fun provider(
        id: String,
        vendor: String,
        protocol: String,
        baseUrl: String,
        modelId: String,
        pinOrder: Int? = null,
        isEnabled: Boolean = true,
        isFreeModel: Boolean = false
    ) = ProviderProfileEntity(
        id = id,
        name = vendor,
        tabType = "DIRECT",
        vendor = vendor,
        baseUrl = baseUrl,
        protocol = protocol,
        modelId = modelId,
        isFreeModel = isFreeModel,
        isDefault = pinOrder == 1,
        keyAlias = "alias_$id",
        hasApiKey = true,
        isEnabled = isEnabled,
        pinOrder = pinOrder
    )

    @Test
    fun `saving Gemini provider auto-locks all 4 slots including Slot 4 TTS without user manual Save & Lock`() {
        val gemini = provider(
            id = "p_gem",
            vendor = "Gemini",
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-2.5-flash",
            pinOrder = 1
        )
        val initial = JarvisSettings()
        val res = VoiceSlotAutoResolver.resolveForProviderSave(
            newlySavedProvider = gemini,
            allProviders = listOf(gemini),
            currentLiveSlot = initial.liveVoiceSlot,
            currentSttSlot = initial.sttSlot,
            currentBrainSlot = initial.aiBrainSlot,
            currentTtsSlot = initial.ttsSlot
        )

        assertTrue(res.liveVoiceSlot.isConfigured)
        assertTrue(res.sttSlot.isConfigured)
        assertTrue(res.aiBrainSlot.isConfigured)
        assertTrue("Slot 4 TTS MUST be auto-locked", res.ttsSlot.isConfigured)
        assertTrue(VoiceSlotType.TTS in res.autoLockedSlots)

        assertEquals("p_gem", res.ttsSlot.providerId)
        assertTrue(res.ttsSlot.modelId.contains("tts", ignoreCase = true) || res.ttsSlot.modelId.contains("flash"))
        assertEquals("pcm16", res.ttsSlot.audioFormat)
        assertEquals(24000, res.ttsSlot.sampleRate)
        assertTrue(res.ttsSlot.voiceId.isNotBlank())
        assertTrue(res.ttsSlot.configHash.isNotBlank())
    }

    @Test
    fun `existing Slot 4 TTS is preserved when adding a Brain-only provider like Groq`() {
        val gemini = provider(
            id = "p_gem",
            vendor = "Gemini",
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-2.5-flash",
            pinOrder = 1
        )
        val afterGemini = VoiceSlotAutoResolver.resolveForProviderSave(
            newlySavedProvider = gemini,
            allProviders = listOf(gemini),
            currentLiveSlot = LockedModelSlot(),
            currentSttSlot = LockedModelSlot(),
            currentBrainSlot = LockedModelSlot(),
            currentTtsSlot = LockedModelSlot()
        )

        val groq = provider(
            id = "p_groq",
            vendor = "Groq",
            protocol = "openai_compat",
            baseUrl = "https://api.groq.com/openai/v1",
            modelId = "llama-3.3-70b-versatile",
            pinOrder = 2
        )
        val afterGroq = VoiceSlotAutoResolver.resolveForProviderSave(
            newlySavedProvider = groq,
            allProviders = listOf(gemini, groq),
            currentLiveSlot = afterGemini.liveVoiceSlot,
            currentSttSlot = afterGemini.sttSlot,
            currentBrainSlot = afterGemini.aiBrainSlot,
            currentTtsSlot = afterGemini.ttsSlot
        )

        // Existing valid Gemini TTS slot stays locked (no destructive overwrite)
        assertEquals("p_gem", afterGroq.ttsSlot.providerId)
        assertEquals(afterGemini.ttsSlot.modelId, afterGroq.ttsSlot.modelId)
        assertEquals(afterGemini.liveVoiceSlot.modelId, afterGroq.liveVoiceSlot.modelId)
    }

    @Test
    fun `persisted SlotHealthState configHash skips repeat verification unless slot config changes`() {
        val slot = LockedModelSlot(
            providerId = "p1",
            modelId = "gemini-2.5-flash-preview-tts",
            voiceId = "Kore",
            audioFormat = "pcm16",
            sampleRate = 24000
        ).let { it.copy(configHash = it.computeConfigHash("gemini")) }

        val s = JarvisSettings()
            .withLockedSlot(VoiceSlotType.TTS, slot)
            .withSlotHealth(
                VoiceSlotType.TTS,
                SlotHealthState(
                    status = SlotVerificationStatus.VERIFIED,
                    detail = "Verified",
                    lastCheckedAtMs = 123456L,
                    verifiedConfigHash = slot.configHash
                )
            )

        val loadedHealth = s.slotHealthMap()[VoiceSlotType.TTS]
        assertNotNull(loadedHealth)
        assertEquals(SlotVerificationStatus.VERIFIED, loadedHealth?.status)
        assertEquals(slot.configHash, loadedHealth?.verifiedConfigHash)

        // Changing voice changes configHash -> requires fresh probe
        val modified = slot.copy(voiceId = "Puck").let { it.copy(configHash = it.computeConfigHash("gemini")) }
        assertFalse(modified.configHash == loadedHealth?.verifiedConfigHash)
    }

    @Test
    fun `cascade router respects 429 Retry-After 60s and 503 30s cooldowns`() = runBlocking {
        val client = AiProviderClient()
        var now = 1_000L
        val router = ProviderCascadeRouter(client) { now }

        val p1 = provider(
            id = "p1",
            vendor = "Gemini",
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-2.5-flash",
            pinOrder = 1
        )
        val p2 = provider(
            id = "p2",
            vendor = "OpenAI",
            protocol = "openai_compat",
            baseUrl = "https://api.openai.com/v1",
            modelId = "gpt-4o-mini",
            pinOrder = 2
        )

        // 1) P1 hits 429 without Retry-After -> default 60s cooldown, falls through to P2
        val firstRes = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(),
            keyLookup = { "k" }
        ) { target ->
            if (target.provider.id == "p1") {
                StepOutcome(ok = false, httpCode = 429, errorMessage = "Quota exceeded")
            } else {
                StepOutcome(ok = true, value = "ok_p2")
            }
        }
        assertTrue(firstRes.ok)
        assertEquals("p2", firstRes.winningProvider?.id)

        // Within 30s (<60s cooldown), p1 should be skipped in favor of non-cooled p2
        now += 30_000L
        val visitedWhileCooled = mutableListOf<String>()
        router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(),
            keyLookup = { "k" }
        ) { target ->
            visitedWhileCooled += target.provider.id
            StepOutcome(ok = true, value = "ok")
        }
        assertEquals(listOf("p2"), visitedWhileCooled)

        // 2) P2 hits 503 -> 30s cooldown, while after 65s total P1 cooldown has expired
        now += 35_000L // now = 66_000L (> 60s since t=1_000L)
        val secondRes = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(),
            keyLookup = { "k" }
        ) { target ->
            if (target.provider.id == "p2") {
                StepOutcome(ok = false, httpCode = 503, errorMessage = "Overloaded")
            } else {
                StepOutcome(ok = true, value = "ok_p1")
            }
        }
        assertTrue(secondRes.ok)
        assertEquals("p1", secondRes.winningProvider?.id)
    }

    @Test
    fun `cached pricing metadata overrides model-name free heuristic under Free Models Only`() {
        val client = AiProviderClient()
        val openRouterFreeLookalike = provider(
            id = "or1",
            vendor = "OpenRouter",
            protocol = "openai_compat",
            baseUrl = "https://openrouter.ai/api/v1",
            modelId = "acme/freedom-chat-v1", // contains "free" as substring, NOT ":free"
            isFreeModel = false
        )

        // Heuristic alone should NOT treat "freedom-chat" as free
        val blockedByHeuristic = client.validateRoutingPolicy(
            provider = openRouterFreeLookalike,
            freeModelsOnly = true,
            localOnly = false,
            settings = JarvisSettings()
        )
        assertNotNull(blockedByHeuristic)

        // Cached free status = true overrides heuristic cleanly
        val settingsWithFreeCache = JarvisSettings(
            freePricingCacheJson = """{"or1::acme/freedom-chat-v1":true}"""
        )
        val allowedByCache = client.validateRoutingPolicy(
            provider = openRouterFreeLookalike,
            freeModelsOnly = true,
            localOnly = false,
            settings = settingsWithFreeCache
        )
        assertNull(allowedByCache)

        // Cached paid status = false overrides even a Gemini flash name!
        val geminiPaidOverride = provider(
            id = "g1",
            vendor = "Gemini",
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-2.5-flash"
        )
        val settingsWithPaidOverride = JarvisSettings(
            freePricingCacheJson = """{"g1::gemini-2.5-flash":false}"""
        )
        val blockedByPaidCache = client.validateRoutingPolicy(
            provider = geminiPaidOverride,
            freeModelsOnly = true,
            localOnly = false,
            settings = settingsWithPaidOverride
        )
        assertNotNull(blockedByPaidCache)
    }
}
