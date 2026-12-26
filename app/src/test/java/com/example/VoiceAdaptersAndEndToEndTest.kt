package com.example

import com.example.core.voice.AudioCapturePlaybackEngine
import com.example.core.voice.GeminiLiveWebSocketTransport
import com.example.core.voice.LockedModelSlot
import com.example.core.voice.OpenAiRealtimeWebSocketTransport
import com.example.core.voice.PreRollPcmBuffer
import com.example.core.voice.ResolvedModelSlot
import com.example.core.voice.SlotResult
import com.example.core.voice.StreamingVoicePipeline
import com.example.core.voice.SynthesizedAudio
import com.example.core.voice.TransportEvent
import com.example.core.voice.VadSignal
import com.example.core.voice.VoiceActivityDetector
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceSessionOrchestrator
import com.example.core.voice.VoiceSessionState
import com.example.core.voice.VoiceSlotType
import com.example.core.voice.adapters.DeepgramLiveSttClient
import com.example.core.voice.adapters.DeepgramTranscriptAggregator
import com.example.core.voice.adapters.VoiceProviderAdapterRegistry
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceAdaptersAndEndToEndTest {

    private fun provider(
        id: String,
        vendor: String,
        protocol: String,
        baseUrl: String,
        modelId: String = "test-model"
    ) = ProviderProfileEntity(
        id = id,
        name = vendor,
        tabType = "DIRECT",
        vendor = vendor,
        baseUrl = baseUrl,
        protocol = protocol,
        modelId = modelId,
        isFreeModel = false,
        isDefault = false,
        keyAlias = "alias_$id",
        hasApiKey = true
    )

    // -------------------------------------------------------------------------
    // 1. Native Voice-to-Voice: Binary ByteString & Text Frame Decoding
    // -------------------------------------------------------------------------

    @Test
    fun `gemini live transport decodes binary ByteString setupComplete transcripts resumption and toolCall`() = runBlocking {
        val transport = GeminiLiveWebSocketTransport()
        val received = CopyOnWriteArrayList<TransportEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = scope.launch {
            transport.events.take(6).collect { received.add(it) }
        }

        // Binary UTF-8 JSON frame (the critical bug fix for Gemini Live!)
        transport.handleIncomingFrameForTest("""{"setupComplete":{}}""".encodeUtf8())
        transport.handleIncomingFrameForTest(
            """{"sessionResumptionUpdate":{"newHandle":"handle-abc-123","resumable":true}}""".encodeUtf8()
        )
        transport.handleIncomingFrameForTest(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"open_app","args":{"app":"Maps"}}]}}""".encodeUtf8()
        )
        transport.handleIncomingFrameForTest(
            """{"serverContent":{"inputTranscription":{"text":"haan maps kholo"}}}""".encodeUtf8()
        )
        transport.handleIncomingFrameForTest(
            """{"serverContent":{"outputTranscription":{"text":"Opening Maps"}}}""".encodeUtf8()
        )
        transport.handleIncomingFrameForTest(
            """{"serverContent":{"turnComplete":true}}""".encodeUtf8()
        )

        withTimeout(1000) { collectJob.join() }

        assertTrue(received.any { it is TransportEvent.Connected })
        val resume = received.filterIsInstance<TransportEvent.ResumptionHandle>().firstOrNull()
        assertNotNull(resume)
        assertEquals("handle-abc-123", resume?.handle)
        assertTrue(resume?.resumable == true)

        val tc = received.filterIsInstance<TransportEvent.ToolCall>().firstOrNull()
        assertNotNull(tc)
        assertEquals("c1", tc?.callId)
        assertEquals("open_app", tc?.name)
        assertEquals("Maps", tc?.args?.get("app"))

        assertTrue(received.any { it is TransportEvent.UserTranscript && it.text.contains("maps kholo") })
        assertTrue(received.any { it is TransportEvent.AssistantTranscript && it.text.contains("Opening Maps") })
        scope.cancel()
    }

    @Test
    fun `openai realtime waits strictly for session updated and handles transcripts and tool calls`() = runBlocking {
        val transport = OpenAiRealtimeWebSocketTransport()
        val received = CopyOnWriteArrayList<TransportEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = scope.launch {
            transport.events.collect { received.add(it) }
        }

        // session.created MUST NOT emit Connected before session.updated confirms locked voice/format
        transport.handleIncomingJson("""{"type":"session.created","session":{"id":"s1"}}""")
        assertFalse(received.any { it is TransportEvent.Connected })

        transport.handleIncomingJson("""{"type":"session.updated","session":{"id":"s1"}}""")
        transport.handleIncomingJson(
            """{"type":"conversation.item.input_audio_transcription.completed","transcript":"hello jarvis"}"""
        )
        transport.handleIncomingJson(
            """{"type":"response.function_call_arguments.done","call_id":"fc1","name":"set_alarm","arguments":"{\"time\":\"07:00\"}"}"""
        )
        transport.handleIncomingJson("""{"type":"response.audio_transcript.delta","delta":"Alarm set for 7 AM."}""")
        transport.handleIncomingJson("""{"type":"response.done"}""")
        delay(20)

        assertTrue(received.any { it is TransportEvent.Connected })
        assertTrue(received.any { it is TransportEvent.UserTranscript && it.text == "hello jarvis" && it.isFinal })
        val tc = received.filterIsInstance<TransportEvent.ToolCall>().firstOrNull()
        assertEquals("fc1", tc?.callId)
        assertEquals("set_alarm", tc?.name)
        assertEquals("07:00", tc?.args?.get("time"))
        assertTrue(received.any { it is TransportEvent.TurnComplete })
        collectJob.cancel()
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 2. Deepgram Live Streaming STT Client (Partial + Final + Error)
    // -------------------------------------------------------------------------

    @Test
    fun `deepgram live stt client emits live partials finals and errors cleanly`() {
        val client = DeepgramLiveSttClient()
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val errors = mutableListOf<VoiceError>()

        client.handleMessage(
            raw = """{"is_final":false,"channel":{"alternatives":[{"transcript":"hello wor"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onError = { errors.add(it) }
        )
        client.handleMessage(
            raw = """{"is_final":true,"speech_final":true,"channel":{"alternatives":[{"transcript":"hello world"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onError = { errors.add(it) }
        )
        client.handleMessage(
            raw = """{"err_msg":"Invalid token"}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onError = { errors.add(it) }
        )

        assertTrue(partials.contains("hello wor"))
        assertEquals(listOf("hello world"), finals)
        assertEquals(1, errors.size)
        assertTrue(errors[0].actionableReason.contains("Invalid token"))
    }

    @Test
    fun `deepgram aggregator deduplicates is_final chunks preserves interim and flushes on UtteranceEnd`() {
        val client = DeepgramLiveSttClient()
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val utterances = mutableListOf<String>()
        val errors = mutableListOf<VoiceError>()

        client.handleMessage(
            raw = """{"is_final":false,"channel":{"alternatives":[{"transcript":"mera naam"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        assertEquals("mera naam", partials.last())
        assertTrue(utterances.isEmpty())

        // Finalized segment 1 + exact duplicate should only record once
        client.handleMessage(
            raw = """{"is_final":true,"speech_final":false,"channel":{"alternatives":[{"transcript":"mera naam jarvis hai"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        client.handleMessage(
            raw = """{"is_final":true,"speech_final":false,"channel":{"alternatives":[{"transcript":"mera naam jarvis hai"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        assertEquals(listOf("mera naam jarvis hai"), finals)

        // Trailing interim followed by UtteranceEnd commits full turn cleanly
        client.handleMessage(
            raw = """{"is_final":false,"channel":{"alternatives":[{"transcript":"batao"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        client.handleMessage(
            raw = """{"type":"UtteranceEnd"}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        assertEquals(listOf("mera naam jarvis hai batao"), utterances)

        // Consecutive turn on same persistent client resets cleanly
        client.handleMessage(
            raw = """{"is_final":true,"speech_final":true,"channel":{"alternatives":[{"transcript":"open maps"}]}}""",
            onPartial = { partials.add(it) },
            onFinal = { finals.add(it) },
            onUtteranceEnd = { utterances.add(it) },
            onError = { errors.add(it) }
        )
        assertEquals(listOf("mera naam jarvis hai batao", "open maps"), utterances)
        assertTrue(errors.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 3. Dedicated Provider Adapters (Headers, URLs, SSE, Voice ID, Capabilities)
    // -------------------------------------------------------------------------

    @Test
    fun `provider adapters emit correct auth headers URLs voiceIds and enforce capability boundaries`() {
        val wav = StreamingVoicePipeline.wrapPcm16AsWav(ByteArray(320), 16000, 1)

        // Gemini
        val gemini = VoiceProviderAdapterRegistry.resolve(provider("g", "Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta"))
        val gChatFast = (gemini.buildChatStreamRequest(
            "https://generativelanguage.googleapis.com/v1beta",
            "gemini-2.5-flash",
            "g-key",
            "sys",
            "aaj ka weather kya hai",
            preferLowLatency = true
        ) as SlotResult.Success).value
        assertEquals("g-key", gChatFast.header("x-goog-api-key"))
        assertTrue(gChatFast.url.toString().contains(":streamGenerateContent?alt=sse"))
        val gFastBody = Buffer().also { gChatFast.body!!.writeTo(it) }.readUtf8()
        assertTrue("Expected thinkingBudget=0 for ordinary Gemini 2.5 voice turn: $gFastBody", gFastBody.contains("\"thinkingBudget\":0"))

        val gChatComplex = (gemini.buildChatStreamRequest(
            "https://generativelanguage.googleapis.com/v1beta",
            "gemini-2.5-flash",
            "g-key",
            "sys",
            "Compare merge sort and quicksort step by step with proof",
            preferLowLatency = true
        ) as SlotResult.Success).value
        val gComplexBody = Buffer().also { gChatComplex.body!!.writeTo(it) }.readUtf8()
        assertFalse("Complex reasoning query should preserve thinking budget: $gComplexBody", gComplexBody.contains("\"thinkingBudget\":0"))

        assertEquals("Namaste", gemini.extractStreamDelta("""{"candidates":[{"content":{"parts":[{"text":"Namaste"}]}}]}"""))

        val gTts = (gemini.buildTtsRequest("https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash-preview-tts", "g-key", "hello", "Aoede") as SlotResult.Success).value
        val gTtsBody = Buffer().also { gTts.body!!.writeTo(it) }.readUtf8()
        assertTrue(gTtsBody.contains("Aoede"))
        assertEquals("g-key", gTts.header("x-goog-api-key"))

        // OpenAI
        val openai = VoiceProviderAdapterRegistry.resolve(provider("o", "OpenAI", "openai_compat", "https://api.openai.com/v1"))
        val oStt = (openai.buildBatchSttRequest("https://api.openai.com/v1", "whisper-1", "o-key", wav, "hi") as SlotResult.Success).value
        assertEquals("Bearer o-key", oStt.header("Authorization"))
        assertTrue(oStt.url.toString().endsWith("/audio/transcriptions"))
        val oTts = (openai.buildTtsRequest("https://api.openai.com/v1", "gpt-4o-mini-tts", "o-key", "hi", "onyx") as SlotResult.Success).value
        val oTtsBody = Buffer().also { oTts.body!!.writeTo(it) }.readUtf8()
        assertTrue(oTtsBody.contains("onyx"))
        assertEquals("hello", (openai.parseBatchSttResponse("""{"text":"hello"}""", "whisper-1") as SlotResult.Success).value)
        assertTrue(openai.parseBatchSttResponse("""{"text":""}""", "whisper-1") is SlotResult.Failure)

        // Claude (Anthropic) — Brain only; MUST reject STT & TTS explicitly
        val claude = VoiceProviderAdapterRegistry.resolve(provider("c", "Claude", "anthropic", "https://api.anthropic.com"))
        val cReq = (claude.buildChatStreamRequest("https://api.anthropic.com", "claude-sonnet-4-20250514", "c-key", "sys", "hi") as SlotResult.Success).value
        assertEquals("c-key", cReq.header("x-api-key"))
        assertEquals("2023-06-01", cReq.header("anthropic-version"))
        assertEquals("Hi!", claude.extractStreamDelta("""{"type":"content_block_delta","delta":{"text":"Hi!"}}"""))
        assertFalse(VoiceProviderAdapterRegistry.isSlotSupported(claude, VoiceSlotType.TTS))
        assertFalse(VoiceProviderAdapterRegistry.isSlotSupported(claude, VoiceSlotType.STT))
        assertTrue(claude.buildTtsRequest("https://api.anthropic.com", "claude-sonnet-4", "c-key", "hi", "") is SlotResult.Failure)
        assertTrue(claude.buildBatchSttRequest("https://api.anthropic.com", "claude-sonnet-4", "c-key", wav, "") is SlotResult.Failure)

        // DeepSeek — Brain only
        val deepseek = VoiceProviderAdapterRegistry.resolve(provider("d", "DeepSeek", "openai_compat", "https://api.deepseek.com"))
        assertTrue(VoiceProviderAdapterRegistry.isSlotSupported(deepseek, VoiceSlotType.AI_BRAIN))
        assertFalse(VoiceProviderAdapterRegistry.isSlotSupported(deepseek, VoiceSlotType.TTS))
        assertFalse(VoiceProviderAdapterRegistry.isSlotSupported(deepseek, VoiceSlotType.STT))

        // OpenRouter — HTTP-Referer + X-Title + max_tokens <= 4096
        val openrouter = VoiceProviderAdapterRegistry.resolve(provider("r", "OpenRouter", "openai_compat", "https://openrouter.ai/api/v1"))
        val orReq = (openrouter.buildChatStreamRequest("https://openrouter.ai/api/v1", "openai/gpt-4o-mini", "r-key", "sys", "hi", maxTokens = 99999) as SlotResult.Success).value
        assertEquals("Bearer r-key", orReq.header("Authorization"))
        assertEquals("https://jarvis.local", orReq.header("HTTP-Referer"))
        assertEquals("JARVIS 2.0", orReq.header("X-Title"))
        val orJson = JSONObject(Buffer().also { orReq.body!!.writeTo(it) }.readUtf8())
        assertTrue("max_tokens must be <= 4096, got ${orJson.getInt("max_tokens")}", orJson.getInt("max_tokens") <= 4096)

        // Groq — honest batch Whisper STT + streaming Brain (NOT streaming STT)
        val groq = VoiceProviderAdapterRegistry.resolve(provider("q", "Groq", "openai_compat", "https://api.groq.com/openai/v1"))
        assertFalse(groq.capabilities.supportsStreamingStt)
        assertTrue(groq.capabilities.supportsBatchStt)
        assertTrue(groq.capabilities.supportsAiBrain)
        assertFalse(groq.capabilities.supportsTts)
        val qStt = (groq.buildBatchSttRequest("https://api.groq.com/openai/v1", "whisper-large-v3-turbo", "q-key", wav, "hi") as SlotResult.Success).value
        assertTrue(qStt.url.toString().contains("api.groq.com/openai/v1/audio/transcriptions"))

        // ElevenLabs — xi-api-key + /v1/text-to-speech/{voice_id}/stream + /v1/speech-to-text
        val eleven = VoiceProviderAdapterRegistry.resolve(provider("e", "ElevenLabs", "custom", "https://api.elevenlabs.io"))
        val eTts = (eleven.buildTtsRequest("https://api.elevenlabs.io", "eleven_multilingual_v2", "e-key", "namaste", "customVoice42") as SlotResult.Success).value
        assertEquals("e-key", eTts.header("xi-api-key"))
        assertTrue(eTts.url.toString().contains("/v1/text-to-speech/customVoice42/stream?output_format=pcm_24000"))
        val eStt = (eleven.buildBatchSttRequest("https://api.elevenlabs.io", "scribe_v1", "e-key", wav, "hi") as SlotResult.Success).value
        assertEquals("e-key", eStt.header("xi-api-key"))
        assertTrue(eStt.url.toString().endsWith("/v1/speech-to-text"))

        // Deepgram — Authorization: Token + wss://.../v1/listen + /v1/speak
        val dg = VoiceProviderAdapterRegistry.resolve(provider("dg", "Deepgram", "custom", "https://api.deepgram.com"))
        assertTrue(dg.capabilities.supportsStreamingStt)
        val dgUrl = dg.buildStreamingSttUrl("https://api.deepgram.com", "nova-2", 16000, "hi")
        assertNotNull(dgUrl)
        assertTrue(dgUrl!!.startsWith("wss://api.deepgram.com/v1/listen"))
        assertTrue(dgUrl.contains("model=nova-2"))
        assertTrue(dgUrl.contains("language=hi"))
        val dgTts = (dg.buildTtsRequest("https://api.deepgram.com", "aura-asteria-en", "dg-key", "hello", "aura-orion-en") as SlotResult.Success).value
        assertEquals("Token dg-key", dgTts.header("Authorization"))
        assertTrue(dgTts.url.toString().contains("/v1/speak?model=aura-orion-en"))
        assertEquals(
            "namaste duniya",
            (dg.parseBatchSttResponse("""{"results":{"channels":[{"alternatives":[{"transcript":"namaste duniya"}]}]}}""", "nova-2") as SlotResult.Success).value
        )
    }

    // -------------------------------------------------------------------------
    // 4. Streaming Pipeline Passes Saved voiceId & History
    // -------------------------------------------------------------------------

    @Test
    fun `streaming pipeline forwards saved voiceId to TTS slot and preserves slot lock`() = runBlocking {
        val capturedVoiceIds = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val brainSlot = ResolvedModelSlot(VoiceSlotType.AI_BRAIN, provider("b1", "OpenAI", "openai_compat", "https://api.openai.com/v1"), "gpt-4o-mini", "k1")
        val ttsSlot = ResolvedModelSlot(VoiceSlotType.TTS, provider("t1", "ElevenLabs", "custom", "https://api.elevenlabs.io"), "eleven_multilingual_v2", "k2", voiceId = "EXAVITQu4vr4xnSDxMaL")

        val pipeline = StreamingVoicePipeline(
            brainOverride = { _, onToken ->
                onToken("Hello from locked ElevenLabs voice.")
                SlotResult.Success("Hello from locked ElevenLabs voice.")
            },
            ttsDispatcherOverride = { _, slot ->
                capturedVoiceIds.add(slot.voiceId)
                SlotResult.Success(SynthesizedAudio(ByteArray(32), 24000))
            }
        )

        val err = pipeline.runStreamingTurn(
            userText = "Say hi",
            brainSlot = brainSlot,
            ttsSlot = ttsSlot,
            voiceName = "fallback_should_not_win",
            systemPrompt = "Test",
            scope = scope
        )
        assertNull(err)
        assertEquals(listOf("EXAVITQu4vr4xnSDxMaL"), capturedVoiceIds)
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 5. AudioCapturePlaybackEngine Pure Helpers: Silence, Resampling, WAV Strip
    // -------------------------------------------------------------------------

    @Test
    fun `silence capture monitor flags over 2_5s of zero PCM and ignores normal quiet pauses after speech`() {
        val monitor = AudioCapturePlaybackEngine.Companion.SilenceCaptureMonitor(timeoutMs = 2500L)
        val zeroPcm = ByteArray(640)
        val speechPcm = ByteArray(640).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(0, 1200)
        }

        // Dead/blocked mic emitting pure zeros continuously >= 2500ms triggers failure
        assertFalse(monitor.recordFrame(zeroPcm, zeroPcm.size, nowMs = 100L))
        assertFalse(monitor.recordFrame(zeroPcm, zeroPcm.size, nowMs = 2599L))
        assertTrue(monitor.recordFrame(zeroPcm, zeroPcm.size, nowMs = 2600L))

        // After reset, once real non-zero mic audio is observed, normal quiet pauses stay healthy
        monitor.reset()
        assertFalse(monitor.recordFrame(zeroPcm, zeroPcm.size, nowMs = 1000L))
        assertFalse(monitor.recordFrame(speechPcm, speechPcm.size, nowMs = 1500L))
        assertFalse(monitor.recordFrame(zeroPcm, zeroPcm.size, nowMs = 10_000L))
    }

    @Test
    fun `resamplePcm16 and normalizeAudioChunk strip WAV headers and scale sample rate`() {
        val samples = ShortArray(160) { i -> (i * 100).toShort() }
        val pcm16k = ByteArray(samples.size * 2)
        ByteBuffer.wrap(pcm16k).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)

        val pcm24k = AudioCapturePlaybackEngine.resamplePcm16(pcm16k, 16000, 24000)
        // 160 samples * (24000 / 16000) = 240 samples -> 480 bytes
        assertEquals(480, pcm24k.size)

        val wavBytes = StreamingVoicePipeline.wrapPcm16AsWav(pcm16k, 16000, 1)
        val (stripped, detectedRate) = AudioCapturePlaybackEngine.normalizeAudioChunk(wavBytes, 24000)
        assertEquals(16000, detectedRate)
        assertEquals(pcm16k.size, stripped.size)
    }

    // -------------------------------------------------------------------------
    // 6. Structured HTTP Error Parsing (400/401/403/404/408/429/500/503)
    // -------------------------------------------------------------------------

    @Test
    fun `error parser produces structured failedStage lockedModelId and actionableReason with no raw JSON`() {
        val codes = listOf(400, 401, 403, 404, 408, 429, 500, 503)
        for (code in codes) {
            val err = VoiceErrorParser.fromHttp(
                code = code,
                rawBody = """{"error":{"message":"Simulated failure $code"}}""",
                providerLabel = "OpenAI",
                slotType = VoiceSlotType.TTS,
                modelId = "gpt-4o-mini-tts",
                retryAfterHeader = if (code == 429) "30" else null
            )
            assertEquals(VoiceSlotType.TTS.displayTitle, err.failedStage)
            assertEquals("gpt-4o-mini-tts", err.lockedModelId)
            assertTrue("actionableReason should not be blank for HTTP $code", err.actionableReason.isNotBlank())
            assertFalse("No raw JSON braces for HTTP $code: ${err.userMessage}", err.userMessage.contains("{"))
            assertFalse("No raw JSON braces in reason for HTTP $code", err.actionableReason.contains("{"))
            if (code == 408) {
                assertTrue(err is VoiceError.RequestTimeout && err.isRecoverable)
            } else {
                assertFalse("HTTP $code must be non-recoverable", err.isRecoverable)
            }
            if (code == 429) {
                assertEquals(30, (err as VoiceError.QuotaExceeded).retryAfterSeconds)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 7. Full 11-State FSM & Stage Watchdog Timeout
    // -------------------------------------------------------------------------

    @Test
    fun `orchestrator supports all 11 states including pause resume and transcribing watchdog`() = runBlocking {
        val transcribingGate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val orchestrator = VoiceSessionOrchestrator(
            ownScope = scope,
            connectingTimeoutMs = 0L,
            transcribingTimeoutMs = 25_000L,
            thinkingTimeoutMs = 0L,
            delayFn = { ms -> if (ms == 25_000L) transcribingGate.await() }
        )

        orchestrator.startSession(starter = { }, stopper = { })
        assertEquals(VoiceSessionState.CONNECTING, orchestrator.state.value)

        orchestrator.onStateUpdate(VoiceSessionState.READY)
        assertEquals(VoiceSessionState.READY, orchestrator.state.value)

        orchestrator.onStateUpdate(VoiceSessionState.LISTENING)
        assertEquals(VoiceSessionState.LISTENING, orchestrator.state.value)

        orchestrator.pause()
        assertEquals(VoiceSessionState.PAUSED, orchestrator.state.value)
        assertTrue(orchestrator.isMuted.value)

        orchestrator.resume()
        assertEquals(VoiceSessionState.LISTENING, orchestrator.state.value)
        assertFalse(orchestrator.isMuted.value)

        orchestrator.onStateUpdate(VoiceSessionState.TRANSCRIBING)
        assertEquals(VoiceSessionState.TRANSCRIBING, orchestrator.state.value)

        // Release watchdog -> fires RequestTimeout -> enters RECONNECTING on attempt 1
        transcribingGate.complete(Unit)
        delay(60)
        assertTrue(
            orchestrator.state.value == VoiceSessionState.RECONNECTING ||
                orchestrator.state.value == VoiceSessionState.CONNECTING
        )
        assertTrue(orchestrator.lastVoiceError.value is VoiceError.RequestTimeout)

        orchestrator.stop()
        assertEquals(VoiceSessionState.STOPPED, orchestrator.state.value)
        assertFalse(orchestrator.isUserVoiceSessionActive.value)
        scope.cancel()
    }

    // -------------------------------------------------------------------------
    // 8. Adaptive Endpointing, 350ms Circular Pre-Roll & Playback Drain Check
    // -------------------------------------------------------------------------

    @Test
    fun `vad adapts silence tail across short commands normal sentences hesitations and preserves 350ms preroll`() {
        // 1) Short complete command ("haan") commits ultra-fast (~400ms)
        val fastVad = VoiceActivityDetector()
        assertTrue(fastVad.processFrame(0.09f, 0L, isAssistantSpeaking = false, partialTranscriptHint = "haan").isNotEmpty())
        assertTrue(fastVad.processFrame(0.09f, 200L, isAssistantSpeaking = false, partialTranscriptHint = "haan").isEmpty())
        assertTrue(fastVad.processFrame(0.005f, 500L, isAssistantSpeaking = false, partialTranscriptHint = "haan").isEmpty())
        assertEquals(
            listOf(VadSignal.SpeechEnd),
            fastVad.processFrame(0.005f, 620L, isAssistantSpeaking = false, partialTranscriptHint = "haan")
        )

        // 2) Normal sentence commits ~580ms after last speech
        val normalVad = VoiceActivityDetector()
        assertEquals(listOf(VadSignal.SpeechStart), normalVad.processFrame(0.22f, 0L, isAssistantSpeaking = false))
        assertTrue(normalVad.processFrame(0.22f, 400L, isAssistantSpeaking = false).isEmpty())
        assertTrue(normalVad.processFrame(0.005f, 900L, isAssistantSpeaking = false, partialTranscriptHint = "what is the time now").isEmpty())
        assertEquals(
            listOf(VadSignal.SpeechEnd),
            normalVad.processFrame(0.005f, 1000L, isAssistantSpeaking = false, partialTranscriptHint = "what is the time now")
        )

        // 3) Hesitation / trailing conjunction ("haan toh aur") extends tail to 1150ms
        val hesitantVad = VoiceActivityDetector()
        hesitantVad.processFrame(0.22f, 0L, isAssistantSpeaking = false)
        hesitantVad.processFrame(0.22f, 400L, isAssistantSpeaking = false)
        assertTrue(
            hesitantVad.processFrame(0.005f, 1450L, isAssistantSpeaking = false, partialTranscriptHint = "haan toh aur").isEmpty()
        )
        assertEquals(
            listOf(VadSignal.SpeechEnd),
            hesitantVad.processFrame(0.005f, 1600L, isAssistantSpeaking = false, partialTranscriptHint = "haan toh aur")
        )

        // 4) Circular 350ms PreRollPcmBuffer retains exact newest 11,200 bytes in chronological order
        val preRoll = PreRollPcmBuffer(capacityMs = 350, sampleRateHz = 16000, channels = 1)
        val firstChunk = ByteArray(8000) { 1 }
        val secondChunk = ByteArray(8000) { 2 }
        preRoll.write(firstChunk)
        preRoll.write(secondChunk)
        val drained = preRoll.drain()
        assertEquals(11200, drained.size)
        assertEquals(1.toByte(), drained[0])
        assertEquals(2.toByte(), drained[11199])
        assertEquals(0, preRoll.drain().size)

        // 5) PlaybackDrainTracker refuses early completion until playbackHeadFrames >= writtenFrames or maxWaitMs
        assertFalse(
            AudioCapturePlaybackEngine.Companion.PlaybackDrainTracker.isDrained(
                writtenFrames = 24000L,
                playbackHeadFrames = 12000L,
                elapsedWaitMs = 400L,
                maxWaitMs = 1500L
            )
        )
        assertTrue(
            AudioCapturePlaybackEngine.Companion.PlaybackDrainTracker.isDrained(
                writtenFrames = 24000L,
                playbackHeadFrames = 24000L,
                elapsedWaitMs = 500L,
                maxWaitMs = 1500L
            )
        )

        val settings = JarvisSettings()
            .withLockedSlot(
                VoiceSlotType.STT,
                LockedModelSlot("dg1", "nova-2", isStreamingCapable = true)
            )
            .withLockedSlot(
                VoiceSlotType.TTS,
                LockedModelSlot("el1", "eleven_multilingual_v2", voiceId = "RachelVoiceId")
            )
        assertTrue(settings.sttSlot.isStreamingCapable)
        assertEquals("RachelVoiceId", settings.ttsSlot.voiceId)
    }
}
