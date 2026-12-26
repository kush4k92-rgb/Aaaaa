package com.example

import com.example.core.SpeechSessionController
import com.example.core.voice.AudioTransport
import com.example.core.voice.GeminiLiveWebSocketTransport
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.NativeSpeechToSpeechPipeline
import com.example.core.voice.TransportEvent
import com.example.core.voice.TransportSessionConfig
import com.example.core.voice.VadSignal
import com.example.core.voice.VoiceActivityDetector
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceSessionOrchestrator
import com.example.core.voice.VoiceSessionState
import com.example.core.voice.VoiceSlotType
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiLiveHardenedFlowTest {

    private class ScriptedLiveTransport : AudioTransport {
        val mutableEvents = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
        override val events: Flow<TransportEvent> = mutableEvents.asSharedFlow()

        val connectCount = AtomicInteger(0)
        val turnCommitCount = AtomicInteger(0)
        val cancelCount = AtomicInteger(0)
        val toolResponses = CopyOnWriteArrayList<Triple<String, String, String>>()
        val sentAudioChunks = AtomicInteger(0)
        var lastConfig: TransportSessionConfig? = null

        override suspend fun connect(config: TransportSessionConfig) {
            lastConfig = config
            connectCount.incrementAndGet()
            mutableEvents.tryEmit(TransportEvent.Connected)
        }

        override suspend fun sendAudioChunk(pcm16: ByteArray, sampleRateHz: Int) {
            if (pcm16.isNotEmpty()) sentAudioChunks.incrementAndGet()
        }

        override suspend fun signalEndOfUserTurn() {
            turnCommitCount.incrementAndGet()
        }

        override suspend fun sendToolResult(callId: String, name: String, resultJson: String) {
            toolResponses.add(Triple(callId, name, resultJson))
        }

        override suspend fun cancelCurrentResponse() {
            cancelCount.incrementAndGet()
        }

        override suspend fun disconnect() {}
    }

    private fun sampleConfig(voiceName: String = "Charon", resumption: String? = null) =
        TransportSessionConfig(
            providerLabel = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = GeminiLiveWebSocketTransport.DEFAULT_GEMINI_LIVE_MODEL,
            apiKey = "test-key",
            voiceName = voiceName,
            systemInstruction = SpeechSessionController.buildLiveSystemInstruction("", "AUTO"),
            resumptionHandle = resumption
        )

    @Test
    fun threeConsecutiveLiveTurnsStayOnOneSocketAndResetVadBetweenTurns() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val transport = ScriptedLiveTransport()
            val vad = VoiceActivityDetector()
            val states = CopyOnWriteArrayList<VoiceSessionState>()
            val userTranscripts = CopyOnWriteArrayList<String>()
            val assistantTranscripts = CopyOnWriteArrayList<String>()

            // Calibrate noise floor slightly above default to ensure resetAfterAssistantTurn preserves it
            vad.processFrame(rmsLevel = 0.03f, nowMs = 100L, isAssistantSpeaking = false)
            val calibratedFloor = vad.noiseFloor

            val pipeline = NativeSpeechToSpeechPipeline(
                transport = transport,
                audioEngine = null,
                vad = vad,
                onStateChanged = { states.add(it) },
                onUserTranscript = { text, isFinal -> if (isFinal) userTranscripts.add(text) },
                onAssistantTranscript = { text, isFinal -> if (isFinal) assistantTranscripts.add(text) }
            )

            pipeline.start(
                config = sampleConfig(),
                scope = scope,
                skipAudioHardware = true,
                serverVadEnabled = true
            )
            delay(60L)
            assertEquals(1, transport.connectCount.get())
            assertTrue(states.contains(VoiceSessionState.LISTENING))

            for (turn in 1..3) {
                transport.mutableEvents.tryEmit(TransportEvent.UserTranscript("Turn $turn question", isFinal = true))
                transport.mutableEvents.tryEmit(TransportEvent.AudioChunk(ByteArray(4800) { 12 }, 24000))
                transport.mutableEvents.tryEmit(TransportEvent.AssistantTranscript("Turn $turn reply", isFinal = true))
                transport.mutableEvents.tryEmit(TransportEvent.TurnComplete)
                delay(40L)
                assertFalse("VAD must clear speech latch after turn $turn", vad.isSpeechActive)
                assertEquals("Noise floor must be preserved across turns", calibratedFloor, vad.noiseFloor, 0.0001f)
            }

            assertEquals("All 3 turns must reuse ONE persistent WebSocket", 1, transport.connectCount.get())
            assertEquals("Zero client-side turn commits when server VAD is enabled", 0, transport.turnCommitCount.get())
            assertEquals(listOf("Turn 1 question", "Turn 2 question", "Turn 3 question"), userTranscripts.toList())
            assertEquals(listOf("Turn 1 reply", "Turn 2 reply", "Turn 3 reply"), assistantTranscripts.toList())
            assertEquals(VoiceSessionState.LISTENING, states.last())
            assertEquals(3, states.count { it == VoiceSessionState.SPEAKING })

            pipeline.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun transportDecodesBothBinaryByteStringAndTextIncomingFrames() = runBlocking {
        val transport = GeminiLiveWebSocketTransport()
        val seen = CopyOnWriteArrayList<TransportEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = scope.launchCollect(transport.events) { seen.add(it) }
        try {
            // Binary ByteString frame for setupComplete
            transport.handleIncomingFrameForTest("""{"setupComplete":{}}""".encodeUtf8())
            assertTrue(transport.isSetupReady())

            // Text frame for sessionResumptionUpdate + inputTranscription
            transport.handleIncomingJson(
                """{"sessionResumptionUpdate":{"newHandle":"resume_abc_123","resumable":true}}"""
            )
            transport.handleIncomingJson(
                """{"serverContent":{"inputTranscription":{"text":"YouTube kholo"}}}"""
            )

            // Binary ByteString frame for PCM audio + outputTranscription + turnComplete
            val pcmB64 = Base64.getEncoder().encodeToString(ByteArray(1600) { 7 })
            transport.handleIncomingFrameForTest(
                """{"serverContent":{"outputTranscription":{"text":"YouTube khol diya."},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$pcmB64"}}]},"turnComplete":true}}""".encodeUtf8()
            )

            // Server VAD guard: calling signalEndOfUserTurn() must be a no-op when server VAD is active
            assertTrue(transport.isServerVadEnabled())
            transport.signalEndOfUserTurn()

            assertTrue(seen.any { it is TransportEvent.Connected })
            assertTrue(seen.any { it is TransportEvent.ResumptionHandle && it.handle == "resume_abc_123" && it.resumable })
            assertTrue(seen.any { it is TransportEvent.UserTranscript && it.isFinal && it.text == "YouTube kholo" })
            assertTrue(seen.any { it is TransportEvent.AssistantTranscript && it.isFinal && it.text == "YouTube khol diya." })
            assertTrue(seen.any { it is TransportEvent.AudioChunk && it.sampleRateHz == 24000 && it.pcm16.size == 1600 })
            assertTrue(seen.any { it is TransportEvent.TurnComplete })
        } finally {
            collectJob.cancel()
            scope.cancel()
        }
    }

    @Test
    fun legacyGeminiVoiceMigrationAndCoreVoiceMappingAvoid1007() {
        assertEquals("Charon", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Onyx"))
        assertEquals("Charon", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("api_onyx"))
        assertEquals("Puck", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Echo"))
        assertEquals("Kore", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Alloy"))
        assertEquals("Kore", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Nova"))
        assertEquals("Kore", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Shimmer"))
        // Extended voices map to core voices unless explicitly confirmed supported
        assertEquals("Charon", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Algenib"))
        assertEquals("Algenib", GeminiLiveWebSocketTransport.resolveGeminiLiveVoice("Algenib", confirmedExtendedVoices = setOf("Algenib")))

        val legacySettings = JarvisSettings(
            selectedVoiceId = "Onyx",
            liveVoiceSlot = LockedModelSlot(providerId = "gem1", modelId = GeminiLiveWebSocketTransport.DEFAULT_GEMINI_LIVE_MODEL, voiceId = "Echo")
        ).withVoiceIdForProvider("gem1", "Shimmer")

        val migrated = SettingsDataStore.migrateLegacyGeminiVoiceIfNeeded(
            current = legacySettings,
            activeProviderId = "gem1",
            activeProviderProtocol = "gemini"
        )
        assertEquals("Charon", migrated.selectedVoiceId)
        assertEquals("Kore", migrated.voiceIdForProvider("gem1"))
        assertEquals("Puck", migrated.liveVoiceSlot.voiceId)

        // Setup payload embeds migrated core voiceName, input/output transcription, and sessionResumption handle
        val payload = GeminiLiveWebSocketTransport.buildSetupPayload(
            sampleConfig(voiceName = "Onyx", resumption = "handle_99")
        ).getJSONObject("setup")
        val voiceName = payload.getJSONObject("generationConfig")
            .getJSONObject("speechConfig")
            .getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig")
            .getString("voiceName")
        assertEquals("Charon", voiceName)
        assertTrue(payload.has("inputAudioTranscription"))
        assertTrue(payload.has("outputAudioTranscription"))
        assertEquals("handle_99", payload.getJSONObject("sessionResumption").getString("handle"))
    }

    @Test
    fun bargeInInterruptIncrementsTurnGenerationCancelsReplyAndResetsVad() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val transport = ScriptedLiveTransport()
            val vad = VoiceActivityDetector()
            val states = CopyOnWriteArrayList<VoiceSessionState>()
            val pipeline = NativeSpeechToSpeechPipeline(
                transport = transport,
                audioEngine = null,
                vad = vad,
                onStateChanged = { states.add(it) }
            )

            pipeline.start(sampleConfig(), scope, skipAudioHardware = true)
            delay(50L)
            transport.mutableEvents.tryEmit(TransportEvent.AudioChunk(ByteArray(3200) { 9 }, 24000))
            delay(30L)
            val genBefore = pipeline.currentTurnGeneration

            // Simulate user barge-in trigger in VAD
            vad.processFrame(0.30f, 100L, isAssistantSpeaking = true)
            val bargeSignals = vad.processFrame(0.30f, 320L, isAssistantSpeaking = true)
            assertTrue(VadSignal.BargeInDetected in bargeSignals)

            pipeline.bargeInInterrupt()
            assertTrue("turnGenerationId must increment on barge-in", pipeline.currentTurnGeneration > genBefore)
            assertEquals(1, transport.cancelCount.get())
            assertFalse("VAD speech latch cleared cleanly after interrupt", vad.isSpeechActive)
            assertEquals(VoiceSessionState.LISTENING, states.last())

            pipeline.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reconnectOn1006PreservesMuteAndStopAbortsReconnectImmediately() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val starts = CopyOnWriteArrayList<Int>()
            val muteCallbacks = CopyOnWriteArrayList<Boolean>()
            val delayGate = CompletableDeferred<Unit>()

            val orchestrator = VoiceSessionOrchestrator(
                ownScope = scope,
                reconnectBackoffMs = listOf(10L, 20L, 40L),
                maxReconnectAttempts = 3,
                connectingTimeoutMs = 0L,
                transcribingTimeoutMs = 0L,
                thinkingTimeoutMs = 0L,
                delayFn = { delayGate.await() }
            )

            orchestrator.startSession(
                starter = { attempt -> starts.add(attempt) },
                stopper = {},
                onMuteChanged = { muteCallbacks.add(it) }
            )
            delay(40L)
            orchestrator.onStateUpdate(VoiceSessionState.LISTENING)
            orchestrator.setMuted(true)
            assertTrue(orchestrator.isMuted.value)

            // Simulate transient 1006 drop while muted
            val err1006 = VoiceErrorParser.fromWebSocketClose(1006, "Abnormal closure", "Gemini", VoiceSlotType.LIVE_VOICE, "m")
            assertTrue(err1006.isRecoverable)
            orchestrator.onError(err1006)
            assertEquals(VoiceSessionState.RECONNECTING, orchestrator.state.value)
            assertTrue("Mute MUST stay true during RECONNECTING", orchestrator.isMuted.value)

            delayGate.complete(Unit)
            delay(50L)
            assertTrue("Reconnect must invoke starter(attempt = 1)", starts.contains(1))
            assertTrue("Mute MUST remain true after reconnect finishes", orchestrator.isMuted.value)
            assertTrue("Mute setter must enforce muted=true on reconnect", muteCallbacks.last())

            // Now simulate Stop during a pending reconnect -> MUST abort immediately
            val stopGate = CompletableDeferred<Unit>()
            val orch2 = VoiceSessionOrchestrator(
                ownScope = scope,
                delayFn = { stopGate.await() }
            )
            val starts2 = AtomicInteger(0)
            orch2.startSession(
                starter = { starts2.incrementAndGet() },
                stopper = {}
            )
            delay(30L)
            orch2.onError(err1006)
            assertEquals(VoiceSessionState.RECONNECTING, orch2.state.value)
            orch2.stop()
            assertFalse(orch2.isUserVoiceSessionActive.value)
            assertEquals(VoiceSessionState.STOPPED, orch2.state.value)
            stopGate.complete(Unit)
            delay(40L)
            assertEquals("Stopped session must NOT reconnect after stop()", 1, starts2.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun quota429AndPolicy1008DoNotRetrySpamAndRespectRetryAfter() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val err429 = VoiceErrorParser.fromHttp(
                code = 429,
                rawBody = "Quota exceeded",
                providerLabel = "Gemini",
                slotType = VoiceSlotType.LIVE_VOICE,
                modelId = GeminiLiveWebSocketTransport.DEFAULT_GEMINI_LIVE_MODEL,
                retryAfterHeader = "45"
            )
            assertTrue(err429 is VoiceError.QuotaExceeded)
            assertFalse(err429.isRecoverable)
            assertTrue(err429.userMessage.contains("45"))

            val err1008 = VoiceErrorParser.fromWebSocketClose(
                closeCode = 1008,
                reason = "Model not supported for bidiGenerateContent",
                providerLabel = "Gemini",
                slotType = VoiceSlotType.LIVE_VOICE,
                modelId = "bad-model"
            )
            assertTrue(err1008 is VoiceError.EndpointIncompatible)
            assertFalse(err1008.isRecoverable)

            val starts = AtomicInteger(0)
            val orch = VoiceSessionOrchestrator(ownScope = scope, connectingTimeoutMs = 0L)
            orch.startSession(starter = { starts.incrementAndGet() }, stopper = {})
            delay(30L)
            orch.onError(err429)
            delay(30L)
            assertEquals(VoiceSessionState.ERROR, orch.state.value)
            assertEquals(1, starts.get())
            assertNotNull(orch.lastVoiceError.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multilingualInstructionAndTranscriptDedupWorkForChatMemorySync() {
        val autoInstr = SpeechSessionController.buildLiveSystemInstruction("", "AUTO")
        assertTrue(autoInstr.contains("Hindi", ignoreCase = true))
        assertTrue(autoInstr.contains("English", ignoreCase = true))
        assertTrue(autoInstr.contains("Hinglish", ignoreCase = true))
        assertTrue(autoInstr.contains("follow-up", ignoreCase = true))

        val app = RuntimeEnvironment.getApplication() as JarvisApp
        val vm = com.example.ui.vm.ChatSessionViewModel(app)
        assertFalse(vm.shouldSkipDuplicateMirror("user", "YouTube kholo", 1_000L))
        assertTrue("Immediate duplicate final chunk must be skipped", vm.shouldSkipDuplicateMirror("user", "YouTube kholo", 1_800L))
        assertFalse("Same phrase after dedup window should sync as a new turn", vm.shouldSkipDuplicateMirror("user", "YouTube kholo", 5_000L))
        assertFalse("Assistant reply with same text as user is not a duplicate", vm.shouldSkipDuplicateMirror("assistant", "YouTube kholo", 5_200L))
    }

    private fun CoroutineScope.launchCollect(
        flow: Flow<TransportEvent>,
        onEvent: (TransportEvent) -> Unit
    ) = this.launch {
        flow.collect { onEvent(it) }
    }
}
