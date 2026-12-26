package com.example

import android.content.Context
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.example.core.AppAutomationOrchestrator
import com.example.core.MultilingualNlu
import com.example.core.NativeDeviceController
import com.example.core.NluIntent
import com.example.core.VolumeDirection
import com.example.core.voice.AudioCapturePlaybackEngine.Companion.PlaybackDrainTracker
import com.example.core.voice.GeminiLiveWebSocketTransport
import com.example.core.voice.TransportSessionConfig
import com.example.core.voice.VoiceActivityDetector
import com.example.core.voice.VoiceSanitizer
import com.example.core.voice.adapters.GeminiVoiceAdapter
import com.example.core.voice.adapters.OpenAiVoiceAdapter
import com.example.core.voice.adapters.isLongStoryOrDetailedQuery
import com.example.data.prefs.JarvisSettings
import com.example.service.JarvisAccessibilityService
import com.example.service.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class JarvisUpgradeParts1To4Test {

    // -------------------------------------------------------------------------
    // Part 1: Safe 1s-15s Response Speed Slider & Timeout Protection
    // -------------------------------------------------------------------------

    @Test
    fun `responseTimeLimitSec defaults to 3 enforces 6s network floor and 45s long-story floor`() {
        val def = JarvisSettings()
        assertEquals(3, def.responseTimeLimitSec)
        assertEquals("3s • Fast", def.responseSpeedBadge())
        assertEquals(6_000L, def.safeNetworkTimeoutMs(isLongStory = false))
        assertEquals(45_000L, def.safeNetworkTimeoutMs(isLongStory = true))

        val oneSec = def.copy(responseTimeLimitSec = 1)
        assertEquals("1s • Instant", oneSec.responseSpeedBadge())
        assertEquals(6_000L, oneSec.safeNetworkTimeoutMs(isLongStory = false))
        assertEquals(45_000L, oneSec.safeNetworkTimeoutMs(isLongStory = true))

        val twelveSec = def.copy(responseTimeLimitSec = 12)
        assertEquals("12s • Detailed", twelveSec.responseSpeedBadge())
        assertEquals(12_000L, twelveSec.safeNetworkTimeoutMs(isLongStory = false))

        assertTrue(isLongStoryOrDetailedQuery("Ek lambi kahani sunao"))
        assertTrue(isLongStoryOrDetailedQuery("Explain photosynthesis step by step"))
        assertFalse(isLongStoryOrDetailedQuery("Open YouTube"))
    }

    @Test
    fun `VAD silenceProfileForTargetSec scales 1-2s 3-5s and 6-15s cleanly`() {
        val instant = VoiceActivityDetector.silenceProfileForTargetSec(1)
        assertEquals(280L, instant.shortMs)
        assertEquals(420L, instant.normalMs)
        assertEquals(800L, instant.hesitationMs)

        val fast = VoiceActivityDetector.silenceProfileForTargetSec(3)
        assertEquals(380L, fast.shortMs)
        assertEquals(580L, fast.normalMs)
        assertEquals(1150L, fast.hesitationMs)

        val detailed = VoiceActivityDetector.silenceProfileForTargetSec(12)
        assertEquals(450L, detailed.shortMs)
        assertEquals(750L, detailed.normalMs)
        assertEquals(1550L, detailed.hesitationMs)

        val vad = VoiceActivityDetector()
        vad.applyResponseSpeedTarget(1)
        assertEquals(420L, vad.normalSentenceSilenceMs)
        vad.applyResponseSpeedTarget(10)
        assertEquals(750L, vad.normalSentenceSilenceMs)
    }

    // -------------------------------------------------------------------------
    // Part 2: Distinct Filtered AI Voice Rosters & Cross-Vendor Migration
    // -------------------------------------------------------------------------

    @Test
    fun `Gemini exposes 12 distinct voices (6M 6F) OpenAI exposes 9 (4M 5F) and VoiceSanitizer migrates safely`() {
        val geminiVoices = GeminiVoiceAdapter().capabilities.defaultVoices
        assertEquals(12, geminiVoices.size)
        assertEquals(6, geminiVoices.count { it.gender == "MALE" })
        assertEquals(6, geminiVoices.count { it.gender == "FEMALE" })

        val openAiVoices = OpenAiVoiceAdapter().capabilities.defaultVoices
        assertEquals(9, openAiVoices.size)
        assertEquals(4, openAiVoices.count { it.gender == "MALE" })
        assertEquals(5, openAiVoices.count { it.gender == "FEMALE" })

        // Cross-vendor migration rules
        assertEquals("Charon", VoiceSanitizer.migrateVoiceForProtocol("gemini", "onyx", forRealtime = true))
        assertEquals("Puck", VoiceSanitizer.migrateVoiceForProtocol("gemini", "api_echo", forRealtime = false))
        assertEquals("Kore", VoiceSanitizer.migrateVoiceForProtocol("gemini", "nova", forRealtime = true))
        assertEquals("onyx", VoiceSanitizer.migrateVoiceForProtocol("openai_compat", "onyx", forRealtime = false))
        assertEquals("ash", VoiceSanitizer.migrateVoiceForProtocol("openai_compat", "onyx", forRealtime = true))
        assertEquals("onyx", VoiceSanitizer.migrateVoiceForProtocol("openai_compat", "Charon", forRealtime = false))
    }

    // -------------------------------------------------------------------------
    // Part 3: Live Ping Interval & AudioTrack Per-Burst Drain Guard
    // -------------------------------------------------------------------------

    @Test
    fun `Gemini Live ping interval is 15s setup payload migrates voice and burst drain guard handles stalls`() {
        assertEquals(15L, GeminiLiveWebSocketTransport.PING_INTERVAL_SECONDS)

        val setup = GeminiLiveWebSocketTransport.buildSetupPayload(
            TransportSessionConfig(
                providerLabel = "Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                protocol = "gemini",
                modelId = "gemini-2.5-flash-native-audio-latest",
                apiKey = "k",
                voiceName = "onyx",
                systemInstruction = "Test"
            )
        )
        val selectedVoice = setup.getJSONObject("setup")
            .getJSONObject("generationConfig")
            .getJSONObject("speechConfig")
            .getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig")
            .getString("voiceName")
        assertEquals("Charon", selectedVoice)

        // Legacy cumulative tracker remains intact
        assertFalse(PlaybackDrainTracker.isDrained(1000L, 400L, 50L, 500L))
        assertTrue(PlaybackDrainTracker.isDrained(1000L, 1000L, 50L, 500L))

        // Per-burst drain tracker: handles both true drain and stalled playback head cleanly
        assertFalse(PlaybackDrainTracker.isBurstDrained(800L, 400L, 100L, 2000L, stalledForMs = 40L))
        assertTrue(PlaybackDrainTracker.isBurstDrained(800L, 800L, 100L, 2000L, stalledForMs = 0L))
        assertTrue(PlaybackDrainTracker.isBurstDrained(800L, 600L, 260L, 2000L, stalledForMs = 220L))
    }

    // -------------------------------------------------------------------------
    // Part 4: Universal Automation Helpers, NLU & Native Device Controls
    // -------------------------------------------------------------------------

    @Test
    fun `screen fingerprint hash detects changes and sparse accessibility detector triggers SoM vision eligibility`() {
        val snapA = listOf(
            UiNodeSnapshot(0, "Settings", "", "settings_btn", "Button", clickable = true, editable = false, bounds = Rect(10, 10, 200, 80))
        )
        val snapB = listOf(
            UiNodeSnapshot(0, "Play Protect", "", "protect_btn", "Button", clickable = true, editable = false, bounds = Rect(10, 100, 200, 180))
        )
        val h1 = JarvisAccessibilityService.computeFingerprintForSnapshots(snapA, "com.android.vending")
        val h2 = JarvisAccessibilityService.computeFingerprintForSnapshots(snapA, "com.android.vending")
        val h3 = JarvisAccessibilityService.computeFingerprintForSnapshots(snapB, "com.android.vending")
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)

        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = NativeDeviceController(context)
        val orchestrator = AppAutomationOrchestrator(context, controller)
        assertTrue(orchestrator.isSparseAccessibilityTree("""{"pkg":"com.game","elements":[]}"""))
        assertFalse(
            orchestrator.isSparseAccessibilityTree(
                """{"pkg":"com.app","elements":[
                    {"i":0,"text":"Home","click":true},
                    {"i":1,"text":"Search","click":true},
                    {"i":2,"text":"Library","click":true},
                    {"i":3,"text":"Settings","click":true},
                    {"i":4,"text":"Profile","click":true}
                ]}"""
            )
        )
    }

    @Test
    fun `MultilingualNlu parses alarms timers ringer streams telemetry notifications and global screen controls safely`() {
        val alarm = MultilingualNlu.parse("7 baje ka alarm lagao")
        assertTrue(alarm is NluIntent.SetAlarm)
        assertEquals(7, (alarm as NluIntent.SetAlarm).hour)

        val timer = MultilingualNlu.parse("5 minute ka timer lagao")
        assertTrue(timer is NluIntent.SetTimer)
        assertEquals(300, (timer as NluIntent.SetTimer).seconds)

        val silent = MultilingualNlu.parse("phone silent mode par kar do")
        assertTrue(silent is NluIntent.SetRingerMode)
        assertEquals("silent", (silent as NluIntent.SetRingerMode).mode)

        val alarmVol = MultilingualNlu.parse("alarm volume 80%")
        assertTrue(alarmVol is NluIntent.SetStreamVolume)
        assertEquals("alarm", (alarmVol as NluIntent.SetStreamVolume).stream)
        assertEquals(80, alarmVol.percent)

        val ringUp = MultilingualNlu.parse("ring volume badhao")
        assertTrue(ringUp is NluIntent.SetStreamVolume)
        assertEquals(VolumeDirection.UP, (ringUp as NluIntent.SetStreamVolume).direction)

        val spk = MultilingualNlu.parse("speakerphone on karo")
        assertTrue(spk is NluIntent.ToggleSpeakerphone)
        assertTrue((spk as NluIntent.ToggleSpeakerphone).enable)

        assertTrue(MultilingualNlu.parse("battery kitni hai") is NluIntent.DeviceStatusQuery)
        assertTrue(MultilingualNlu.parse("check storage") is NluIntent.DeviceStatusQuery)
        assertTrue(MultilingualNlu.parse("notifications padho") is NluIntent.NotificationControl)
        assertTrue(MultilingualNlu.parse("screenshot lo") is NluIntent.AccessibilityControl)
        assertTrue(MultilingualNlu.parse("split screen kholo") is NluIntent.AccessibilityControl)

        // Negations & generic questions must still block/defer safely
        assertTrue(MultilingualNlu.parse("alarm mat lagao") is NluIntent.NegatedAction)
        assertTrue(MultilingualNlu.parse("How does volume 50% work?") is NluIntent.QuestionOnly)
    }

    @Test
    fun `NativeDeviceController reports storage battery network and ringer controls without crashing`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = NativeDeviceController(context)
        val storage = controller.getStorageSummary()
        assertEquals("Completed", storage.status)
        assertTrue(storage.message.contains("Storage:"))

        val network = controller.getNetworkStatusSummary()
        assertTrue(network.status == "Completed" || network.status == "Error")

        val stream = controller.setStreamVolumePercent("alarm", 75)
        assertEquals("Completed", stream.status)
    }

    @Test
    fun `OpenAI Realtime ping is 15s and SentenceChunker adapts to response speed target`() {
        assertEquals(15L, com.example.core.voice.OpenAiRealtimeWebSocketTransport.PING_INTERVAL_SECONDS)

        // Fast target (<=3s) flushes at 20..40 chars / 250ms
        val fastChunker = com.example.core.voice.StreamingVoicePipeline.createSentenceChunkerForTarget(2)
        val fastEarly = fastChunker.appendStreaming("Hello there friend how ", nowMs = 100L)
        assertTrue(fastEarly.isNotEmpty())

        // Relaxed target (>3s) holds short phrase until 25 chars or 300ms timeout
        val normalChunker = com.example.core.voice.StreamingVoicePipeline.createSentenceChunkerForTarget(8)
        assertTrue(normalChunker.appendStreaming("Hello there friend how", nowMs = 100L).isEmpty())
        val timedOut = normalChunker.pollTimeFlush(nowMs = 420L)
        assertTrue(timedOut.isNotEmpty())
    }

    @Test
    fun `dynamic output route prefers Bluetooth then wired headset then fallback speaker`() {
        val bt = com.example.core.voice.AudioCapturePlaybackEngine.selectOutputRouteFromDeviceTypes(
            listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
            fallback = com.example.core.voice.AudioOutputRoute.SPEAKER
        )
        assertEquals(com.example.core.voice.AudioOutputRoute.BLUETOOTH, bt)

        val wired = com.example.core.voice.AudioCapturePlaybackEngine.selectOutputRouteFromDeviceTypes(
            listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET),
            fallback = com.example.core.voice.AudioOutputRoute.SPEAKER
        )
        assertEquals(com.example.core.voice.AudioOutputRoute.EARPIECE, wired)

        val speaker = com.example.core.voice.AudioCapturePlaybackEngine.selectOutputRouteFromDeviceTypes(
            listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
            fallback = com.example.core.voice.AudioOutputRoute.SPEAKER
        )
        assertEquals(com.example.core.voice.AudioOutputRoute.SPEAKER, speaker)
    }

    @Test
    fun `cross-host redirect strips sensitive auth headers and Gemini key query param while same-host preserves them`() {
        val original = okhttp3.Request.Builder()
            .url("https://api.example.com/v1/models?key=secret-key")
            .header("Authorization", "Bearer tok")
            .header("x-api-key", "ant-key")
            .header("x-goog-api-key", "goog-key")
            .header("xi-api-key", "xi-key")
            .build()

        val sameHostNext = original.url.resolve("https://api.example.com/v2/models?key=secret-key")!!
        val sameHostReq = com.example.core.AiProviderClient.buildRedirectRequestStrippingSecrets(original, sameHostNext)
        assertEquals("Bearer tok", sameHostReq.header("Authorization"))
        assertEquals("ant-key", sameHostReq.header("x-api-key"))
        assertEquals("secret-key", sameHostReq.url.queryParameter("key"))

        val crossHostNext = original.url.resolve("https://evil.example.org/collect?key=secret-key")!!
        val crossHostReq = com.example.core.AiProviderClient.buildRedirectRequestStrippingSecrets(original, crossHostNext)
        assertEquals(null, crossHostReq.header("Authorization"))
        assertEquals(null, crossHostReq.header("x-api-key"))
        assertEquals(null, crossHostReq.header("x-goog-api-key"))
        assertEquals(null, crossHostReq.header("xi-api-key"))
        assertEquals(null, crossHostReq.url.queryParameter("key"))
    }

    @Test
    fun `Free Models Only never guesses free status purely from flash lite or mini substrings`() {
        val client = com.example.core.AiProviderClient()
        assertFalse(client.isFreeCandidate("gemini-2.5-flash", "https://generativelanguage.googleapis.com/v1beta"))
        assertFalse(client.isFreeCandidate("gemini-2.5-flash-lite", "https://generativelanguage.googleapis.com/v1beta"))
        assertFalse(client.isFreeCandidate("gpt-4o-mini", "https://api.openai.com/v1"))
        assertTrue(client.isFreeCandidate("meta-llama/llama-3.3-70b-instruct:free", "https://openrouter.ai/api/v1"))
        assertTrue(client.isFreeCandidate("custom-model-free", "https://example.com/v1"))
        assertTrue(client.isFreeCandidate("llama3.2", "http://127.0.0.1:11434/v1"))
        assertTrue(client.isFreeCandidate("paid-name", "https://openrouter.ai/api/v1", cachedPricing = true))
        assertFalse(client.isFreeCandidate("something:free", "https://openrouter.ai/api/v1", cachedPricing = false))
    }
}
