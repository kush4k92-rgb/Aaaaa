package com.example.core

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import com.example.data.db.ProviderProfileEntity
import com.example.service.JarvisSessionService
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class VoiceOption(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String, // "MALE" or "FEMALE"
    val isApiVoice: Boolean = false,
    val rawVoice: Voice? = null
)

/**
 * Unified SpeechSessionController state machine shared by Home Reactor, Chat, Studios, and Live Vision.
 * - Strict 11-state lifecycle with crash-guarded CoroutineExceptionHandler.
 * - Real AudioManager wiring for Mute, Speakerphone, AudioFocus, and half-duplex echo prevention.
 * - Provider-first TTS (OpenAI-compat /audio/speech MP3 & Gemini native audio PCM 24kHz via AudioTrack).
 * - Uses local Android TTS ONLY when explicitly requested (no silent fallback on provider error).
 * - Real MediaRecorder capture + Provider STT (OpenAI /audio/transcriptions & Gemini inline_data).
 */
class SpeechSessionController(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            _lastError.value = throwable.localizedMessage ?: "Audio operation failed."
            _state.value = SessionVisualState.ERROR
            _audioLevel.value = 0f
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(SessionVisualState.IDLE)
    val state: StateFlow<SessionVisualState> = _state.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _voiceFallbackBanner = MutableStateFlow<String?>(null)
    val voiceFallbackBanner: StateFlow<String?> = _voiceFallbackBanner.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _ttsReady = MutableStateFlow(false)
    val ttsReady: StateFlow<Boolean> = _ttsReady.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isRecordingAudio = MutableStateFlow(false)
    val isRecordingAudio: StateFlow<Boolean> = _isRecordingAudio.asStateFlow()

    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recognizer: SpeechRecognizer? = null
    private var onFinalTranscript: ((String) -> Unit)? = null
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var lastFinalTranscript: String = ""
    @Volatile
    private var lastFinalTranscriptAtMs: Long = 0L
    @Volatile
    private var lastTtsFinishedAtMs: Long = 0L

    private val apiVoices = listOf(
        VoiceOption("api_alloy", "Provider Voice • Alloy (Neutral)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_nova", "Provider Voice • Nova (Warm)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_onyx", "Provider Voice • Onyx (Deep)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_echo", "Provider Voice • Echo (Clear)", "en-US", "MALE", isApiVoice = true),
        VoiceOption("api_Kore", "Gemini Voice • Kore (Clear)", "en-US", "FEMALE", isApiVoice = true),
        VoiceOption("api_Charon", "Gemini Voice • Charon (Deep)", "en-US", "MALE", isApiVoice = true)
    )

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    _ttsReady.value = true
                    loadProviderVoices()
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            stopRecognizerInternal()
                            _state.value = SessionVisualState.SPEAKING
                        }

                        override fun onDone(utteranceId: String?) {
                            lastTtsFinishedAtMs = System.currentTimeMillis()
                            if (_state.value == SessionVisualState.SPEAKING) {
                                _state.value = SessionVisualState.IDLE
                            }
                            _audioLevel.value = 0f
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            lastTtsFinishedAtMs = System.currentTimeMillis()
                            _state.value = SessionVisualState.ERROR
                            _audioLevel.value = 0f
                        }
                    })
                }
            }
        }
    }

    private fun loadProviderVoices() {
        val engine = tts ?: return
        val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val priorityLocales = listOf("en", "hi", "bho")
        val localVoices = voices
            .filter { v -> priorityLocales.any { v.locale.language.startsWith(it, ignoreCase = true) } }
            .take(30)
            .map { v ->
                val nameLower = v.name.lowercase(Locale.ROOT)
                val guessedGender = if (
                    (nameLower.contains("male") && !nameLower.contains("female")) ||
                    nameLower.contains("-m-") || nameLower.endsWith("b") || nameLower.endsWith("d") ||
                    nameLower.contains("sfg") || nameLower.contains("iod") || nameLower.contains("hid")
                ) "MALE" else "FEMALE"
                VoiceOption(
                    id = v.name,
                    displayName = "${v.locale.displayLanguage} (${v.locale.country.ifEmpty { "SYS" }}) • ${v.name.takeLast(8)}",
                    locale = v.locale.toLanguageTag(),
                    gender = guessedGender,
                    isApiVoice = false,
                    rawVoice = v
                )
            }
        _availableVoices.value = apiVoices + localVoices
    }

    fun clearVoiceFallbackBanner() {
        _voiceFallbackBanner.value = null
    }

    /**
     * Fatal error latch: transitions ONCE to ERROR, stops listening/recording,
     * and never triggers automatic retry loops until user explicitly taps Mic/Reactor.
     */
    internal fun latchFatalVoiceError(message: String, showFallbackBanner: Boolean = false) {
        stopRecognizerInternal()
        releaseRecorder()
        stopAudioPlayback()
        _audioLevel.value = 0f
        _lastError.value = message
        if (showFallbackBanner) {
            _voiceFallbackBanner.value = message
        }
        _state.value = SessionVisualState.ERROR
    }

    fun setState(newState: SessionVisualState, error: String? = null) {
        _state.value = newState
        _lastError.value = error
        if (newState == SessionVisualState.IDLE || newState == SessionVisualState.PAUSED || newState == SessionVisualState.ENDED) {
            _audioLevel.value = 0f
        }
    }

    fun toggleMute() {
        val next = !_isMuted.value
        _isMuted.value = next
        runCatching { audioManager.isMicrophoneMute = next }
        if (next && _state.value == SessionVisualState.LISTENING) {
            stopListening()
            _state.value = SessionVisualState.PAUSED
        }
    }

    @Suppress("DEPRECATION")
    fun toggleSpeaker() {
        val next = !_isSpeakerOn.value
        _isSpeakerOn.value = next
        runCatching {
            audioManager.mode = if (next) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            audioManager.isSpeakerphoneOn = next
        }
    }

    fun pauseSession() {
        stopRecognizerInternal()
        stopAudioPlayback()
        _state.value = SessionVisualState.PAUSED
        _audioLevel.value = 0f
    }

    fun endSession() {
        stopRecognizerInternal()
        stopAudioRecording()
        stopAudioPlayback()
        abandonAudioFocus()
        runCatching { audioManager.isMicrophoneMute = false }
        _isMuted.value = false
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        _state.value = SessionVisualState.ENDED
        JarvisSessionService.stopSession(context)
    }

    fun onPermissionRevoked() {
        endSession()
        _state.value = SessionVisualState.ERROR
        _lastError.value = "Microphone permission was revoked."
    }

    fun startListening(languageTag: String, useForegroundService: Boolean = false, onResult: (String) -> Unit) {
        mainHandler.post {
            if (_state.value == SessionVisualState.SPEAKING) {
                stopAudioPlayback()
            }
            if (_isMuted.value) {
                _state.value = SessionVisualState.PAUSED
                _lastError.value = "Microphone is muted. Unmute to listen."
                return@post
            }
            onFinalTranscript = onResult
            _lastError.value = null
            _partialTranscript.value = ""

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _state.value = SessionVisualState.ERROR
                _lastError.value = "Speech recognition service unavailable on this device."
                return@post
            }

            requestAudioFocus()
            if (useForegroundService) {
                JarvisSessionService.startVoiceSession(context)
            }

            runCatching {
                if (recognizer == null) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                        setRecognitionListener(createListener())
                    }
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    if (languageTag.isNotBlank()) {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    }
                }
                _state.value = SessionVisualState.LISTENING
                recognizer?.startListening(intent)
            }.onFailure { e ->
                _state.value = SessionVisualState.ERROR
                _lastError.value = e.localizedMessage ?: "Failed to start microphone."
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            stopRecognizerInternal()
            if (_state.value == SessionVisualState.LISTENING) {
                _state.value = SessionVisualState.IDLE
            }
            _audioLevel.value = 0f
        }
    }

    private fun stopRecognizerInternal() {
        runCatching { recognizer?.stopListening() }
        runCatching { recognizer?.cancel() }
    }

    /**
     * Real audio recording (.m4a) for provider STT (OpenAI Whisper / Gemini multimodal audio).
     */
    @Suppress("DEPRECATION")
    fun startAudioRecording(): Pair<Boolean, String> {
        return runCatching {
            stopAudioPlayback()
            stopRecognizerInternal()
            stopAudioRecording()
            requestAudioFocus()

            val outFile = File(context.cacheDir, "jarvis_rec_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16000)
                setAudioEncodingBitRate(64000)
                setOutputFile(outFile.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            recordingFile = outFile
            _isRecordingAudio.value = true
            _state.value = SessionVisualState.LISTENING
            _lastError.value = null
            true to "Recording audio..."
        }.getOrElse { e ->
            releaseRecorder()
            _isRecordingAudio.value = false
            _state.value = SessionVisualState.ERROR
            val msg = "Recording failed: ${e.localizedMessage ?: "microphone busy"}"
            _lastError.value = msg
            false to msg
        }
    }

    fun stopAudioRecording(): File? {
        val file = recordingFile
        val recorder = mediaRecorder
        mediaRecorder = null
        recordingFile = null
        _isRecordingAudio.value = false
        if (recorder == null) return null
        val stoppedOk = runCatching {
            recorder.stop()
            true
        }.getOrDefault(false)
        runCatching { recorder.release() }
        if (_state.value == SessionVisualState.LISTENING) {
            _state.value = SessionVisualState.TRANSCRIBING
        }
        return if (stoppedOk && file != null && file.exists() && file.length() > 0L) file else {
            file?.delete()
            null
        }
    }

    private fun releaseRecorder() {
        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        recordingFile?.delete()
        recordingFile = null
        _isRecordingAudio.value = false
    }

    /**
     * Transcribes a real recorded audio file using the user's configured provider API.
     */
    suspend fun transcribeAudioWithProvider(
        provider: ProviderProfileEntity,
        apiKey: String?,
        audioFile: File,
        languageTag: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!audioFile.exists() || audioFile.length() == 0L) {
            return@withContext false to "No recorded audio found."
        }
        val base = provider.baseUrl.trim().trimEnd('/')
        val langCode = languageTag.substringBefore("-").takeIf { it.length in 2..3 }

        val result = runCatching {
            when (provider.protocol) {
                "gemini" -> transcribeViaGemini(base, provider.modelId, apiKey.orEmpty(), audioFile, langCode)
                "openai_compat" -> transcribeViaOpenAiCompat(base, apiKey, audioFile, langCode)
                else -> false to "Provider protocol \"${provider.protocol}\" does not support direct audio transcription. Use OpenAI/Groq/Custom or Gemini."
            }
        }.getOrElse { e ->
            false to "Transcription failed: ${e.localizedMessage ?: "network error"}"
        }
        runCatching { audioFile.delete() }
        mainHandler.post {
            if (result.first) {
                _partialTranscript.value = result.second
                _state.value = SessionVisualState.IDLE
            } else {
                _lastError.value = result.second
                _state.value = SessionVisualState.ERROR
            }
        }
        result
    }

    private fun transcribeViaOpenAiCompat(
        base: String,
        apiKey: String?,
        audioFile: File,
        langCode: String?
    ): Pair<Boolean, String> {
        val model = if (base.contains("groq.com", ignoreCase = true)) "whisper-large-v3-turbo" else "whisper-1"
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody("audio/mp4".toMediaType()))
        if (!langCode.isNullOrBlank()) {
            bodyBuilder.addFormDataPart("language", langCode)
        }
        val req = Request.Builder()
            .url("$base/audio/transcriptions")
            .apply { if (!apiKey.isNullOrBlank()) addHeader("Authorization", "Bearer $apiKey") }
            .post(bodyBuilder.build())
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return false to "STT HTTP ${resp.code}: ${raw.take(200)}"
            }
            val text = JSONObject(raw).optString("text").trim()
            return if (text.isNotBlank()) true to text else false to "Transcription returned empty text."
        }
    }

    private fun transcribeViaGemini(
        base: String,
        model: String,
        apiKey: String,
        audioFile: File,
        langCode: String?
    ): Pair<Boolean, String> {
        val cleanModel = AiProviderClient.normalizeModelIdStatic(model, "gemini")
        val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
        val prompt = buildString {
            append("Transcribe the spoken audio accurately with proper punctuation. Return ONLY the transcript.")
            if (!langCode.isNullOrBlank()) append(" Preferred language hint: $langCode.")
        }
        val payload = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", prompt))
                            .put(
                                JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", "audio/mp4")
                                        .put("data", b64)
                                )
                            )
                    )
            )
        )
        val req = Request.Builder()
            .url("$base/models/$cleanModel:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return false to "Gemini STT HTTP ${resp.code}: ${raw.take(200)}"
            }
            val parts = JSONObject(raw).optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        append(parts.optJSONObject(i)?.optString("text").orEmpty())
                    }
                }
            }.trim()
            return if (text.isNotBlank()) true to text else false to "Gemini returned no transcript."
        }
    }

    /**
     * Speaks text strictly using the user's configured AI provider unless [useLocalFallbackOnly] is true.
     * Reports explicit errors instead of silently switching to Android TTS.
     */
    suspend fun speakWithResult(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        pitch: Float = 1.0f,
        languageTag: String = "",
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        useLocalFallbackOnly: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext false to "Enter text to speak."

        mainHandler.post { stopRecognizerInternal() }

        if (useLocalFallbackOnly) {
            speakViaSystemTts(clean, voiceId, rate, pitch, languageTag)
            return@withContext true to "Speaking via local Android TTS."
        }

        if (activeProvider == null) {
            val msg = "No AI provider configured. Open Settings → AI Providers or enable Local Android TTS."
            mainHandler.post { setState(SessionVisualState.ERROR, msg) }
            return@withContext false to msg
        }

        val cleanKey = apiKey.orEmpty().trim()
        if (cleanKey.isEmpty() && !activeProvider.baseUrl.contains("localhost") && !activeProvider.baseUrl.contains("127.0.0.1")) {
            val msg = "API key missing for ${activeProvider.name}. Add it in Settings → AI Providers or enable Local Android TTS."
            mainHandler.post { setState(SessionVisualState.ERROR, msg) }
            return@withContext false to msg
        }

        return@withContext when (activeProvider.protocol) {
            "openai_compat" -> {
                val apiVoice = voiceId.removePrefix("api_").takeIf {
                    it in setOf("alloy", "nova", "onyx", "echo", "shimmer", "fable")
                } ?: "nova"
                playOpenAiCompatTts(activeProvider.baseUrl, cleanKey, apiVoice, clean, rate)
            }
            "gemini" -> {
                val geminiVoice = voiceId.removePrefix("api_").takeIf {
                    it in setOf("Kore", "Charon", "Aoede", "Puck", "Fenrir")
                } ?: "Kore"
                playGeminiNativeAudioTts(activeProvider.baseUrl, activeProvider.modelId, cleanKey, geminiVoice, clean)
            }
            else -> {
                val msg = "${activeProvider.vendor} does not provide a direct TTS endpoint. Configure OpenAI/Gemini or turn on Local Android TTS."
                mainHandler.post { setState(SessionVisualState.ERROR, msg) }
                false to msg
            }
        }
    }

    /**
     * Convenience fire-and-forget speak used by Chat auto-speak and Settings voice preview.
     */
    fun speak(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        pitch: Float = 1.0f,
        languageTag: String = "",
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null,
        useLocalFallbackOnly: Boolean = false
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        mainHandler.post { stopRecognizerInternal() }

        val shouldUseProvider = !useLocalFallbackOnly &&
            activeProvider != null &&
            (activeProvider.protocol == "openai_compat" || activeProvider.protocol == "gemini") &&
            (!apiKey.isNullOrBlank() || activeProvider.baseUrl.contains("localhost") || activeProvider.baseUrl.contains("127.0.0.1"))

        if (shouldUseProvider) {
            scope.launch {
                val (ok, msg) = speakWithResult(
                    text = clean,
                    voiceId = voiceId,
                    rate = rate,
                    pitch = pitch,
                    languageTag = languageTag,
                    activeProvider = activeProvider,
                    apiKey = apiKey,
                    useLocalFallbackOnly = false
                )
                if (!ok) {
                    _lastError.value = msg
                }
            }
            return
        }

        speakViaSystemTts(clean, voiceId, rate, pitch, languageTag)
    }

    private fun playOpenAiCompatTts(
        baseUrl: String,
        apiKey: String,
        voice: String,
        text: String,
        rate: Float
    ): Pair<Boolean, String> {
        return runCatching {
            val url = "${baseUrl.trim().trimEnd('/')}/audio/speech"
            val payload = JSONObject()
                .put("model", "tts-1")
                .put("input", text.take(1000))
                .put("voice", voice)
                .put("speed", rate.coerceIn(0.6f, 1.8f).toDouble())
                .toString()
            val req = Request.Builder()
                .url(url)
                .apply { if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer $apiKey") }
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(180)
                    val msg = if (resp.code == 404 || resp.code == 400) {
                        "Current model doesn't support AI Voice API. Select a Voice/TTS model in AI Providers or enable Offline Fallback."
                    } else {
                        "Provider TTS HTTP ${resp.code}: $err"
                    }
                    mainHandler.post { latchFatalVoiceError(msg, showFallbackBanner = resp.code == 404 || resp.code == 400) }
                    return@runCatching false to msg
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.isEmpty()) {
                    val msg = "Provider TTS returned empty audio."
                    mainHandler.post { latchFatalVoiceError(msg) }
                    return@runCatching false to msg
                }
                val tempAudio = File(context.cacheDir, "jarvis_tts_${System.currentTimeMillis()}.mp3")
                tempAudio.writeBytes(bytes)
                mainHandler.post {
                    runCatching {
                        stopAudioPlayback()
                        _voiceFallbackBanner.value = null
                        _state.value = SessionVisualState.SPEAKING
                        mediaPlayer = MediaPlayer().apply {
                            setDataSource(tempAudio.absolutePath)
                            setOnCompletionListener {
                                lastTtsFinishedAtMs = System.currentTimeMillis()
                                runCatching { tempAudio.delete() }
                                if (_state.value == SessionVisualState.SPEAKING) _state.value = SessionVisualState.IDLE
                            }
                            setOnErrorListener { _, _, _ ->
                                runCatching { tempAudio.delete() }
                                latchFatalVoiceError("Failed to play TTS audio.")
                                true
                            }
                            prepare()
                            start()
                        }
                    }.onFailure { e ->
                        runCatching { tempAudio.delete() }
                        latchFatalVoiceError(e.localizedMessage ?: "Audio playback failed.")
                    }
                }
                true to "Playing provider audio ($voice)..."
            }
        }.getOrElse { e ->
            val msg = "Provider TTS failed: ${e.localizedMessage ?: "network error"}"
            mainHandler.post { latchFatalVoiceError(msg) }
            false to msg
        }
    }

    /**
     * Gemini native audio output (responseModalities: ["AUDIO"]) decoded from 24kHz 16-bit PCM into AudioTrack.
     */
    private fun playGeminiNativeAudioTts(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        voiceName: String,
        text: String
    ): Pair<Boolean, String> {
        return runCatching {
            val base = baseUrl.trim().trimEnd('/')
            val normalizedInput = AiProviderClient.normalizeModelIdStatic(modelId, "gemini")
            val ttsModel = if (normalizedInput.lowercase().contains("tts") || normalizedInput.lowercase().contains("native-audio")) {
                normalizedInput
            } else {
                "gemini-2.5-flash-preview-tts"
            }
            val url = "$base/models/$ttsModel:generateContent?key=$apiKey"
            val payload = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text.take(1000))))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", voiceName)
                                )
                            )
                        )
                )
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = if (resp.code == 404 || resp.code == 400) {
                        "Current model doesn't support AI Voice API. Select a Voice/TTS model in AI Providers or enable Offline Fallback."
                    } else {
                        "Gemini TTS HTTP ${resp.code}: ${raw.take(200)}"
                    }
                    mainHandler.post { latchFatalVoiceError(msg, showFallbackBanner = resp.code == 404 || resp.code == 400) }
                    return@runCatching false to msg
                }
                val parts = JSONObject(raw)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: JSONArray()
                var pcmB64 = ""
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData")
                        ?: parts.optJSONObject(i)?.optJSONObject("inline_data")
                    val d = inline?.optString("data").orEmpty()
                    if (d.isNotBlank()) {
                        pcmB64 = d
                        break
                    }
                }
                if (pcmB64.isBlank()) {
                    val msg = "Current model doesn't support AI Voice API. Select a Voice/TTS model in AI Providers or enable Offline Fallback."
                    mainHandler.post { latchFatalVoiceError(msg, showFallbackBanner = true) }
                    return@runCatching false to msg
                }
                _voiceFallbackBanner.value = null
                val pcmBytes = Base64.decode(pcmB64, Base64.DEFAULT)
                playPcm24kMono(pcmBytes)
                true to "Playing Gemini native audio ($voiceName)..."
            }
        }.getOrElse { e ->
            val msg = "Gemini TTS failed: ${e.localizedMessage ?: "network error"}"
            mainHandler.post { latchFatalVoiceError(msg) }
            false to msg
        }
    }

    private fun playPcm24kMono(pcmBytes: ByteArray) {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcmBytes.size.coerceAtMost(48000))

        mainHandler.post {
            stopAudioPlayback()
            _state.value = SessionVisualState.SPEAKING
        }
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack = track
            track.play()
            track.write(pcmBytes, 0, pcmBytes.size)
            track.stop()
            track.release()
            if (audioTrack === track) audioTrack = null
            lastTtsFinishedAtMs = System.currentTimeMillis()
            mainHandler.post {
                if (_state.value == SessionVisualState.SPEAKING) {
                    _state.value = SessionVisualState.IDLE
                }
            }
        }.onFailure { e ->
            mainHandler.post {
                stopAudioPlayback()
                setState(SessionVisualState.ERROR, "AudioTrack failed: ${e.localizedMessage}")
            }
        }
    }

    private fun speakViaSystemTts(
        clean: String,
        voiceId: String,
        rate: Float,
        pitch: Float,
        languageTag: String
    ) {
        val engine = tts ?: return
        if (!_ttsReady.value) return
        mainHandler.post {
            runCatching {
                val chosen = _availableVoices.value.firstOrNull { !it.isApiVoice && it.id == voiceId }?.rawVoice
                if (chosen != null) {
                    engine.voice = chosen
                } else if (languageTag.isNotBlank()) {
                    engine.language = Locale.forLanguageTag(languageTag)
                }
                engine.setSpeechRate(rate.coerceIn(0.6f, 1.8f))
                engine.setPitch(pitch.coerceIn(0.6f, 1.6f))
                _state.value = SessionVisualState.SPEAKING
                engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
            }
        }
    }

    private fun stopAudioPlayback() {
        runCatching { tts?.stop() }
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null
        }
    }

    fun stopSpeaking() {
        mainHandler.post {
            stopAudioPlayback()
            if (_state.value == SessionVisualState.SPEAKING) {
                _state.value = SessionVisualState.INTERRUPTED
            }
            _audioLevel.value = 0f
        }
    }

    fun interrupt() {
        mainHandler.post {
            stopRecognizerInternal()
            releaseRecorder()
            stopAudioPlayback()
            _state.value = SessionVisualState.INTERRUPTED
            _audioLevel.value = 0f
        }
    }

    fun release() {
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            releaseRecorder()
            stopAudioPlayback()
            runCatching { tts?.shutdown() }
            abandonAudioFocus()
            recognizer = null
            tts = null
        }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .build()
            focusRequest = req
            runCatching { audioManager.requestAudioFocus(req) }
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { req -> runCatching { audioManager.abandonAudioFocusRequest(req) } }
            focusRequest = null
        }
    }

    private fun isDuplicateTranscript(text: String, nowMs: Long): Boolean {
        val norm = text.trim().lowercase(Locale.ROOT)
        if (norm.isEmpty()) return true
        val dup = norm == lastFinalTranscript && (nowMs - lastFinalTranscriptAtMs) < 1800L
        if (!dup) {
            lastFinalTranscript = norm
            lastFinalTranscriptAtMs = nowMs
        }
        return dup
    }

    private fun createListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (_state.value != SessionVisualState.SPEAKING) {
                _state.value = SessionVisualState.LISTENING
            }
        }

        override fun onBeginningOfSpeech() {
            if (_state.value != SessionVisualState.SPEAKING) {
                _state.value = SessionVisualState.LISTENING
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (_state.value == SessionVisualState.LISTENING) {
                _audioLevel.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (_state.value == SessionVisualState.LISTENING) {
                _state.value = SessionVisualState.TRANSCRIBING
            }
            _audioLevel.value = 0f
        }

        override fun onError(error: Int) {
            val msg = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Tap reactor to retry."
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
                SpeechRecognizer.ERROR_NETWORK -> "Network required for speech recognition."
                else -> "Voice input error ($error)."
            }
            _state.value = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                SessionVisualState.IDLE
            } else {
                SessionVisualState.ERROR
            }
            _lastError.value = msg
            _audioLevel.value = 0f
        }

        override fun onResults(results: Bundle?) {
            val now = System.currentTimeMillis()
            if (now - lastTtsFinishedAtMs < 350L || _state.value == SessionVisualState.SPEAKING) {
                return
            }
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
            _partialTranscript.value = text
            if (text.isNotBlank() && !isDuplicateTranscript(text, now)) {
                _state.value = SessionVisualState.UNDERSTANDING
                onFinalTranscript?.invoke(text)
            } else {
                _state.value = SessionVisualState.IDLE
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isNotBlank() && _state.value == SessionVisualState.LISTENING) {
                _partialTranscript.value = text
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
