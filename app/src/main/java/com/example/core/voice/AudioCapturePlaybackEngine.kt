package com.example.core.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-owner Android microphone capture and low-latency streaming playback engine.
 * - Captures 16kHz Mono PCM16 via `VOICE_COMMUNICATION`.
 * - Attaches hardware AcousticEchoCanceler, NoiseSuppressor, and AutomaticGainControl when available.
 * - Plays incoming PCM16 chunks immediately via `AudioTrack` (`MODE_STREAM`, `USAGE_VOICE_COMMUNICATION`).
 * - Manages `AudioFocusRequest` cleanly across incoming call focus losses.
 * - Guarantees resource release via `try/finally` so the mic is never leaked.
 */
class AudioCapturePlaybackEngine(
    context: Context,
    private val inputSampleRateHz: Int = 16000,
    private val defaultOutputSampleRateHz: Int = 24000
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var focusRequest: AudioFocusRequest? = null
    private var focusLossHandler: ((pausedByFocusLoss: Boolean) -> Unit)? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                flushPlayback()
                focusLossHandler?.invoke(true)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusLossHandler?.invoke(false)
            }
        }
    }

    @Volatile
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var currentTrackSampleRate: Int = defaultOutputSampleRateHz

    private var captureJob: Job? = null
    private var playbackJob: Job? = null
    private var playbackQueue: Channel<Pair<ByteArray, Int>> = Channel(Channel.UNLIMITED)

    private val isCapturing = AtomicBoolean(false)
    private val isPlaying = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)

    val capturing: Boolean get() = isCapturing.get()
    val playing: Boolean get() = isPlaying.get()

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
    }

    fun setOnFocusChange(listener: ((pausedByFocusLoss: Boolean) -> Unit)?) {
        focusLossHandler = listener
    }

    fun requestAudioFocus(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest != null) return@runCatching true
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = req
                val res = audioManager.requestAudioFocus(req)
                res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }.getOrDefault(false)
    }

    fun abandonAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(focusListener)
            }
        }
    }

    /**
     * Starts continuous 16kHz Mono PCM16 capture on `scope` (guaranteed cleanup on cancel/error).
     * Returns a [VoiceError] if hardware initialization or mic permission fails, or null on success.
     */
    @SuppressLint("MissingPermission")
    fun startCapture(
        scope: CoroutineScope = ownScope,
        chunkBytes: Int = 1600, // ~50ms at 16kHz mono PCM16
        onPcmChunk: (pcm16: ByteArray, length: Int, rmsLevel: Float) -> Unit
    ): VoiceError? {
        stopCapture()
        val minBuf = AudioRecord.getMinBufferSize(
            inputSampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            return VoiceError.AudioHardwareFailure("Microphone buffer unavailable")
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                inputSampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, chunkBytes * 2)
            )
        } catch (se: SecurityException) {
            return VoiceError.MicPermissionDenied
        } catch (t: Throwable) {
            return VoiceError.AudioHardwareFailure(t.localizedMessage ?: "AudioRecord init failed")
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return VoiceError.AudioHardwareFailure("AudioRecord failed to initialize")
        }

        attachAudioEffects(record.audioSessionId)
        audioRecord = record

        try {
            record.startRecording()
        } catch (t: Throwable) {
            releaseRecordAndEffects()
            return VoiceError.AudioHardwareFailure(t.localizedMessage ?: "startRecording failed")
        }

        isCapturing.set(true)
        captureJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(chunkBytes)
            try {
                while (isActive && isCapturing.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        if (isMuted.get()) {
                            onPcmChunk(ByteArray(0), 0, 0f)
                            continue
                        }
                        val copy = buffer.copyOf(read)
                        val level = VoiceActivityDetector.computeNormalizedRms(copy, read)
                        onPcmChunk(copy, read, level)
                    } else if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        break
                    }
                }
            } finally {
                isCapturing.set(false)
                releaseRecordAndEffects()
            }
        }
        return null
    }

    fun stopCapture() {
        isCapturing.set(false)
        captureJob?.cancel()
        captureJob = null
        releaseRecordAndEffects()
    }

    private fun attachAudioEffects(audioSessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            runCatching {
                gainControl = AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
            }
        }
    }

    private fun releaseRecordAndEffects() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { gainControl?.release() }
        gainControl = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
        }
    }

    /**
     * Ensures the streaming [AudioTrack] playback loop is active and enqueues a PCM16 chunk.
     */
    fun enqueuePlayback(
        pcm16: ByteArray,
        sampleRateHz: Int = defaultOutputSampleRateHz,
        scope: CoroutineScope = ownScope,
        onPlaybackStateChanged: ((playing: Boolean) -> Unit)? = null
    ) {
        if (pcm16.isEmpty()) return
        if (playbackJob?.isActive != true) {
            playbackQueue = Channel(Channel.UNLIMITED)
            playbackJob = scope.launch(Dispatchers.IO) {
                try {
                    for ((bytes, rate) in playbackQueue) {
                        if (!isActive) break
                        ensureTrack(rate)
                        val track = audioTrack ?: continue
                        if (!isPlaying.getAndSet(true)) {
                            onPlaybackStateChanged?.invoke(true)
                        }
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            runCatching { track.play() }
                        }
                        var offset = 0
                        while (offset < bytes.size && isActive && isPlaying.get()) {
                            val written = runCatching {
                                track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
                            }.getOrDefault(-1)
                            if (written <= 0) break
                            offset += written
                        }
                        if (playbackQueue.isEmpty && isPlaying.getAndSet(false)) {
                            onPlaybackStateChanged?.invoke(false)
                        }
                    }
                } finally {
                    if (isPlaying.getAndSet(false)) {
                        onPlaybackStateChanged?.invoke(false)
                    }
                }
            }
        }
        playbackQueue.trySend(pcm16 to sampleRateHz)
    }

    /**
     * Instant barge-in flush: clears pending chunks and immediately pauses/flushes `AudioTrack`.
     */
    fun flushPlayback() {
        isPlaying.set(false)
        while (playbackQueue.tryReceive().isSuccess) {
            // Drain queued audio chunks immediately
        }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun releasePlayback() {
        isPlaying.set(false)
        playbackJob?.cancel()
        playbackJob = null
        while (playbackQueue.tryReceive().isSuccess) {
            // Drain
        }
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching {
                track.pause()
                track.flush()
                track.release()
            }
        }
    }

    fun releaseAll() {
        stopCapture()
        releasePlayback()
        abandonAudioFocus()
        focusLossHandler = null
    }

    private fun ensureTrack(sampleRateHz: Int) {
        if (audioTrack != null && currentTrackSampleRate == sampleRateHz) return
        val old = audioTrack
        audioTrack = null
        if (old != null) {
            runCatching {
                old.pause()
                old.flush()
                old.release()
            }
        }
        currentTrackSampleRate = sampleRateHz
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRateHz / 5 * 2) // >= ~200ms buffer
        audioTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        }.getOrNull()
    }
}
