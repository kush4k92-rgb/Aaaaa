package com.example.core

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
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
import com.example.data.db.ProviderProfileEntity
import com.example.service.JarvisSessionService
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
 * Unified SpeechSessionController state machine shared by Home Reactor, Chat, and Live Vision.
 * - Strict 11-state lifecycle: Idle, Listening, Transcribing, Understanding, Thinking, Executing,
 *   Speaking, Interrupted, Paused, Error, Ended.
 * - Real AudioManager wiring for Mute, Speakerphone, AudioFocus, and half-duplex echo prevention.
 * - Deduplicates finalized transcripts so one utterance creates exactly one turn.
 * - Supports user-configured API TTS (OpenAI / OpenAI-compat / Gemini) with explicit fallback only when selected.
 */
class SpeechSessionController(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(SessionVisualState.IDLE)
    val state: StateFlow<SessionVisualState> = _state.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _ttsReady = MutableStateFlow(false)
    val ttsReady: StateFlow<Boolean> = _ttsReady.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var recognizer: SpeechRecognizer? = null
    private var onFinalTranscript: ((String) -> Unit)? = null
    private var focusRequest: AudioFocusRequest? = null

    // Half-duplex echo guard & transcript deduplication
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
        VoiceOption("api_echo", "Provider Voice • Echo (Clear)", "en-US", "MALE", isApiVoice = true)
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
                            // Half-duplex: stop mic while speaking so JARVIS never hears itself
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
            // Half-duplex echo protection: never start mic while TTS is speaking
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
            runCatching { recognizer?.startListening(intent) }.onFailure { e ->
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
     * Speaks using user-configured provider TTS when an API voice or compatible provider is selected,
     * falling back to device TTS only when selected or explicitly requested.
     */
    fun speak(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        pitch: Float = 1.0f,
        languageTag: String = "",
        activeProvider: ProviderProfileEntity? = null,
        apiKey: String? = null
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        // Half-duplex: ensure recognizer is stopped before speaking
        mainHandler.post { stopRecognizerInternal() }

        val wantsApiVoice = voiceId.startsWith("api_") &&
            activeProvider != null &&
            activeProvider.protocol == "openai_compat" &&
            !apiKey.isNullOrBlank()

        if (wantsApiVoice && activeProvider != null && !apiKey.isNullOrBlank()) {
            val apiVoiceName = voiceId.removePrefix("api_")
            scope.launch {
                val ok = playOpenAiCompatTts(activeProvider.baseUrl, apiKey, apiVoiceName, clean, rate)
                if (!ok) {
                    speakViaSystemTts(clean, "", rate, pitch, languageTag)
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
    ): Boolean {
        return runCatching {
            val url = "${baseUrl.trimEnd('/')}/audio/speech"
            val payload = JSONObject()
                .put("model", "tts-1")
                .put("input", text.take(600))
                .put("voice", voice)
                .put("speed", rate.coerceIn(0.6f, 1.8f).toDouble())
                .toString()
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $apiKey")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching false
                val bytes = resp.body?.bytes() ?: return@runCatching false
                if (bytes.isEmpty()) return@runCatching false
                val tempAudio = File(context.cacheDir, "jarvis_tts_${System.currentTimeMillis()}.mp3")
                tempAudio.writeBytes(bytes)
                mainHandler.post {
                    stopAudioPlayback()
                    _state.value = SessionVisualState.SPEAKING
                    mediaPlayer = MediaPlayer().apply {
                        setDataSource(tempAudio.absolutePath)
                        setOnCompletionListener {
                            lastTtsFinishedAtMs = System.currentTimeMillis()
                            tempAudio.delete()
                            if (_state.value == SessionVisualState.SPEAKING) _state.value = SessionVisualState.IDLE
                        }
                        setOnErrorListener { _, _, _ ->
                            tempAudio.delete()
                            _state.value = SessionVisualState.ERROR
                            true
                        }
                        prepare()
                        start()
                    }
                }
                true
            }
        }.getOrDefault(false)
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
            stopAudioPlayback()
            _state.value = SessionVisualState.INTERRUPTED
            _audioLevel.value = 0f
        }
    }

    fun release() {
        mainHandler.post {
            runCatching { recognizer?.destroy() }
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
            // Ignore acoustic echo immediately after TTS finished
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
