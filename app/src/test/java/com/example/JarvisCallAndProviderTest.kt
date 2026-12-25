package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.core.AiCallAssistantManager
import com.example.core.CallTurn
import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.SpeechSessionController
import com.example.data.db.ProviderProfileEntity
import com.example.ui.components.SessionVisualState
import com.example.ui.screens.ProviderModelPickerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class JarvisCallAndProviderTest {

    @Test
    fun `call intent NLU parses compound hindi hinglish and english commands`() {
        val r1 = MultilingualNlu.parse("Vinay ko call karo aur pucho wo kab aayega")
        assertTrue("Expected AiCallRequest, got $r1", r1 is NluIntent.AiCallRequest)
        val c1 = r1 as NluIntent.AiCallRequest
        assertEquals("Vinay", c1.contactName)
        assertEquals("pucho wo kab aayega", c1.instruction)

        val r2 = MultilingualNlu.parse("Papa ko call karke batao main 10 minute mein aa raha hun")
        assertTrue("Expected AiCallRequest, got $r2", r2 is NluIntent.AiCallRequest)
        val c2 = r2 as NluIntent.AiCallRequest
        assertEquals("Papa", c2.contactName)
        assertEquals("batao main 10 minute mein aa raha hun", c2.instruction)

        val r3 = MultilingualNlu.parse("call Vinay and ask when he is coming")
        assertTrue("Expected AiCallRequest, got $r3", r3 is NluIntent.AiCallRequest)
        val c3 = r3 as NluIntent.AiCallRequest
        assertEquals("Vinay", c3.contactName)
        assertEquals("ask when he is coming", c3.instruction)

        val simple = MultilingualNlu.parse("Vinay ko call karo")
        assertTrue("Expected simple CallContact, got $simple", simple is NluIntent.CallContact)
        assertEquals("Vinay", (simple as NluIntent.CallContact).contactName)
    }

    @Test
    fun `structured call summary includes all 5 required sections`() {
        val summary = AiCallAssistantManager.buildStructuredCallSummary(
            contactName = "Vinay",
            durationSec = 75L,
            instruction = "pucho wo kab aayega",
            turns = listOf(
                CallTurn("JARVIS", "Namaste Vinay, main JARVIS bol raha hun. Aap kab tak aaoge?"),
                CallTurn("CALLER", "Main 15 minute mein pahunch raha hun.")
            )
        )
        assertTrue(summary.contains("Speakerphone AI Call Mode"))
        assertTrue(summary.contains("Contact & Duration"))
        assertTrue(summary.contains("Vinay • 1m 15s"))
        assertTrue(summary.contains("Call ka Maqsad (Purpose)"))
        assertTrue(summary.contains("Saamne wale ne kya kaha (What they said)"))
        assertTrue(summary.contains("Main 15 minute mein pahunch raha hun."))
        assertTrue(summary.contains("JARVIS ne kya kaha (What JARVIS replied)"))
        assertTrue(summary.contains("Final Result / Next Step"))
    }

    @Test
    fun `model picker includes ALL fetched models across recommended and available groups`() {
        val fetched = listOf(
            "models/gemini-2.5-flash",
            "models/gemini-2.5-flash-native-audio-latest",
            "models/imagen-3.0-generate-002",
            "models/veo-2.0-generate-001",
            "models/text-embedding-004",
            "models/aqa"
        )
        val (recommended, others) = ProviderModelPickerHelper.buildGroupedModels(
            allFetchedModels = fetched,
            selectedModel = "gemini-2.5-flash-native-audio-latest",
            verified = true,
            slotKey = "voice"
        )
        val allShown = (recommended + others).toSet()
        assertEquals(6, allShown.size)
        assertTrue(recommended.contains("gemini-2.5-flash-native-audio-latest"))
        assertTrue("Non-voice models must still be selectable under All Available Models", others.contains("text-embedding-004"))
        assertTrue("Non-voice models must still be selectable under All Available Models", others.contains("aqa"))
        assertTrue(allShown.none { it.startsWith("models/") })
    }

    @Test
    fun `speech controller recovers cleanly from stalled TRANSCRIBING watchdog`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        controller.watchdogTimeoutMs = 150L
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        controller.setState(SessionVisualState.TRANSCRIBING)
        assertEquals(SessionVisualState.TRANSCRIBING, controller.state.value)

        Thread.sleep(300L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(SessionVisualState.IDLE, controller.state.value)
        assertNull(controller.ttsProgress.value)
        assertTrue(controller.lastError.value?.contains("timed out", ignoreCase = true) == true)
        controller.release()
    }

    @Test
    fun `voice config update binds selected slot immediately without stale state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        val profile = ProviderProfileEntity(
            id = "p1",
            name = "Gemini",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = true,
            isDefault = true,
            keyAlias = "alias_1",
            hasApiKey = true
        )
        controller.updateActiveVoiceConfig(
            provider = profile,
            apiKey = "test-key-123",
            voiceModelId = "gemini-2.5-flash-native-audio-latest",
            verified = true
        )
        val (resolvedProv, resolvedKey) = controller.resolveEffectiveVoiceTarget(
            explicitProvider = profile,
            explicitApiKey = "test-key-123"
        )
        assertEquals("gemini-2.5-flash-native-audio-latest", resolvedProv?.modelId)
        assertEquals("test-key-123", resolvedKey)
        assertTrue(controller.audioApiReady.value)
        controller.release()
    }

    @Test
    fun `live voice filter excludes tts and image video filters reject text models`() {
        val ai = com.example.core.AiProviderClient()
        assertTrue(ai.isLiveVoiceCandidate("gemini-2.5-flash-native-audio-latest"))
        assertTrue(ai.isLiveVoiceCandidate("gemini-2.0-flash-live-001"))
        assertTrue(ai.isLiveVoiceCandidate("gpt-4o-realtime-preview"))
        assertTrue(!ai.isLiveVoiceCandidate("gemini-2.5-flash-preview-tts"))
        assertTrue(!ai.isLiveVoiceCandidate("tts-1"))
        assertTrue(!ai.isLiveVoiceCandidate("whisper-1"))

        assertTrue(!ai.isImageCandidate("gemini-2.5-flash-lite"))
        assertTrue(!ai.isVideoCandidate("gemini-2.5-flash-lite"))
        assertTrue(!ai.isVideoCandidate("gemini-2.5-flash"))
        assertTrue(ai.isImageCandidate("imagen-3.0-generate-002"))
        assertTrue(ai.isVideoCandidate("veo-2.0-generate-001"))
    }

    @Test
    fun `execution mode delays and timeout free voice defaults match spec`() {
        assertEquals(1500L, com.example.data.prefs.ExecutionMode.SLOW.stepDelayMs)
        assertEquals(350L, com.example.data.prefs.ExecutionMode.FAST.stepDelayMs)
        assertEquals(550L, com.example.data.prefs.ExecutionMode.BACKGROUND.stepDelayMs)
        assertEquals(0L, SpeechSessionController.WATCHDOG_TIMEOUT_MS)
        assertEquals(0L, SpeechSessionController.LISTENING_NO_SPEECH_TIMEOUT_MS)
        assertEquals(0L, SpeechSessionController.SPEAKING_WATCHDOG_MS)
        assertEquals(1700L, com.example.core.GeminiLiveVoiceClient.SILENCE_COMMIT_MS)
        assertEquals(1700, com.example.core.GeminiLiveVoiceClient.SERVER_VAD_SILENCE_MS)
        assertEquals(60_000L, SpeechSessionController.LISTENING_MAX_UTTERANCE_MS)
        assertEquals(0L, SpeechSessionController.RATE_LIMIT_COOLDOWN_MS)
    }

    @Test
    fun `vad silence commit preserves natural mid sentence pauses before 1700ms`() {
        val midSentencePause = com.example.core.GeminiLiveVoiceClient.shouldCommitEndOfTurn(
            speechActive = true,
            speechStartedAtMs = 1_000L,
            lastSpeechAtMs = 1_800L,
            nowMs = 3_000L // 1200ms pause mid-sentence
        )
        assertTrue("Should NOT cut off user after 1200ms pause", !midSentencePause)

        val stillThinking = com.example.core.GeminiLiveVoiceClient.shouldCommitEndOfTurn(
            speechActive = true,
            speechStartedAtMs = 1_000L,
            lastSpeechAtMs = 1_800L,
            nowMs = 3_400L // 1600ms silence (< 1700ms)
        )
        assertTrue("Should NOT commit before 1700ms silence", !stillThinking)

        val commit = com.example.core.GeminiLiveVoiceClient.shouldCommitEndOfTurn(
            speechActive = true,
            speechStartedAtMs = 1_000L,
            lastSpeechAtMs = 1_800L,
            nowMs = 3_550L // 1750ms silence (>= 1700ms)
        )
        assertTrue("Expected end-of-turn commit after 1750ms silence", commit)

        val blip = com.example.core.GeminiLiveVoiceClient.shouldCommitEndOfTurn(
            speechActive = true,
            speechStartedAtMs = 1_000L,
            lastSpeechAtMs = 1_100L,
            nowMs = 4_500L
        )
        assertTrue("Should ignore brief 100ms mic blip", !blip)
    }

    @Test
    fun `sticky verify merge preserves verified models on same key and transient 429`() {
        val verifiedState = com.example.data.prefs.JarvisSettings(
            chatModelId = "gemini-2.5-flash",
            voiceLiveModelId = "gemini-2.5-flash-native-audio-latest",
            imageModelId = "imagen-3.0-generate-002",
            videoModelId = "veo-2.0-generate-001",
            chatModelVerified = true,
            voiceModelVerified = true,
            imageModelVerified = true,
            videoModelVerified = true,
            chatModelFree = true,
            voiceModelFree = true
        )

        // 1. Transient HTTP 429 report must NEVER clear already-verified models (even if sameKeyAndEndpoint = false)
        val rateLimitedSlot = com.example.core.VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "Rate limited (429)",
            rateLimited = true,
            transientError = true
        )
        val report429 = com.example.core.AutoVerifyReport(
            ok = false,
            message = "Rate limited (429)",
            discoveredModels = emptyList(),
            chat = rateLimitedSlot,
            voice = rateLimitedSlot,
            image = rateLimitedSlot,
            video = rateLimitedSlot,
            rateLimited = true,
            transientError = true
        )
        val after429 = com.example.ui.vm.SettingsViewModel.mergeVerifyReportWithStickyState(
            current = verifiedState,
            report = report429,
            sameKeyAndEndpoint = false
        )
        assertEquals("gemini-2.5-flash", after429.chatModelId)
        assertTrue(after429.chatModelVerified)
        assertEquals("gemini-2.5-flash-native-audio-latest", after429.voiceLiveModelId)
        assertTrue(after429.voiceModelVerified)

        // 2. Same key & endpoint non-verified check must also preserve existing verified models
        val unverifiedSlot = com.example.core.VerifiedSlotResult("", false, false, "Timed out")
        val sameKeyReport = com.example.core.AutoVerifyReport(
            ok = false,
            message = "No models verified",
            discoveredModels = emptyList(),
            chat = unverifiedSlot,
            voice = unverifiedSlot,
            image = unverifiedSlot,
            video = unverifiedSlot
        )
        val afterSameKey = com.example.ui.vm.SettingsViewModel.mergeVerifyReportWithStickyState(
            current = verifiedState,
            report = sameKeyReport,
            sameKeyAndEndpoint = true
        )
        assertEquals("gemini-2.5-flash", afterSameKey.chatModelId)
        assertTrue(afterSameKey.chatModelVerified)
        assertEquals("gemini-2.5-flash-native-audio-latest", afterSameKey.voiceLiveModelId)
        assertTrue(afterSameKey.voiceModelVerified)

        // 3. Brand-new key with definitive non-transient failure clears slots cleanly
        val afterNewKeyFail = com.example.ui.vm.SettingsViewModel.mergeVerifyReportWithStickyState(
            current = verifiedState,
            report = sameKeyReport,
            sameKeyAndEndpoint = false
        )
        assertEquals("", afterNewKeyFail.chatModelId)
        assertTrue(!afterNewKeyFail.chatModelVerified)
        assertEquals("", afterNewKeyFail.voiceLiveModelId)
        assertTrue(!afterNewKeyFail.voiceModelVerified)
    }

    @Test
    fun `formatTtsError converts raw HTTP 429 JSON to clean message and triggers cooldown`() {
        val raw429 = """{
            "error": {
                "code": 429,
                "message": "You exceeded your current quota, please check your plan and billing details.",
                "status": "RESOURCE_EXHAUSTED"
            }
        }"""
        val formatted429 = SpeechSessionController.formatTtsError(
            code = 429,
            rawBody = raw429,
            modelId = "gemini-2.5-flash-preview-tts",
            providerLabel = "Gemini TTS"
        )
        assertEquals(
            "API busy — retrying...",
            formatted429
        )
        assertTrue(!formatted429.contains("{"))
        assertEquals("API busy — retrying...", SpeechSessionController.shortStatusLabel(formatted429))

        val formatted500 = SpeechSessionController.formatTtsError(
            code = 500,
            rawBody = """{"error":{"message":"Internal backend error"}}""",
            modelId = "gemini-2.5-flash-preview-tts",
            providerLabel = "Gemini TTS"
        )
        assertEquals("Gemini TTS HTTP 500: Internal backend error", formatted500)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        assertTrue(!controller.isInRateLimitCooldown(1_000L))
        controller.triggerRateLimitCooldown(1_000L)
        assertTrue("Artificial 15s cooldown must stay disabled", !controller.isInRateLimitCooldown(2_000L))
        assertEquals(0L, controller.remainingCooldownSeconds(2_000L))
        controller.release()
    }

    @Test
    fun `classifyModels prioritizes fast flash chat models for quick verification`() {
        val ai = com.example.core.AiProviderClient()
        val classified = ai.classifyModels(
            models = listOf(
                "models/gemini-2.5-pro",
                "models/gemini-3.1-flash-lite",
                "models/gemini-2.5-flash",
                "models/gemini-2.5-flash-native-audio-latest"
            ),
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta"
        )
        assertEquals("gemini-2.5-flash", classified.chatCandidates.first())
        assertEquals("gemini-3.1-flash-lite", classified.chatCandidates[1])
        assertEquals("gemini-2.5-flash-native-audio-latest", classified.voiceCandidates.first())
    }

    @Test
    fun `default max_tokens is capped at 4096 and OpenRouter never omits it`() {
        assertTrue(com.example.core.AiProviderClient.DEFAULT_MAX_OUTPUT_TOKENS <= 4096)
        assertTrue(com.example.core.AiProviderClient.ANTHROPIC_DEFAULT_MAX_OUTPUT_TOKENS <= 4096)

        val client = com.example.core.AiProviderClient()
        val req = client.buildOpenAiRequest(
            base = "https://openrouter.ai/api/v1",
            model = "meta-llama/llama-3.3-70b-instruct:free",
            apiKey = "sk-or-test",
            systemPrompt = "You are JARVIS.",
            history = listOf(
                com.example.data.db.ChatMessageEntity(
                    id = "m1",
                    threadId = "t1",
                    role = "user",
                    content = "Hello"
                )
            ),
            temperature = 0.4,
            maxTokens = null,
            stream = false,
            imageBase64 = null,
            imageMimeType = "image/jpeg"
        )
        val buf = okio.Buffer()
        req.body!!.writeTo(buf)
        val json = org.json.JSONObject(buf.readUtf8())
        assertEquals(4096, json.getInt("max_tokens"))
        assertTrue(!req.header("HTTP-Referer").isNullOrBlank())
        assertEquals("JARVIS 2.0", req.header("X-Title"))
    }

    @Test
    fun `REST TTS never sends Live WebSocket models and Direct API binds Live model immediately`() {
        assertEquals(
            "gemini-2.5-flash-preview-tts",
            SpeechSessionController.resolveGeminiRestTtsModel("gemini-2.5-flash-native-audio-latest")
        )
        assertEquals(
            "gemini-2.5-flash-preview-tts",
            SpeechSessionController.resolveGeminiRestTtsModel("models/gemini-2.0-flash-live-001")
        )
        assertEquals(
            "gemini-2.5-flash-preview-tts",
            SpeechSessionController.resolveGeminiRestTtsModel("gemini-2.5-flash-preview-tts")
        )

        assertEquals(
            "gemini-2.5-flash-native-audio-latest",
            com.example.ui.vm.SettingsViewModel.resolveDirectVoiceModel("gemini", "gemini-2.5-flash")
        )
        assertEquals(
            "gpt-4o-realtime-preview",
            com.example.ui.vm.SettingsViewModel.resolveDirectVoiceModel("openai_compat", "gpt-4o-mini")
        )
        assertEquals(
            "gemini-2.0-flash-live-001",
            com.example.ui.vm.SettingsViewModel.resolveDirectVoiceModel("gemini", "gemini-2.0-flash-live-001")
        )
    }

    @Test
    fun `Direct API save inserts provider and edit updates in-place without verification probes`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.example.data.db.JarvisDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val dao = db.jarvisDao()
            val saved = ProviderProfileEntity(
                id = "prov_1",
                name = "Gemini",
                tabType = "DIRECT",
                vendor = "Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                protocol = "gemini",
                modelId = "gemini-2.5-flash",
                isFreeModel = true,
                isDefault = true,
                keyAlias = "key_prov_1",
                hasApiKey = true
            )
            dao.upsertProvider(saved)
            assertEquals(1, dao.getAllProvidersOnce().size)
            assertEquals("gemini-2.5-flash", dao.getAllProvidersOnce().first().modelId)

            // Edit in-place preserves same ID and count = 1
            dao.upsertProvider(saved.copy(modelId = "gemini-2.0-flash"))
            val afterEdit = dao.getAllProvidersOnce()
            assertEquals(1, afterEdit.size)
            assertEquals("prov_1", afterEdit.first().id)
            assertEquals("gemini-2.0-flash", afterEdit.first().modelId)
        } finally {
            db.close()
        }
    }

    @Test
    fun `formatHttpError strips raw JSON and resolveProtocol auto-detects Gemini endpoints`() = kotlinx.coroutines.runBlocking {
        val ai = com.example.core.AiProviderClient()
        assertEquals(
            "gemini",
            ai.resolveProtocolForBaseUrl("https://generativelanguage.googleapis.com/v1beta", "openai_compat")
        )
        assertEquals(
            "Invalid API key (401)",
            ai.formatHttpError(401, """{"error":{"message":"API key not valid."}}""")
        )
        assertEquals(
            "Rate limit reached (429)",
            ai.formatHttpError(429, """{"error":{"message":"Quota exceeded"}}""")
        )
        val err500 = ai.formatHttpError(500, """{"error":{"message":"Internal server failure"}}""")
        assertEquals("HTTP 500: Internal server failure", err500)
        assertTrue(!err500.contains("{"))

        val missingKey = ai.testConnection(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "openai_compat",
            modelId = "gemini-2.5-flash",
            apiKey = "",
            localOnly = false
        )
        assertTrue(!missingKey.ok)
        assertEquals("API key is required", missingKey.error)
    }

    @Test
    fun `chat text send cancels stalled voice THINKING immediately without deadlock`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        controller.setState(SessionVisualState.THINKING)
        assertEquals(SessionVisualState.THINKING, controller.state.value)

        controller.cancelThinkingForTextChat()
        assertEquals(SessionVisualState.IDLE, controller.state.value)

        // Active LISTENING session must not be disrupted by cancelThinkingForTextChat
        controller.setState(SessionVisualState.LISTENING)
        controller.cancelThinkingForTextChat()
        assertEquals(SessionVisualState.LISTENING, controller.state.value)
        controller.release()
    }

    @Test
    fun `live voice prefers fetched preview or latest model and falls back cleanly on unavailable callback`() {
        val pickedPreview = com.example.core.GeminiLiveVoiceClient.resolvePreferredGeminiLiveModel(
            requestedModel = "gemini-2.5-flash",
            discoveredModels = listOf(
                "models/gemini-2.5-flash",
                "models/gemini-2.5-flash-native-audio-preview-09-2025",
                "models/gemini-2.0-flash-live-001"
            )
        )
        assertEquals("gemini-2.5-flash-native-audio-preview-09-2025", pickedPreview)

        val pickedFallback = com.example.core.GeminiLiveVoiceClient.resolvePreferredGeminiLiveModel(
            requestedModel = "gemini-2.5-flash",
            discoveredModels = listOf("models/gemini-2.0-flash-live-001")
        )
        assertEquals("gemini-2.0-flash-live-001", pickedFallback)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        controller.handleLiveWebSocketFallback("Live WS 1008: unsupported model")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionVisualState.ERROR, controller.state.value)
        assertTrue(controller.lastError.value?.contains("1008") == true)
        controller.release()

        val order = com.example.core.GeminiLiveVoiceClient.preferredModelOrder()
        assertEquals(com.example.core.GeminiLiveVoiceClient.DEFAULT_GEMINI_LIVE_MODEL, order[0])
        assertEquals(com.example.core.GeminiLiveVoiceClient.PREVIEW_GEMINI_LIVE_MODEL, order[1])
        assertEquals(com.example.core.GeminiLiveVoiceClient.FALLBACK_GEMINI_LIVE_MODEL, order[2])
        assertEquals(listOf(1000L, 1500L, 2000L), com.example.core.GeminiLiveVoiceClient.RECONNECT_BACKOFF_MS)
        val liveClient = com.example.core.GeminiLiveVoiceClient(
            onStateChanged = { _, _, _ -> },
            onTranscript = {}
        )
        assertTrue(!liveClient.isStreamingAllowed())
    }

    @Test
    fun `gemini native image model routes to generateContent with IMAGE and TEXT modalities while imagen routes to predict`() {
        val ai = com.example.core.AiProviderClient()
        val nativeReq = ai.buildGeminiImageProbeRequest(
            base = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-3.1-flash-image-preview",
            apiKey = "test-key"
        )
        assertTrue(nativeReq.url.encodedPath.endsWith("/models/gemini-3.1-flash-image-preview:generateContent"))
        val nativeBuf = okio.Buffer()
        nativeReq.body!!.writeTo(nativeBuf)
        val nativeJson = org.json.JSONObject(nativeBuf.readUtf8())
        val modalities = nativeJson.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals("IMAGE", modalities.getString(0))
        assertEquals("TEXT", modalities.getString(1))

        val imagenReq = ai.buildGeminiImageProbeRequest(
            base = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "imagen-3.0-generate-002",
            apiKey = "test-key"
        )
        assertTrue(imagenReq.url.encodedPath.endsWith("/models/imagen-3.0-generate-002:predict"))

        assertEquals("Requires Billing", ai.mapMediaHttpError(403, """{"error":{"message":"Billing not enabled"}}"""))
        assertEquals("Model Not Found", ai.mapMediaHttpError(404, """{"error":{"message":"Not found"}}"""))
        assertEquals("Quota Exceeded (429)", ai.mapMediaHttpError(429, """{"error":{"message":"Quota exceeded"}}"""))
    }

    @Test
    fun `speech controller watchdogs recover from stalled LISTENING THINKING and SPEAKING`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        controller.listeningWatchdogTimeoutMs = 120L
        controller.watchdogTimeoutMs = 120L
        controller.speakingWatchdogTimeoutMs = 120L
        controller.liveConversationEnabled = false

        controller.setState(SessionVisualState.LISTENING)
        assertEquals(SessionVisualState.LISTENING, controller.state.value)
        Thread.sleep(260L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionVisualState.IDLE, controller.state.value)
        assertEquals(SpeechSessionController.NO_SPEECH_MESSAGE, controller.lastError.value)

        controller.setState(SessionVisualState.THINKING)
        assertEquals(SessionVisualState.THINKING, controller.state.value)
        Thread.sleep(260L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionVisualState.IDLE, controller.state.value)
        assertTrue(controller.lastError.value?.contains("timed out", ignoreCase = true) == true)

        controller.setState(SessionVisualState.SPEAKING)
        assertEquals(SessionVisualState.SPEAKING, controller.state.value)
        Thread.sleep(260L)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionVisualState.IDLE, controller.state.value)

        controller.release()
    }

    @Test
    fun `openai compatible URL normalization removes duplicate v1 and chat completions suffixes`() {
        val ai = com.example.core.AiProviderClient()
        assertEquals(
            "https://openrouter.ai/api/v1",
            ai.normalizeBaseUrl("https://openrouter.ai/api/v1/chat/completions/")
        )
        assertEquals(
            "https://api.together.xyz/v1",
            ai.normalizeBaseUrl("https://api.together.xyz/v1/v1/chat/completions///")
        )
        assertEquals(
            "https://api.mistral.ai/v1",
            ai.normalizeBaseUrl("https://api.mistral.ai/v1/models/")
        )
        assertEquals(
            "openai_compat",
            ai.resolveProtocolForBaseUrl("https://api.together.xyz/v1", "gemini")
        )
        assertEquals(
            "openai_compat",
            ai.resolveProtocolForBaseUrl("https://api.mistral.ai/v1", "anthropic")
        )
        assertEquals(
            "gemini",
            ai.resolveProtocolForBaseUrl("https://generativelanguage.googleapis.com/v1beta", "openai_compat")
        )

        val req = ai.buildOpenAiRequest(
            base = "https://proxy.example.com/v1/v1/chat/completions/",
            model = "custom-model",
            apiKey = "  sk-proxy-123  ",
            systemPrompt = "You are JARVIS.",
            history = listOf(
                com.example.data.db.ChatMessageEntity(
                    id = "m1",
                    threadId = "t1",
                    role = "user",
                    content = "Hi"
                )
            ),
            temperature = 0.5,
            maxTokens = 256,
            stream = false,
            imageBase64 = null,
            imageMimeType = "image/jpeg"
        )
        assertEquals("https://proxy.example.com/v1/chat/completions", req.url.toString())
        assertEquals("Bearer sk-proxy-123", req.header("Authorization"))
        assertTrue(req.header("Content-Type")?.contains("application/json") == true)
    }

    @Test
    fun `cross provider voice bridge routes text only providers to saved gemini or openai and fails fast if none`() {
        val openRouter = ProviderProfileEntity(
            id = "or1",
            name = "OpenRouter",
            tabType = "DIRECT",
            vendor = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            protocol = "openai_compat",
            modelId = "meta-llama/llama-3.3-70b-instruct:free",
            isFreeModel = true,
            isDefault = true,
            keyAlias = "alias_or",
            hasApiKey = true
        )
        val gemini = ProviderProfileEntity(
            id = "g1",
            name = "Gemini",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = true,
            isDefault = false,
            keyAlias = "alias_g",
            hasApiKey = true
        )
        val deepSeek = ProviderProfileEntity(
            id = "ds1",
            name = "DeepSeek",
            tabType = "DIRECT",
            vendor = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            protocol = "openai_compat",
            modelId = "deepseek-chat",
            isFreeModel = false,
            isDefault = false,
            keyAlias = "alias_ds",
            hasApiKey = true
        )
        val keys = mapOf(
            "alias_or" to "sk-or-test",
            "alias_g" to "AIza-test",
            "alias_ds" to "sk-ds-test"
        )

        // Active text-only + saved Gemini -> Bridged
        val bridged = SpeechSessionController.resolveVoiceBridge(
            activeProvider = openRouter,
            activeApiKey = "sk-or-test",
            savedProviders = listOf(openRouter, deepSeek, gemini),
            keyLookup = { keys[it.keyAlias] }
        )
        assertTrue("Expected Bridged, got $bridged", bridged is com.example.core.VoiceBridgeResolution.Bridged)
        val b = bridged as com.example.core.VoiceBridgeResolution.Bridged
        assertEquals("g1", b.voiceProvider.id)
        assertEquals("AIza-test", b.voiceApiKey)
        assertEquals("or1", b.chatProvider.id)

        // Active Gemini -> Direct
        val direct = SpeechSessionController.resolveVoiceBridge(
            activeProvider = gemini,
            activeApiKey = "AIza-test",
            savedProviders = listOf(gemini, openRouter),
            keyLookup = { keys[it.keyAlias] }
        )
        assertTrue("Expected Direct, got $direct", direct is com.example.core.VoiceBridgeResolution.Direct)

        // Only text-only providers saved -> Unavailable with exact message
        val unavailable = SpeechSessionController.resolveVoiceBridge(
            activeProvider = openRouter,
            activeApiKey = "sk-or-test",
            savedProviders = listOf(openRouter, deepSeek),
            keyLookup = { keys[it.keyAlias] }
        )
        assertTrue("Expected Unavailable, got $unavailable", unavailable is com.example.core.VoiceBridgeResolution.Unavailable)
        assertEquals(
            "Active provider is text-only. Add a Gemini or OpenAI key for AI Voice.",
            (unavailable as com.example.core.VoiceBridgeResolution.Unavailable).reason
        )
    }

    @Test
    fun `always on voice lock stays true across silence timeout HTTP 503 fallback and HTTP 429 cooldown until stopped`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        val gemini = ProviderProfileEntity(
            id = "g1",
            name = "Gemini",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = true,
            isDefault = true,
            keyAlias = "alias_g",
            hasApiKey = true
        )

        // 1. User taps reactor -> lock active
        controller.setUserVoiceSessionActiveForTest(true)
        assertTrue(controller.isUserVoiceSessionActive.value)

        // 2. Silence timeout while active -> stays silently in LISTENING and keeps lock true
        controller.recoverFromStalledState(SessionVisualState.LISTENING)
        assertTrue(controller.isUserVoiceSessionActive.value)
        assertEquals(SessionVisualState.LISTENING, controller.state.value)
        assertNull(controller.lastError.value)

        // 3. HTTP 503 auto-fallback retries across Gemini model chain and succeeds
        val triedModels = mutableListOf<String>()
        val dummyWav = java.io.File.createTempFile("jarvis_test", ".wav").apply {
            writeBytes(ByteArray(100))
        }
        val (ok503, text503) = try {
            controller.generateAudioReplyViaGeminiWithFallback(
                provider = gemini,
                apiKey = "AIza-test",
                wavFile = dummyWav
            ) { modelId ->
                triedModels.add(modelId)
                if (triedModels.size == 1) 503 to """{"error":{"message":"high demand"}}"""
                else 200 to "Fallback model reply!"
            }
        } finally {
            dummyWav.delete()
        }
        assertTrue(ok503)
        assertEquals("Fallback model reply!", text503)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.0-flash"), triedModels)
        assertTrue(controller.isUserVoiceSessionActive.value)

        // 4. HTTP 429 retry keeps lock true, displays calm amber pill, and resumes without 15s lockout
        var resumed = false
        controller.handleRateLimitCooldownAndResume(
            provider = gemini,
            apiKey = "AIza-test",
            cooldownMs = 0L,
            onResume = { resumed = true }
        )
        assertTrue(controller.isUserVoiceSessionActive.value)
        assertTrue(controller.transientStatusMessage.value?.contains("API busy", ignoreCase = true) == true)
        assertTrue("Expected immediate resume without 15s lockout", resumed)
        assertTrue(controller.isUserVoiceSessionActive.value)

        // 5. Explicit user stop clears lock cleanly
        controller.endSession(stopService = false)
        assertTrue(!controller.isUserVoiceSessionActive.value)
        assertEquals(SessionVisualState.ENDED, controller.state.value)

        controller.release()
    }

    @Test
    fun `conversation memory retains last 16 turns for live and fast audio context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        val turns = (1..20).map { i -> (if (i % 2 == 1) "user" else "assistant") to "Message $i" }
        controller.updateConversationMemory(turns)
        val snapshot = controller.getConversationMemorySnapshot()
        assertEquals(16, snapshot.size)
        assertEquals("Message 5", snapshot.first().second)
        assertEquals("Message 20", snapshot.last().second)
        val block = controller.buildConversationMemoryPromptBlock()
        assertTrue(block.contains("Message 20"))
        assertTrue(block.contains("User:") && block.contains("JARVIS:"))
        controller.release()
    }

    @Test
    fun `locked liveVoiceModelId is never overwritten or cleared by verification merge`() {
        val lockedState = com.example.data.prefs.JarvisSettings(
            chatModelId = "gemini-2.5-flash",
            voiceLiveModelId = "gemini-2.5-flash-native-audio-latest",
            liveVoiceModelId = "gemini-2.5-flash-native-audio-latest",
            liveVoiceModelLocked = true,
            chatModelVerified = true,
            voiceModelVerified = true,
            voiceModelFree = true
        )
        val failingSlot = com.example.core.VerifiedSlotResult(
            modelId = "",
            verified = false,
            isFree = false,
            detail = "Probe failed"
        )
        val report = com.example.core.AutoVerifyReport(
            ok = false,
            message = "Failed",
            discoveredModels = emptyList(),
            chat = failingSlot,
            voice = com.example.core.VerifiedSlotResult("gemini-2.0-flash-live-001", true, true, "Different model"),
            image = failingSlot,
            video = failingSlot
        )
        val merged = com.example.ui.vm.SettingsViewModel.mergeVerifyReportWithStickyState(
            current = lockedState,
            report = report,
            sameKeyAndEndpoint = false
        )
        assertEquals("gemini-2.5-flash-native-audio-latest", merged.liveVoiceModelId)
        assertEquals("gemini-2.5-flash-native-audio-latest", merged.voiceLiveModelId)
        assertTrue(merged.liveVoiceModelLocked)
        assertTrue(merged.voiceModelVerified)
    }

    @Test
    fun `provider test timeouts meet mobile network floor`() {
        assertTrue(com.example.core.AiProviderClient.PROVIDER_TEST_CONNECT_TIMEOUT_SECONDS >= 20L)
        assertTrue(com.example.core.AiProviderClient.PROVIDER_TEST_READ_TIMEOUT_SECONDS >= 30L)
        assertTrue(com.example.core.AiProviderClient.PROVIDER_TEST_WRITE_TIMEOUT_SECONDS >= 25L)
        assertTrue(com.example.core.AiProviderClient.PROVIDER_TEST_CALL_TIMEOUT_SECONDS >= 35L)
    }

    @Test
    fun `gemini live setup payload includes audio modality server vad transcriptions and all 7 tools`() {
        val payload = com.example.core.GeminiLiveVoiceClient.buildGeminiLiveSetupPayload(
            modelId = "gemini-2.5-flash-native-audio-latest",
            voiceName = "Kore"
        )
        val setup = payload.getJSONObject("setup")
        assertEquals("models/gemini-2.5-flash-native-audio-latest", setup.getString("model"))

        val genCfg = setup.getJSONObject("generationConfig")
        val modalities = genCfg.getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))

        val vad = setup.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
        assertEquals(false, vad.getBoolean("disabled"))
        assertEquals("END_SENSITIVITY_LOW", vad.getString("endOfSpeechSensitivity"))
        assertEquals(1700, vad.getInt("silenceDurationMs"))
        assertEquals(300, vad.getInt("prefixPaddingMs"))

        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))

        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        val expected = setOf(
            "open_app",
            "universal_app_automation",
            "phone_control",
            "make_ai_call",
            "web_search",
            "generate_image",
            "notes_and_tasks"
        )
        assertEquals(expected, names)

        val toolResp = com.example.core.GeminiLiveVoiceClient.buildToolResponsePayload(
            callId = "call_42",
            toolName = "open_app",
            resultText = "Opened YouTube"
        )
        val fr = toolResp.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("call_42", fr.getString("id"))
        assertEquals("open_app", fr.getString("name"))
        assertEquals("Opened YouTube", fr.getJSONObject("response").getString("result"))
    }

    @Test
    fun `voice transcripts mirror both user and assistant turns into shared chat thread and memory`() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<JarvisApp>()
        val vm = com.example.ui.vm.ChatSessionViewModel(app)
        val beforeCount = app.dao.getAllMessagesOnce().size

        val userMsgId = vm.mirrorVoiceMessageToChat("user", "YouTube khol do", toolName = "Live Voice")
        val assistantMsgId = vm.mirrorVoiceMessageToChat("assistant", "YouTube open kar diya.", toolName = "Live Voice")

        assertTrue(!userMsgId.isNullOrBlank())
        assertTrue(!assistantMsgId.isNullOrBlank())

        val allAfter = app.dao.getAllMessagesOnce()
        assertEquals(beforeCount + 2, allAfter.size)
        val u = allAfter.first { it.id == userMsgId }
        val a = allAfter.first { it.id == assistantMsgId }
        assertEquals("user", u.role)
        assertEquals("VOICE", u.sourceMode)
        assertEquals("YouTube khol do", u.content)
        assertEquals("assistant", a.role)
        assertEquals("VOICE", a.sourceMode)
        assertEquals("YouTube open kar diya.", a.content)

        val mem = app.speechController.getConversationMemorySnapshot()
        assertTrue(mem.any { it.first == "user" && it.second == "YouTube khol do" })
        assertTrue(mem.any { it.first == "assistant" && it.second == "YouTube open kar diya." })
    }
}
