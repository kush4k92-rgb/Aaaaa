package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.core.AiProviderClient
import com.example.core.MultilingualNlu
import com.example.core.NluIntent
import com.example.core.SpeechSessionController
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
    fun `fuzzy whatsapp hinglish command parses into SendMessage intent`() {
        val parsed = MultilingualNlu.parse("open wathapp Vinay He message karo")
        assertTrue("Expected SendMessage intent, got $parsed", parsed is NluIntent.SendMessage)
        val msg = parsed as NluIntent.SendMessage
        assertEquals("whatsapp", msg.appQuery)
        assertEquals("Vinay", msg.contactName)
        assertEquals("He", msg.messageText)

        val variant = MultilingualNlu.parse("wtsp par Rahul ko Hello msg bhejo")
        assertTrue("Expected SendMessage variant, got $variant", variant is NluIntent.SendMessage)
        val vMsg = variant as NluIntent.SendMessage
        assertEquals("whatsapp", vMsg.appQuery)
        assertEquals("Rahul", vMsg.contactName)
        assertEquals("Hello", vMsg.messageText)
    }

    @Test
    fun `fatal voice error latches ERROR state once and sets fallback banner`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val bannerMsg = "Current model doesn't support AI Voice API. Select a Voice/TTS model in AI Providers or enable Offline Fallback."
        controller.latchFatalVoiceError(bannerMsg, showFallbackBanner = true)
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
    fun `play store download command triggers AppAutomation instead of LLM refusal`() {
        val parsed = MultilingualNlu.parse("Play Store open karke free fire India game ko download karo")
        assertTrue("Expected AppAutomation intent, got $parsed", parsed is NluIntent.AppAutomation)
        val auto = parsed as NluIntent.AppAutomation
        assertEquals("play store", auto.appQuery)
        assertTrue("Goal should mention free fire: ${auto.goal}", auto.goal.contains("free fire", ignoreCase = true))
        assertFalse("Filler 'ko' should be stripped: ${auto.goal}", auto.goal.split(" ").any { it.equals("ko", ignoreCase = true) })
    }

    @Test
    fun `speech controller never invokes system TTS when offline fallback is OFF`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, controller.systemTtsInitCount)
        assertEquals(0, controller.systemTtsInvokeCount)

        // Calling speak with no provider and useLocalFallbackOnly = false MUST NOT touch Android TTS
        controller.speak(
            text = "Hello world",
            activeProvider = null,
            apiKey = null,
            useLocalFallbackOnly = false
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, controller.systemTtsInitCount)
        assertEquals(0, controller.systemTtsInvokeCount)
        assertEquals(SessionVisualState.ERROR, controller.state.value)
        assertTrue(!controller.voiceFallbackBanner.value.isNullOrBlank())
        controller.release()
    }

    @Test
    fun `speech controller recovers cleanly from ERROR_CLIENT 5 and ERROR_RECOGNIZER_BUSY 8`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = SpeechSessionController(context)

        // First ERROR_CLIENT (5) triggers clean reset + single retry instead of stuck ERROR
        controller.handleRecognizerError(android.speech.SpeechRecognizer.ERROR_CLIENT, allowRetry = true)
        assertEquals(SessionVisualState.IDLE, controller.state.value)

        // Second ERROR_CLIENT (5) with retries exhausted leaves IDLE with user-friendly hint (not stuck red ERROR)
        controller.handleRecognizerError(android.speech.SpeechRecognizer.ERROR_CLIENT, allowRetry = false)
        assertEquals(SessionVisualState.IDLE, controller.state.value)
        assertTrue(controller.lastError.value?.contains("reset", ignoreCase = true) == true)

        controller.handleRecognizerError(android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY, allowRetry = false)
        assertEquals(SessionVisualState.IDLE, controller.state.value)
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
}
