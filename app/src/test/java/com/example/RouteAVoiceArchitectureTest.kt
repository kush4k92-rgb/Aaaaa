package com.example

import com.example.core.voice.AudioTransport
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.NativeSpeechToSpeechPipeline
import com.example.core.voice.ResolvedModelSlot
import com.example.core.voice.SentenceChunker
import com.example.core.voice.SlotResult
import com.example.core.voice.StreamingVoicePipeline
import com.example.core.voice.SynthesizedAudio
import com.example.core.voice.TransportEvent
import com.example.core.voice.TransportSessionConfig
import com.example.core.voice.VadSignal
import com.example.core.voice.VoiceActivityDetector
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceLatencyTracker
import com.example.core.voice.VoicePipelineMode
import com.example.core.voice.VoiceSessionOrchestrator
import com.example.core.voice.VoiceSessionState
import com.example.core.voice.VoiceSlotType
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.SettingsDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class RouteAVoiceArchitectureTest {

    private fun testProvider(id: String = "p1", name: String = "Gemini", protocol: String = "gemini") =
        ProviderProfileEntity(
            id = id,
            name = name,
            tabType = "DIRECT",
            vendor = name,
            baseUrl = if (protocol == "gemini") "https://generativelanguage.googleapis.com/v1beta" else "https://api.openai.com/v1",
            protocol = protocol,
            modelId = if (protocol == "gemini") "gemini-2.5-flash" else "gpt-4o",
            isFreeModel = false,
            isDefault = true,
            keyAlias = "alias_$id",
            hasApiKey = true
        )

    // -------------------------------------------------------------------------
    // 1. 4-Slot Persistence, Pipeline Mode & Non-Destructive Legacy Migration
    // -------------------------------------------------------------------------

    @Test
    fun `four independently locked slots and pipeline mode round-trip without overwriting locked slots`() {
        var s = JarvisSettings()
        assertEquals(VoicePipelineMode.NATIVE_SPEECH_TO_SPEECH.name, s.voicePipelineMode)
        assertFalse(s.liveVoiceSlot.isConfigured)
        assertFalse(s.sttSlot.isConfigured)
        assertFalse(s.aiBrainSlot.isConfigured)
        assertFalse(s.ttsSlot.isConfigured)

        // Lock all 4 slots across DIFFERENT providers independently
        s = s.withLockedSlot(VoiceSlotType.LIVE_VOICE, LockedModelSlot("prov_gemini", "gemini-2.5-flash-native-audio-latest"))
            .withLockedSlot(VoiceSlotType.STT, LockedModelSlot("prov_groq", "whisper-large-v3-turbo"))
            .withLockedSlot(VoiceSlotType.AI_BRAIN, LockedModelSlot("prov_openrouter", "anthropic/claude-sonnet-4"))
            .withLockedSlot(VoiceSlotType.TTS, LockedModelSlot("prov_openai", "gpt-4o-mini-tts"))
            .copy(voicePipelineMode = VoicePipelineMode.STREAMING_STT_BRAIN_TTS.name)

        assertEquals(VoicePipelineMode.STREAMING_STT_BRAIN_TTS.name, s.voicePipelineMode)
        assertEquals("prov_gemini", s.slotFor(VoiceSlotType.LIVE_VOICE).providerId)
        assertEquals("whisper-large-v3-turbo", s.slotFor(VoiceSlotType.STT).modelId)
        assertEquals("anthropic/claude-sonnet-4", s.slotFor(VoiceSlotType.AI_BRAIN).modelId)
        assertEquals("prov_openai", s.slotFor(VoiceSlotType.TTS).providerId)

        // Legacy migration MUST NOT overwrite any already-locked slot
        val migrated = SettingsDataStore.migrateLegacySlotsIfBlank(
            current = s,
            defaultProviderId = "prov_other",
            defaultProviderProtocol = "gemini",
            defaultProviderModelId = "gemini-2.0-flash"
        )
        assertEquals(s.liveVoiceSlot, migrated.liveVoiceSlot)
        assertEquals(s.sttSlot, migrated.sttSlot)
        assertEquals(s.aiBrainSlot, migrated.aiBrainSlot)
        assertEquals(s.ttsSlot, migrated.ttsSlot)

        // Legacy migration populates blank Live & Brain slots for existing users upgrading
        val legacyUser = JarvisSettings(
            chatModelId = "gemini-2.5-flash",
            liveVoiceModelId = "gemini-2.5-flash-native-audio-preview-09-2025"
        )
        val upgraded = SettingsDataStore.migrateLegacySlotsIfBlank(
            current = legacyUser,
            defaultProviderId = "prov_g",
            defaultProviderProtocol = "gemini",
            defaultProviderModelId = "gemini-2.5-flash"
        )
        assertEquals(LockedModelSlot("prov_g", "gemini-2.5-flash-native-audio-preview-09-2025"), upgraded.liveVoiceSlot)
        assertEquals(LockedModelSlot("prov_g", "gemini-2.5-flash"), upgraded.aiBrainSlot)
        assertFalse(upgraded.sttSlot.isConfigured)
        assertFalse(upgraded.ttsSlot.isConfigured)
    }

    // -------------------------------------------------------------------------
    // 2. Strict Lock Invariants (429 / 503 / 400 / 401 never retry, switch, or rotate)
    // -------------------------------------------------------------------------

    @Test
    fun `non-recoverable HTTP errors halt retries immediately and never switch models`() = runBlocking {
        val err429 = VoiceErrorParser.fromHttp(429, """{"error":{"message":"Quota hit"}}""", "Gemini", VoiceSlotType.LIVE_VOICE, "gemini-2.5-flash-native-audio-latest", "12")
        val err503 = VoiceErrorParser.fromHttp(503, """{"error":{"message":"Overloaded"}}""", "Gemini", VoiceSlotType.AI_BRAIN, "gemini-2.5-flash")
        val err400 = VoiceErrorParser.fromHttp(400, """{"error":{"message":"Invalid model"}}""", "OpenAI", VoiceSlotType.TTS, "bad-model")
        val err401 = VoiceErrorParser.fromHttp(401, """{"error":{"message":"Bad key"}}""", "OpenAI", VoiceSlotType.STT, "whisper-1")
        val errWs1008 = VoiceErrorParser.fromWebSocketClose(1008, "Model not supported", "Gemini", VoiceSlotType.LIVE_VOICE, "gemini-2.5-flash")

        assertTrue(err429 is VoiceError.QuotaExceeded && !err429.isRecoverable)
        assertTrue(err503 is VoiceError.ModelOverloaded && !err503.isRecoverable)
        assertTrue(err400 is VoiceError.EndpointIncompatible && !err400.isRecoverable)
        assertTrue(err401 is VoiceError.AuthenticationFailed && !err401.isRecoverable)
        assertTrue(errWs1008 is VoiceError.EndpointIncompatible && !errWs1008.isRecoverable)

        listOf(err429, err503, err400, err401, errWs1008).forEach { err ->
            assertFalse("Error must not expose raw JSON braces: ${err.userMessage}", err.userMessage.contains("{"))
            val starts = AtomicInteger(0)
            val stopped = AtomicInteger(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val orchestrator = VoiceSessionOrchestrator(
                ownScope = scope,
                reconnectBackoffMs = listOf(1L, 2L, 4L),
                maxReconnectAttempts = 3,
                connectingTimeoutMs = 0L,
                transcribingTimeoutMs = 0L,
                thinkingTimeoutMs = 0L,
                delayFn = { }
            )
            orchestrator.startSession(
                starter = { starts.incrementAndGet() },
                stopper = { stopped.incrementAndGet() }
            )
            assertEquals(1, starts.get())

            orchestrator.onError(err)

            assertEquals("Must NOT retry on $err", 1, starts.get())
            assertEquals(VoiceSessionState.ERROR, orchestrator.state.value)
            assertEquals(err, orchestrator.lastVoiceError.value)
            assertFalse("Session lock must stop on non-recoverable $err", orchestrator.isUserVoiceSessionActive.value)
            assertTrue(stopped.get() >= 1)
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 3. Same-Model Bounded Exponential Backoff Reconnection (1s, 2s, 4s; max 3)
    // -------------------------------------------------------------------------

    @Test
    fun `orchestrator reconnects exact same starter with 1s 2s 4s backoff and stops after 3 exhausted retries`() = runBlocking {
        assertEquals(listOf(1000L, 2000L, 4000L), VoiceSessionOrchestrator.DEFAULT_RECONNECT_BACKOFF_MS)
        assertEquals(3, VoiceSessionOrchestrator.DEFAULT_MAX_RECONNECT_ATTEMPTS)

        val recordedDelays = CopyOnWriteArrayList<Long>()
        val attempts = CopyOnWriteArrayList<Int>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val orchestrator = VoiceSessionOrchestrator(
            ownScope = scope,
            connectingTimeoutMs = 0L,
            transcribingTimeoutMs = 0L,
            thinkingTimeoutMs = 0L,
            delayFn = { ms -> recordedDelays.add(ms) }
        )

        orchestrator.startSession(
            starter = { attempt -> attempts.add(attempt) },
            stopper = { }
        )
        assertEquals(listOf(0), attempts)

        // Simulate 3 transient network drops -> expects 1000, 2000, 4000 delays
        val drop = VoiceError.NetworkDisconnected("Socket EOF")
        assertTrue(drop.isRecoverable)
        repeat(3) {
            orchestrator.onError(drop)
        }
        assertEquals(listOf(1000L, 2000L, 4000L), recordedDelays)
        assertEquals(listOf(0, 1, 2, 3), attempts)
        assertTrue(orchestrator.isUserVoiceSessionActive.value)

        // Recovery resets backoff counter to 1000ms
        orchestrator.onStateUpdate(VoiceSessionState.LISTENING)
        assertNull(orchestrator.lastVoiceError.value)
        orchestrator.onError(drop)
        assertEquals(1000L, recordedDelays.last())

        // 3 consecutive drops followed by a 4th exhausts bounded retries -> ERROR & inactive
        orchestrator.onError(drop)
        orchestrator.onError(drop)
        orchestrator.onError(drop)
        assertEquals(VoiceSessionState.ERROR, orchestrator.state.value)
        assertFalse(orchestrator.isUserVoiceSessionActive.value)
        assertTrue(orchestrator.lastVoiceError.value?.actionableReason?.contains("exhausted", ignoreCase = true) == true)

        // Fresh session stopped immediately by non-recoverable 401
        orchestrator.startSession(starter = { attempts.add(it) }, stopper = { })
        orchestrator.onError(VoiceError.AuthenticationFailed("Gemini", 401))
        assertEquals(VoiceSessionState.ERROR, orchestrator.state.value)
        assertFalse(orchestrator.isUserVoiceSessionActive.value)
        scope.cancel()
    }

    @Test
    fun `explicit stop cancels pending reconnection and transitions to STOPPED`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val orchestrator = VoiceSessionOrchestrator(
            ownScope = scope,
            connectingTimeoutMs = 0L,
            transcribingTimeoutMs = 0L,
            thinkingTimeoutMs = 0L,
            delayFn = { gate.await() }
        )
        orchestrator.startSession(
            starter = { attempts.incrementAndGet() },
            stopper = { }
        )
        delay(50)
        assertEquals(1, attempts.get())
        orchestrator.onError(VoiceError.NetworkDisconnected("Carrier drop"))
        assertEquals(VoiceSessionState.RECONNECTING, orchestrator.state.value)

        orchestrator.stop()
        gate.complete(Unit)
        delay(50)

        assertEquals(1, attempts.get())
        assertEquals(VoiceSessionState.STOPPED, orchestrator.state.value)
        assertFalse(orchestrator.isUserVoiceSessionActive.value)
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 4. Streaming STT -> AI Brain -> FIFO TTS Sentence Chunking & Barge-In
    // -------------------------------------------------------------------------

    @Test
    fun `sentence chunker splits cleanly on punctuation and Hindi danda while preserving decimals`() {
        val chunker = SentenceChunker(minClauseChars = 12)
        val out = mutableListOf<String>()
        out += chunker.append("Value of pi is 3.14 ")
        assertTrue("Must not split inside decimal 3.14: $out", out.isEmpty())

        out += chunker.append("approximately. Next line!\nनमस्ते दोस्त, कैसे हो।")
        out += chunker.flush()

        assertEquals(
            listOf(
                "Value of pi is 3.14 approximately.",
                "Next line!",
                "नमस्ते दोस्त, कैसे हो।"
            ),
            out
        )
    }

    @Test
    fun `streaming sentence chunker flushes first phrase within 35 to 60 chars or 500ms without clipping long replies`() {
        val chunker = SentenceChunker()
        // 1) Phrase >= 35..60 chars at word boundary flushes even before punctuation arrives
        val early = chunker.appendStreaming(
            "Here is the complete explanation about quantum tunneling ",
            nowMs = 1000L
        )
        assertEquals(1, early.size)
        assertTrue("First phrase must be <= 60 chars, was ${early[0].length}", early[0].length in 35..60)

        // 2) Short leading phrase flushes on 500ms timer poll
        val timerChunker = SentenceChunker()
        assertTrue(timerChunker.appendStreaming("Haan bilkul suno yaar", nowMs = 100L).isEmpty())
        assertTrue(timerChunker.pollTimeFlush(nowMs = 550L).isEmpty())
        val timedOut = timerChunker.pollTimeFlush(nowMs = 620L)
        assertEquals(1, timedOut.size)
        assertTrue(timedOut[0].startsWith("Haan"))

        // 3) Full 1,200+ char multi-sentence text is NEVER clipped at 500 chars
        val longReply = (1..15).joinToString(" ") { idx ->
            "Sentence number $idx explains the complete configuration step clearly without any truncation."
        }
        assertTrue(longReply.length > 1200)
        val fullChunker = SentenceChunker()
        val spokenChunks = fullChunker.append(longReply) + fullChunker.flush()
        assertEquals(longReply.length, spokenChunks.joinToString(" ").length)
    }

    @Test
    fun `streaming pipeline dispatches sentences to locked TTS slot in strict FIFO order`() = runBlocking {
        val dispatched = CopyOnWriteArrayList<String>()
        val ttsUsedModels = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val brainSlot = ResolvedModelSlot(VoiceSlotType.AI_BRAIN, testProvider("b1", "OpenRouter", "openai_compat"), "claude-sonnet-4", "sk-b")
        val ttsSlot = ResolvedModelSlot(VoiceSlotType.TTS, testProvider("t1", "OpenAI", "openai_compat"), "gpt-4o-mini-tts", "sk-t")

        val pipeline = StreamingVoicePipeline(
            brainOverride = { _, onToken ->
                onToken("Hello there! ")
                onToken("First sentence complete. ")
                onToken("Final reply is ready.")
                SlotResult.Success("Hello there! First sentence complete. Final reply is ready.")
            },
            ttsDispatcherOverride = { sentence, slot ->
                ttsUsedModels.add(slot.modelId)
                dispatched.add(sentence)
                SlotResult.Success(SynthesizedAudio(ByteArray(10), 24000))
            }
        )

        val err = pipeline.runStreamingTurn(
            userText = "Status?",
            brainSlot = brainSlot,
            ttsSlot = ttsSlot,
            voiceName = "nova",
            systemPrompt = "Be concise.",
            scope = scope
        )

        assertNull(err)
        assertEquals(
            listOf("Hello there!", "First sentence complete.", "Final reply is ready."),
            dispatched
        )
        assertTrue(ttsUsedModels.all { it == "gpt-4o-mini-tts" })
        scope.cancel()
    }

    @Test
    fun `streaming pipeline returns typed error without switching TTS slot when locked TTS fails with 429`() = runBlocking {
        val calledCount = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val brainSlot = ResolvedModelSlot(VoiceSlotType.AI_BRAIN, testProvider("b1"), "gemini-2.5-flash", "k1")
        val ttsSlot = ResolvedModelSlot(VoiceSlotType.TTS, testProvider("t1"), "gemini-2.5-flash-preview-tts", "k2")

        val pipeline = StreamingVoicePipeline(
            brainOverride = { _, onToken ->
                onToken("This first sentence triggers quota failure. ")
                onToken("This second sentence should not switch models.")
                SlotResult.Success("Done")
            },
            ttsDispatcherOverride = { _, _ ->
                calledCount.incrementAndGet()
                SlotResult.Failure(VoiceError.QuotaExceeded("Gemini"))
            }
        )

        val err = pipeline.runStreamingTurn(
            userText = "Speak",
            brainSlot = brainSlot,
            ttsSlot = ttsSlot,
            voiceName = "Kore",
            systemPrompt = "",
            scope = scope
        )

        assertNotNull(err)
        assertTrue(err is VoiceError.QuotaExceeded)
        assertEquals(1, calledCount.get())
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 5. Voice Activity Detector (Mid-Sentence Pause, Max Utterance, Barge-In)
    // -------------------------------------------------------------------------

    @Test
    fun `VAD preserves mid-sentence pauses commits at 1900ms silence ignores brief blips and enforces 180ms barge-in`() {
        val vad = VoiceActivityDetector(
            minSpeechMs = 240L,
            endOfSpeechSilenceMs = 1900L,
            maxUtteranceMs = 30_000L,
            bargeInHoldMs = 180L
        )

        // Start real speech for 500ms
        assertEquals(listOf(VadSignal.SpeechStart), vad.processFrame(0.25f, 0L, isAssistantSpeaking = false))
        assertTrue(vad.processFrame(0.25f, 500L, isAssistantSpeaking = false).isEmpty())

        // 1200ms mid-sentence pause (< 1900ms) -> MUST NOT commit
        assertTrue(vad.processFrame(0.01f, 1700L, isAssistantSpeaking = false).isEmpty())

        // Resume speaking and stop
        assertTrue(vad.processFrame(0.28f, 1900L, isAssistantSpeaking = false).isEmpty())

        // Silence reaches 1900ms -> commits SpeechEnd
        assertTrue(vad.processFrame(0.01f, 3700L, isAssistantSpeaking = false).isEmpty())
        assertEquals(listOf(VadSignal.SpeechEnd), vad.processFrame(0.01f, 3800L, isAssistantSpeaking = false))

        // Brief noise blip (< 240ms) -> discarded silently without SpeechEnd
        vad.processFrame(0.25f, 5000L, isAssistantSpeaking = false)
        vad.processFrame(0.25f, 5100L, isAssistantSpeaking = false)
        assertTrue(vad.processFrame(0.01f, 5650L, isAssistantSpeaking = false).isEmpty())
        assertFalse(vad.isSpeechActive)

        // Max utterance cap (30s) commits cleanly even during continuous speech
        vad.reset()
        vad.processFrame(0.30f, 0L, isAssistantSpeaking = false)
        assertEquals(listOf(VadSignal.SpeechEnd), vad.processFrame(0.30f, 30_000L, isAssistantSpeaking = false))

        // Barge-in during SPEAKING requires sustained >= 180ms speech
        vad.reset()
        assertTrue(vad.processFrame(0.35f, 10_000L, isAssistantSpeaking = true).isEmpty())
        assertTrue(vad.processFrame(0.35f, 10_120L, isAssistantSpeaking = true).isEmpty())
        assertEquals(listOf(VadSignal.BargeInDetected), vad.processFrame(0.35f, 10_180L, isAssistantSpeaking = true))
    }

    // -------------------------------------------------------------------------
    // 6. WebRTC-Ready AudioTransport Boundary & Tool Round-Trip
    // -------------------------------------------------------------------------

    private class FakeWebRtcReadyTransport : AudioTransport {
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
        override val events: Flow<TransportEvent> = _events.asSharedFlow()

        var connectedConfig: TransportSessionConfig? = null
        val toolResponses = CopyOnWriteArrayList<Triple<String, String, String>>()
        var cancelledCount = AtomicInteger(0)
        var disconnected = false
        val sentAudioSizes = CopyOnWriteArrayList<Int>()

        override suspend fun connect(config: TransportSessionConfig) {
            connectedConfig = config
            _events.emit(TransportEvent.Connected)
        }

        override suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int) {
            sentAudioSizes.add(pcm16.size)
        }

        override suspend fun signalEndOfUserTurn() {}

        override suspend fun sendToolResult(callId: String, name: String, resultJson: String) {
            toolResponses.add(Triple(callId, name, resultJson))
        }

        override suspend fun cancelCurrentResponse() {
            cancelledCount.incrementAndGet()
        }

        override suspend fun disconnect() {
            disconnected = true
        }

        suspend fun emitEvent(event: TransportEvent) {
            _events.emit(event)
        }
    }

    @Test
    fun `native speech-to-speech pipeline runs identically over fake AudioTransport with tool round-trip`() = runBlocking {
        val fake = FakeWebRtcReadyTransport()
        val states = CopyOnWriteArrayList<VoiceSessionState>()
        val userTranscripts = CopyOnWriteArrayList<String>()
        val assistantTranscripts = CopyOnWriteArrayList<String>()
        val receivedErrors = CopyOnWriteArrayList<VoiceError>()
        val toolInvoked = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val pipeline = NativeSpeechToSpeechPipeline(
            transport = fake,
            onStateChanged = { states.add(it) },
            onUserTranscript = { text, _ -> userTranscripts.add(text) },
            onAssistantTranscript = { text, _ -> assistantTranscripts.add(text) },
            toolCallHandler = { callId, name, args ->
                toolInvoked.complete("$callId:$name:${args["app"]}")
                "Opened ${args["app"]}"
            },
            onError = { receivedErrors.add(it) }
        )

        val cfg = TransportSessionConfig(
            providerLabel = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash-native-audio-latest",
            apiKey = "test-key",
            voiceName = "Kore",
            systemInstruction = "Test"
        )
        pipeline.start(config = cfg, scope = scope, skipAudioHardware = true)
        delay(50)

        assertEquals("gemini-2.5-flash-native-audio-latest", fake.connectedConfig?.modelId)
        assertTrue(states.contains(VoiceSessionState.READY))
        assertTrue(states.contains(VoiceSessionState.LISTENING))

        fake.emitEvent(TransportEvent.UserTranscript("Open YouTube", isFinal = true))
        fake.emitEvent(TransportEvent.ToolCall("call-1", "open_app", mapOf("app" to "YouTube")))
        fake.emitEvent(TransportEvent.AudioChunk(ByteArray(320), 24000))
        fake.emitEvent(TransportEvent.AssistantTranscript("Opening YouTube now.", isFinal = true))
        fake.emitEvent(TransportEvent.TurnComplete)

        assertEquals("call-1:open_app:YouTube", toolInvoked.await())
        delay(60)

        assertEquals(1, fake.toolResponses.size)
        assertEquals("call-1", fake.toolResponses[0].first)
        assertEquals("open_app", fake.toolResponses[0].second)
        assertTrue(fake.toolResponses[0].third.contains("Opened YouTube"))
        assertEquals(listOf("Open YouTube"), userTranscripts)
        assertEquals(listOf("Opening YouTube now."), assistantTranscripts)
        assertTrue(states.contains(VoiceSessionState.SPEAKING))

        // Barge-in cancels current transport response cleanly
        pipeline.bargeInInterrupt()
        assertEquals(1, fake.cancelledCount.get())

        // Transport errors surface without silent downgrade
        fake.emitEvent(TransportEvent.Error(VoiceError.QuotaExceeded("Gemini")))
        delay(40)
        assertEquals(1, receivedErrors.size)
        assertTrue(receivedErrors[0] is VoiceError.QuotaExceeded)

        pipeline.stop()
        assertTrue(fake.disconnected)
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 7. Monotonic Latency Tracker, P50/P95 & Generation Guard
    // -------------------------------------------------------------------------

    @Test
    fun `latency tracker computes monotonic breakdowns P50 P95 ceiling flag and ignores stale turns`() = runBlocking {
        var clockNs = 1_000_000_000L
        val tracker = VoiceLatencyTracker(nanoClock = { clockNs })

        // Turn 1: 1,200ms total
        val t1 = tracker.startTurn("STREAMING_STT_BRAIN_TTS", "OpenAI", "gpt-4o-mini", speechEndDetectionMs = 520L)
        clockNs += 180_000_000L
        tracker.markSttFinal(t1)
        clockNs += 320_000_000L
        tracker.markAiFirstToken(t1)
        clockNs += 550_000_000L
        tracker.markTtsFirstAudioByte(t1)
        clockNs += 150_000_000L
        val m1 = tracker.markFirstAudibleFrame(t1)
        assertNotNull(m1)
        assertEquals(520L, m1!!.speechEndDetectionMs)
        assertEquals(180L, m1.sttFinalizationMs)
        assertEquals(320L, m1.aiTimeToFirstTokenMs)
        assertEquals(550L, m1.ttsTimeToFirstAudioByteMs)
        assertEquals(150L, m1.audioPlaybackStartupMs)
        assertEquals(1200L, m1.totalTimeToFirstAudibleMs)
        assertFalse(m1.exceededCeiling)

        // Turn 2: 900ms total
        val t2 = tracker.startTurn("NATIVE_SPEECH_TO_SPEECH", "Gemini", "gemini-2.5-flash-native-audio-latest", 800L)
        clockNs += 900_000_000L
        tracker.markFirstAudibleFrame(t2)
        // Stale turn 1 update MUST be ignored
        assertNull(tracker.markFirstAudibleFrame(t1))

        // Turn 3: 5,400ms (> 5,000ms ceiling)
        val t3 = tracker.startTurn("STREAMING_STT_BRAIN_TTS", "Gemini", "gemini-2.5-flash", 800L)
        clockNs += 5_400_000_000L
        val m3 = tracker.markFirstAudibleFrame(t3)
        assertTrue(m3!!.exceededCeiling)

        val sum = tracker.summary.value
        assertEquals(3, sum.turnCount)
        assertEquals(1200L, sum.p50TotalMs)
        assertEquals(5400L, sum.p95TotalMs)
        assertEquals(1, sum.exceededCeilingCount)

        // Generation ID advances cleanly on barge-in and stop
        val fake = FakeWebRtcReadyTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val np = NativeSpeechToSpeechPipeline(transport = fake)
        np.start(
            TransportSessionConfig(
                providerLabel = "Gemini",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                protocol = "gemini",
                modelId = "gemini-2.5-flash-native-audio-latest",
                apiKey = "k",
                voiceName = "Kore",
                systemInstruction = "Test"
            ),
            scope = scope,
            skipAudioHardware = true
        )
        delay(30)
        val s1 = np.currentSessionGeneration
        val g1 = np.currentTurnGeneration
        np.bargeInInterrupt()
        assertTrue(np.currentTurnGeneration > g1)
        np.stop()
        assertTrue(np.currentSessionGeneration > s1)
        scope.cancel()
    }
}
