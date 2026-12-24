package com.example.core

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.example.ui.components.SessionVisualState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

data class VoiceOption(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String, // "MALE" or "FEMALE"
    val rawVoice: Voice?
)

/**
 * Unified SpeechSessionController state machine shared by Home Reactor, Chat, and Live Vision.
 * Supports all 11 states: Idle, Listening, Transcribing, Understanding, Thinking, Executing,
 * Speaking, Interrupted, Paused, Error, Ended.
 */
class SpeechSessionController(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())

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

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var onFinalTranscript: ((String) -> Unit)? = null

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
                            _state.value = SessionVisualState.SPEAKING
                        }

                        override fun onDone(utteranceId: String?) {
                            if (_state.value == SessionVisualState.SPEAKING) {
                                _state.value = SessionVisualState.IDLE
                            }
                            _audioLevel.value = 0f
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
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
        val filtered = voices
            .filter { v -> priorityLocales.any { v.locale.language.startsWith(it, ignoreCase = true) } }
            .take(36)
            .map { v ->
                val nameLower = v.name.lowercase(Locale.ROOT)
                val guessedGender = if (
                    nameLower.contains("male") && !nameLower.contains("female") ||
                    nameLower.contains("-m-") || nameLower.endsWith("b") || nameLower.endsWith("d") ||
                    nameLower.contains("sfg") || nameLower.contains("iod") || nameLower.contains("hid")
                ) "MALE" else "FEMALE"
                VoiceOption(
                    id = v.name,
                    displayName = "${v.locale.displayLanguage} (${v.locale.country.ifEmpty { "SYS" }}) • ${v.name.takeLast(8)}",
                    locale = v.locale.toLanguageTag(),
                    gender = guessedGender,
                    rawVoice = v
                )
            }
        _availableVoices.value = filtered
    }

    fun setState(newState: SessionVisualState, error: String? = null) {
        _state.value = newState
        _lastError.value = error
        if (newState == SessionVisualState.IDLE || newState == SessionVisualState.PAUSED || newState == SessionVisualState.ENDED) {
            _audioLevel.value = 0f
        }
    }

    fun startListening(languageTag: String, onResult: (String) -> Unit) {
        mainHandler.post {
            onFinalTranscript = onResult
            stopSpeaking()
            _lastError.value = null
            _partialTranscript.value = ""

            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _state.value = SessionVisualState.ERROR
                _lastError.value = "Speech recognition service unavailable on this device."
                return@post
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
            runCatching { recognizer?.stopListening() }
            if (_state.value == SessionVisualState.LISTENING) {
                _state.value = SessionVisualState.IDLE
            }
            _audioLevel.value = 0f
        }
    }

    fun speak(
        text: String,
        voiceId: String = "",
        rate: Float = 1.0f,
        pitch: Float = 1.0f,
        languageTag: String = ""
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val engine = tts ?: return
        if (!_ttsReady.value) return

        mainHandler.post {
            runCatching {
                val chosen = _availableVoices.value.firstOrNull { it.id == voiceId }?.rawVoice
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

    fun stopSpeaking() {
        mainHandler.post {
            runCatching { tts?.stop() }
            if (_state.value == SessionVisualState.SPEAKING) {
                _state.value = SessionVisualState.INTERRUPTED
            }
            _audioLevel.value = 0f
        }
    }

    fun interrupt() {
        stopListening()
        stopSpeaking()
        _state.value = SessionVisualState.INTERRUPTED
    }

    fun release() {
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            runCatching { tts?.shutdown() }
            recognizer = null
            tts = null
        }
    }

    private fun createListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            _state.value = SessionVisualState.LISTENING
        }

        override fun onBeginningOfSpeech() {
            _state.value = SessionVisualState.LISTENING
        }

        override fun onRmsChanged(rmsdB: Float) {
            _audioLevel.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            _state.value = SessionVisualState.TRANSCRIBING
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
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            _partialTranscript.value = text
            if (text.isNotBlank()) {
                _state.value = SessionVisualState.UNDERSTANDING
                onFinalTranscript?.invoke(text)
            } else {
                _state.value = SessionVisualState.IDLE
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isNotBlank()) _partialTranscript.value = text
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }
}
