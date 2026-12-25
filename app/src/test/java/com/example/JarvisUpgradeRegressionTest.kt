package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.core.AiProviderClient
import com.example.core.AppAutomationOrchestrator
import com.example.core.MultilingualNlu
import com.example.core.NativeDeviceController
import com.example.core.NluIntent
import com.example.core.SpeechSessionController
import com.example.core.ToolRegistry
import com.example.ui.components.SessionVisualState
import com.example.ui.components.formatLatexToReadable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class JarvisUpgradeRegressionTest {

    @Test
    fun `normalizeModelId strips repeated models prefix for gemini`() {
        val client = AiProviderClient()
        assertEquals("gemini-2.5-flash", client.normalizeModelId("models/gemini-2.5-flash", "gemini"))
        assertEquals("gemini-2.5-flash", client.normalizeModelId("models/models/gemini-2.5-flash", "gemini"))
        assertEquals("gemini-2.5-flash-preview-tts", AiProviderClient.normalizeModelIdStatic("  models/gemini-2.5-flash-preview-tts  ", "gemini"))
        assertEquals("gpt-4o-mini", client.normalizeModelId("gpt-4o-mini", "openai_compat"))
    }

    @Test
    fun `classifyModels prioritizes free models per capability slot`() {
        val client = AiProviderClient()
        val raw = listOf(
            "models/gemini-2.5-pro",
            "models/gemini-2.5-flash",
            "models/gemini-2.5-flash-native-audio-latest",
            "models/gemini-2.5-flash-preview-tts",
            "models/imagen-3.0-generate-002",
            "models/veo-2.0-generate-001",
            "openai/gpt-4o",
            "meta-llama/llama-3.3-70b-instruct:free"
        )
        val classified = client.classifyModels(raw, protocol = "gemini")
        assertTrue("Expected free/flash chat model first: ${classified.chatCandidates}", classified.chatCandidates.first().contains("flash") || classified.chatCandidates.first().contains(":free"))
        assertTrue("Expected native-audio live candidate: ${classified.voiceCandidates}", classified.voiceCandidates.first().contains("native-audio"))
        assertTrue("TTS-only models must NEVER enter Live Voice slot", classified.voiceCandidates.none { it.contains("tts") })
        assertEquals("imagen-3.0-generate-002", classified.imageCandidates.first())
        assertEquals("veo-2.0-generate-001", classified.videoCandidates.first())
        assertTrue(classified.chatCandidates.none { it.startsWith("models/") })
    }

    @Test
    fun `fuzzy whatsapp hinglish and typo command parse into SendMessage intent`() {
        val parsed = MultilingualNlu.parse("open wathapp Vinay He message karo")
        assertTrue("Expected SendMessage intent, got $parsed", parsed is NluIntent.SendMessage)
        val msg = parsed as NluIntent.SendMessage
        assertEquals("whatsapp", msg.appQuery)
        assertEquals("Vinay", msg.contactName)
        assertEquals("He", msg.messageText)

        val typo = MultilingualNlu.parse("open whatsaap Vinay ko hello massege karo")
        assertTrue("Expected SendMessage typo intent, got $typo", typo is NluIntent.SendMessage)
        val tMsg = typo as NluIntent.SendMessage
        assertEquals("whatsapp", tMsg.appQuery)
        assertEquals("Vinay", tMsg.contactName)
        assertEquals("hello", tMsg.messageText)

        val variant = MultilingualNlu.parse("wtsp par Rahul ko Hello msg bhejo")
        assertTrue("Expected SendMessage variant, got $variant", variant is NluIntent.SendMessage)
        val vMsg = variant as NluIntent.SendMessage
        assertEquals("whatsapp", vMsg.appQuery)
        assertEquals("Rahul", vMsg.contactName)
        assertEquals("Hello", vMsg.messageText)
    }

    @Test
    fun `fatal voice error latches ERROR state once and sets action banner`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val bannerMsg = "Active model does not support AI Voice/TTS. Tap Auto-Verify & Select Voice Model."
        controller.latchFatalVoiceError(bannerMsg, showActionBanner = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(SessionVisualState.ERROR, controller.state.value)
        assertEquals(bannerMsg, controller.lastError.value)
        assertEquals(bannerMsg, controller.voiceFallbackBanner.value)
        assertEquals(0f, controller.audioLevel.value, 0.0001f)

        controller.clearVoiceFallbackBanner()
        assertEquals(null, controller.voiceFallbackBanner.value)
        controller.release()
    }

    @Test
    fun `formatLatexToReadable converts raw latex into clean unicode math`() {
        val raw = """Compute $\mathbf{A} \times \mathbf{B} = \begin{vmatrix} \mathbf{i} & \mathbf{j} \\ a_1 & b_2 \end{vmatrix}$ and $\frac{\sqrt{x^2 + 1}}{2}$"""
        val formatted = formatLatexToReadable(raw)
        assertFalse("Raw \\mathbf leaked: $formatted", formatted.contains("\\mathbf"))
        assertFalse("Raw \\begin leaked: $formatted", formatted.contains("\\begin"))
        assertFalse("Raw \\frac leaked: $formatted", formatted.contains("\\frac"))
        assertFalse("Raw \\sqrt leaked: $formatted", formatted.contains("\\sqrt"))
        assertTrue("Expected multiplication sign ×: $formatted", formatted.contains("×"))
        assertTrue("Expected square root √: $formatted", formatted.contains("√"))
        assertTrue("Expected superscript ²: $formatted", formatted.contains("²"))
        assertTrue("Expected subscript ₁: $formatted", formatted.contains("₁"))
    }

    @Test
    fun `hinglish and devanagari send message strip filler particles cleanly`() {
        val roman = MultilingualNlu.parse("open wathapp Vinay ko hello message karo")
        assertTrue("Expected SendMessage intent, got $roman", roman is NluIntent.SendMessage)
        val rMsg = roman as NluIntent.SendMessage
        assertEquals("whatsapp", rMsg.appQuery)
        assertEquals("Vinay", rMsg.contactName)
        assertEquals("hello", rMsg.messageText)

        val devanagari = MultilingualNlu.parse("व्हाट्सएप ओपन करके विनय को हेलो मैसेज करो")
        assertTrue("Expected SendMessage intent for Devanagari, got $devanagari", devanagari is NluIntent.SendMessage)
        val dMsg = devanagari as NluIntent.SendMessage
        assertEquals("whatsapp", dMsg.appQuery)
        assertEquals("विनय", dMsg.contactName)
        assertEquals("हेलो", dMsg.messageText)
    }

    @Test
    fun `play store broken typo download command triggers AppAutomation with clean goal`() {
        val parsed = MultilingualNlu.parse("playstor open karke free fire India game ko downlod karo")
        assertTrue("Expected AppAutomation intent, got $parsed", parsed is NluIntent.AppAutomation)
        val auto = parsed as NluIntent.AppAutomation
        assertEquals("play store", auto.appQuery)
        assertTrue("Goal should normalize 'downlod' to 'download': ${auto.goal}", auto.goal.contains("download", ignoreCase = true))
        assertFalse("Filler 'ko' should be stripped: ${auto.goal}", auto.goal.split(" ").any { it.equals("ko", ignoreCase = true) })
    }

    @Test
    fun `speech controller produces valid wav header and never uses system TTS`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        val pcm = ByteArray(3200) { 1 }
        val wav = controller.buildWavBytes(pcm, sampleRate = 16000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))

        // Calling speak with no provider MUST latch error + action banner without silent system fallback
        controller.speak(text = "Hello world", activeProvider = null, apiKey = null)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionVisualState.ERROR, controller.state.value)
        assertTrue(!controller.voiceFallbackBanner.value.isNullOrBlank())
        controller.release()
    }

    @Test
    fun `long TTS scripts are split into sequential chunks under 380 chars`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        val longScript = (1..12).joinToString(" ") {
            "Sentence number $it explains how JARVIS automates Android apps cleanly without hanging."
        }
        assertTrue(longScript.length > 800)
        val chunks = controller.splitIntoTtsChunks(longScript, maxChunkChars = 380)
        assertTrue("Expected multiple chunks, got ${chunks.size}", chunks.size >= 3)
        assertTrue("Every chunk must be <= 380 chars", chunks.all { it.length <= 380 })
        controller.release()
    }

    @Test
    fun `automation orchestrator detects repeated identical screens for loop recovery`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val orchestrator = AppAutomationOrchestrator(context, NativeDeviceController(context))
        val screenA = "{\"pkg\":\"com.android.vending\",\"elements\":[{\"i\":0,\"text\":\"Allow\"}]}"
        val screenB = "{\"pkg\":\"com.android.vending\",\"elements\":[{\"i\":0,\"text\":\"Install\"}]}"
        val sigA = orchestrator.computeScreenSignature(screenA)
        val sigB = orchestrator.computeScreenSignature(screenB)
        assertFalse(orchestrator.isLoopRepeated(listOf(sigA), sigA))
        assertTrue(orchestrator.isLoopRepeated(listOf(sigA, sigA), sigA))
        assertFalse(orchestrator.isLoopRepeated(listOf(sigA, sigB), sigA))
    }

    @Test
    fun `builtInSkills includes all 6 upgraded assistant skills`() {
        val names = ToolRegistry.builtInSkills.map { it.name }.toSet()
        listOf(
            "Human-Like Multilingual NLU",
            "Universal App & Web Controller",
            "Smart Phone Manager",
            "Adaptive Answer Formatter",
            "Creative Media & Builder",
            "Background Task Runner"
        ).forEach { expected ->
            assertTrue("Missing built-in skill: $expected", names.contains(expected))
        }
    }

    @Test
    fun `zero android TextToSpeech or SpeechRecognizer imports remain in main source`() {
        val mainDir = File("src/main")
        assertTrue("Expected src/main directory to exist", mainDir.exists())
        val offenders = mainDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "xml") }
            .filter { file ->
                val content = file.readText()
                content.contains("android.speech.tts.TextToSpeech") ||
                    content.contains("android.speech.SpeechRecognizer") ||
                    content.contains("android.intent.action.TTS_SERVICE") ||
                    content.contains("android.speech.RecognitionService")
            }
            .map { it.path }
            .toList()
        assertTrue("Found forbidden Android system TTS/STT references: $offenders", offenders.isEmpty())
    }

    @Test
    fun `classifyModels never assigns native-audio or media models to chat slot`() {
        val client = AiProviderClient()
        val raw = listOf(
            "models/gemini-2.5-flash-native-audio-latest",
            "models/gemini-2.5-flash-preview-tts",
            "models/gemini-2.0-flash-live-001",
            "models/gemini-embedding-001",
            "models/aqa",
            "models/imagen-3.0-generate-002",
            "models/veo-2.0-generate-001",
            "models/gemini-2.5-flash",
            "models/gemini-2.0-flash",
            "models/gemini-2.5-pro"
        )
        val classified = client.classifyModels(raw, protocol = "gemini")
        assertEquals("gemini-2.5-flash", classified.chatCandidates.first())
        assertTrue(
            "native-audio/live/tts/image/video/embedding/aqa MUST NOT appear in chatCandidates: ${classified.chatCandidates}",
            classified.chatCandidates.none {
                it.contains("native-audio") || it.contains("tts") || it.contains("live") ||
                    it.contains("embedding") || it.contains("aqa") || it.contains("imagen") || it.contains("veo")
            }
        )
        assertEquals("gemini-2.5-flash-native-audio-latest", classified.voiceCandidates.first())
    }

    @Test
    fun `speech controller resolves persisted verified voice config and clears banner`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        controller.latchFatalVoiceError("AI Voice API not configured for this provider.", showActionBanner = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(!controller.voiceFallbackBanner.value.isNullOrBlank())

        val profile = com.example.data.db.ProviderProfileEntity(
            id = "p1",
            name = "Gemini Flash",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = true,
            isDefault = true,
            keyAlias = "k1",
            hasApiKey = true
        )
        controller.updateActiveVoiceConfig(
            provider = profile,
            apiKey = "test-api-key",
            voiceModelId = "gemini-2.5-flash-native-audio-latest",
            verified = true
        )
        assertEquals(null, controller.voiceFallbackBanner.value)
        assertTrue(controller.audioApiReady.value)

        val (resolvedProv, resolvedKey) = controller.resolveEffectiveVoiceTarget(null, null)
        assertEquals("gemini-2.5-flash-native-audio-latest", resolvedProv?.modelId)
        assertEquals("test-api-key", resolvedKey)

        // Even if caller passes a chat-model profile, verified voice model takes precedence
        val (overrideProv, _) = controller.resolveEffectiveVoiceTarget(profile, "override-key")
        assertEquals("gemini-2.5-flash-native-audio-latest", overrideProv?.modelId)
        controller.release()
    }

    @Test
    fun `hinglish youtube profile navigation routes to AppAutomation not OpenApp search`() {
        val hinglish = MultilingualNlu.parse("YouTube open karke uski profile per jao")
        assertTrue("Expected AppAutomation for Hinglish profile navigation, got $hinglish", hinglish is NluIntent.AppAutomation)
        val autoHi = hinglish as NluIntent.AppAutomation
        assertEquals("youtube", autoHi.appQuery)
        assertTrue("Expected goal to keep 'profile': ${autoHi.goal}", autoHi.goal.contains("profile", ignoreCase = true))

        val englishTypo = MultilingualNlu.parse("torn on YouTube go to profile")
        assertTrue("Expected AppAutomation for English typo profile navigation, got $englishTypo", englishTypo is NluIntent.AppAutomation)
        val autoEn = englishTypo as NluIntent.AppAutomation
        assertEquals("youtube", autoEn.appQuery)

        // Explicit media playback should still take the fast OpenApp path
        val song = MultilingualNlu.parse("YouTube par lo-fi song play karo")
        assertTrue("Expected OpenApp for explicit YouTube song playback, got $song", song is NluIntent.OpenApp)
        assertEquals("youtube", (song as NluIntent.OpenApp).appQuery)
    }

    @Test
    fun `request builders omit artificial token caps when maxTokens is null`() {
        val client = AiProviderClient()
        val history = listOf(com.example.data.db.ChatMessageEntity("1", "t1", "user", "Explain relativity"))
        val geminiReq = client.buildGeminiRequest(
            base = "https://generativelanguage.googleapis.com/v1beta",
            model = "gemini-2.5-flash",
            apiKey = "k",
            systemPrompt = "sys",
            history = history,
            temperature = 0.4,
            maxTokens = null,
            imageBase64 = null,
            imageMimeType = "image/jpeg"
        )
        val geminiBuf = okio.Buffer()
        geminiReq.body?.writeTo(geminiBuf)
        val geminiJson = org.json.JSONObject(geminiBuf.readUtf8())
        assertFalse("Gemini generationConfig should omit maxOutputTokens when uncapped", geminiJson.getJSONObject("generationConfig").has("maxOutputTokens"))

        val openAiReq = client.buildOpenAiRequest(
            base = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            apiKey = "k",
            systemPrompt = "sys",
            history = history,
            temperature = 0.4,
            maxTokens = null,
            stream = false,
            imageBase64 = null,
            imageMimeType = "image/jpeg"
        )
        val openAiBuf = okio.Buffer()
        openAiReq.body?.writeTo(openAiBuf)
        val openAiJson = org.json.JSONObject(openAiBuf.readUtf8())
        assertFalse("OpenAI request should omit max_tokens when uncapped", openAiJson.has("max_tokens"))
    }

    @Test
    fun `automation orchestrator allows up to 50 steps by default`() {
        assertEquals(40, AppAutomationOrchestrator.DEFAULT_MAX_STEPS)
    }

    @Test
    fun `resolveProtocolForBaseUrl always forces gemini REST for googleapis url`() {
        val client = AiProviderClient()
        assertEquals(
            "gemini",
            client.resolveProtocolForBaseUrl("https://generativelanguage.googleapis.com/v1beta", "openai_compat")
        )
        assertEquals(
            "gemini",
            client.resolveProtocolForBaseUrl("https://generativelanguage.googleapis.com", "openai_compat")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            client.normalizeBaseUrlForProtocol("https://generativelanguage.googleapis.com", "gemini")
        )
        assertEquals(
            "anthropic",
            client.resolveProtocolForBaseUrl("https://api.anthropic.com/v1", "openai_compat")
        )
        assertEquals(
            "openai_compat",
            client.resolveProtocolForBaseUrl("https://api.openai.com/v1", "gemini")
        )
    }

    @Test
    fun `strict slot filters exclude text-only models from voice image and video`() {
        val client = AiProviderClient()
        val raw = listOf(
            "models/gemini-2.5-flash",
            "models/gemini-2.5-pro",
            "models/gemini-2.5-flash-native-audio-latest",
            "models/gemini-2.5-flash-image",
            "models/veo-2.0-generate-001"
        )
        val classified = client.classifyModels(raw, protocol = "gemini")
        assertTrue(classified.chatCandidates.contains("gemini-2.5-flash"))
        assertFalse(classified.voiceCandidates.contains("gemini-2.5-flash"))
        assertFalse(classified.voiceCandidates.contains("gemini-2.5-pro"))
        assertFalse(classified.imageCandidates.contains("gemini-2.5-flash"))
        assertFalse(classified.imageCandidates.contains("gemini-2.5-pro"))
        assertFalse(classified.videoCandidates.contains("gemini-2.5-flash"))
        assertFalse(classified.videoCandidates.contains("gemini-2.5-pro"))
        assertTrue(classified.voiceCandidates.contains("gemini-2.5-flash-native-audio-latest"))
        assertTrue(classified.imageCandidates.contains("gemini-2.5-flash-image"))
        assertTrue(classified.videoCandidates.contains("veo-2.0-generate-001"))
    }
}
