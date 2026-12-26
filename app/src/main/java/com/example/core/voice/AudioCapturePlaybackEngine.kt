package com.example.core.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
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
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class AudioOutputRoute {
    SPEAKER,
    EARPIECE,
    BLUETOOTH
}

/**
 * Single-owner Android microphone capture and low-latency streaming playback engine.
 * - Uses a monotonic `captureSessionId` + lock object so a cancelled previous capture job
 *   can NEVER stop or release a newly created `AudioRecord` or `AudioTrack`.
 * - Verifies `RECORD_AUDIO` permission, `AudioRecord.STATE_INITIALIZED`, negative `read()` errors,
 *   and detects sustained silent/zero-PCM capture (>2.5s) to prevent infinite `LISTENING` hangs.
 * - Resets internal mute state cleanly on every fresh session start unless explicitly muted.
 * - Attaches hardware `AcousticEchoCanceler`, `NoiseSuppressor`, and `AutomaticGainControl`
 *   with safe availability checks and guaranteed `.release()`.
 * - Supports dynamic sample rates + pure-Kotlin PCM16 linear resampling (`16kHz <-> 24kHz`).
 */
class AudioCapturePlaybackEngine(
    context: Context,
    private val defaultInputSampleRateHz: Int = 16000,
    private val defaultOutputSampleRateHz: Int = 24000
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val captureLock = Any()
    private val captureSessionSeq = AtomicLong(0L)

    private val playbackLock = Any()
    private val playbackSessionSeq = AtomicLong(0L)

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
    private var playbackQueue: Channel<PlaybackItem> = Channel(Channel.UNLIMITED)
    private val playbackBurstSeq = AtomicLong(0L)
    private val totalFramesWritten = AtomicLong(0L)

    private val isCapturing = AtomicBoolean(false)
    private val isPlaying = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private val deviceCallbackRegistered = AtomicBoolean(false)
    @Volatile
    private var preferredFallbackRoute: AudioOutputRoute = AudioOutputRoute.SPEAKER
    @Volatile
    private var currentRoute: AudioOutputRoute = AudioOutputRoute.SPEAKER
    @Volatile
    private var routeChangeListener: ((AudioOutputRoute) -> Unit)? = null
    @Volatile
    private var latestPlaybackStateListener: ((Boolean) -> Unit)? = null

    private val audioDeviceCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshDynamicOutputRoute()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshDynamicOutputRoute()
            }
        }
    } else null

    private data class PlaybackItem(
        val pcm16: ByteArray,
        val sampleRateHz: Int,
        val onFirstAudible: (() -> Unit)?,
        val onPlaybackStateChanged: ((Boolean) -> Unit)?
    )

    val capturing: Boolean get() = isCapturing.get()
    val playing: Boolean get() = isPlaying.get()
    val muted: Boolean get() = isMuted.get()
    val activeOutputRoute: AudioOutputRoute get() = currentRoute
    val activeOutputSampleRateHz: Int get() = currentTrackSampleRate
    val currentCaptureSessionId: Long get() = captureSessionSeq.get()
    val currentPlaybackBurstId: Long get() = playbackBurstSeq.get()
    val totalWrittenFrames: Long get() = totalFramesWritten.get()

    fun isCaptureOwned(sessionId: Long): Boolean =
        sessionId > 0L && isCapturing.get() && captureSessionSeq.get() == sessionId

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
    }

    fun setOnFocusChange(listener: ((pausedByFocusLoss: Boolean) -> Unit)?) {
        focusLossHandler = listener
    }

    fun setOnRouteChanged(listener: ((AudioOutputRoute) -> Unit)?) {
        routeChangeListener = listener
    }

    fun registerDynamicRouting() {
        val cb = audioDeviceCallback ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && deviceCallbackRegistered.compareAndSet(false, true)) {
            runCatching {
                audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
            }
        }
    }

    fun unregisterDynamicRouting() {
        val cb = audioDeviceCallback ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && deviceCallbackRegistered.compareAndSet(true, false)) {
            runCatching {
                audioManager.unregisterAudioDeviceCallback(cb)
            }
        }
    }

    fun refreshDynamicOutputRoute(): AudioOutputRoute {
        val resolved = resolveConnectedRoute(audioManager, preferredFallbackRoute)
        if (resolved != currentRoute) {
            applyOutputRoute(resolved, updateFallback = false)
            routeChangeListener?.invoke(resolved)
        }
        return resolved
    }

    fun applyOutputRoute(route: AudioOutputRoute, updateFallback: Boolean = true) {
        if (updateFallback && route != AudioOutputRoute.BLUETOOTH) {
            preferredFallbackRoute = route
        }
        currentRoute = route
        runCatching {
            when (route) {
                AudioOutputRoute.SPEAKER -> {
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                }
                AudioOutputRoute.EARPIECE -> {
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                }
                AudioOutputRoute.BLUETOOTH -> {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                }
            }
        }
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

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Starts continuous PCM16 capture on `scope` under a unique monotonic `captureSessionId`.
     * Returns a [VoiceError] immediately if permission or hardware initialization fails,
     * or `null` once `AudioRecord` is initialized and actively recording.
     */
    @SuppressLint("MissingPermission")
    fun startCapture(
        scope: CoroutineScope = ownScope,
        sampleRateHz: Int = defaultInputSampleRateHz,
        chunkBytes: Int = (sampleRateHz / 10), // ~50ms at 16-bit mono
        resetMute: Boolean = true,
        onCaptureError: ((VoiceError) -> Unit)? = null,
        onPcmChunk: (pcm16: ByteArray, length: Int, rmsLevel: Float) -> Unit
    ): VoiceError? {
        if (!hasRecordAudioPermission()) {
            return VoiceError.MicPermissionDenied
        }

        val sessionId: Long
        val record: AudioRecord
        val effects: AudioEffectsBundle

        synchronized(captureLock) {
            stopCaptureLocked()
            if (resetMute) {
                isMuted.set(false)
            }
            val safeChunkBytes = chunkBytes.coerceAtLeast(640).let { if (it % 2 == 0) it else it + 1 }
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                return VoiceError.AudioHardwareFailure("Microphone buffer unavailable for ${sampleRateHz}Hz.")
            }

            val created = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, safeChunkBytes * 2)
                )
            } catch (se: SecurityException) {
                return VoiceError.MicPermissionDenied
            } catch (t: Throwable) {
                return VoiceError.AudioHardwareFailure(t.localizedMessage ?: "AudioRecord init failed")
            }

            if (created.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { created.release() }
                return VoiceError.AudioHardwareFailure("AudioRecord failed to initialize. Check if another app is using the mic.")
            }

            effects = attachAudioEffects(created.audioSessionId)
            try {
                created.startRecording()
            } catch (t: Throwable) {
                releaseEffects(effects)
                runCatching { created.release() }
                return VoiceError.AudioHardwareFailure(t.localizedMessage ?: "startRecording failed")
            }

            sessionId = captureSessionSeq.incrementAndGet()
            record = created
            audioRecord = created
            echoCanceler = effects.aec
            noiseSuppressor = effects.ns
            gainControl = effects.agc
            isCapturing.set(true)

            val job = scope.launch(Dispatchers.IO) {
                val buffer = ByteArray(safeChunkBytes)
                var silentStartMs = 0L
                var sawNonZeroFrame = false
                var reportedSilenceError = false
                try {
                    while (isActive && captureSessionSeq.get() == sessionId) {
                        val read = runCatching {
                            record.read(buffer, 0, buffer.size)
                        }.getOrDefault(AudioRecord.ERROR_INVALID_OPERATION)

                        if (captureSessionSeq.get() != sessionId) break

                        if (read > 0) {
                            if (isMuted.get()) {
                                silentStartMs = 0L
                                onPcmChunk(ByteArray(0), 0, 0f)
                                continue
                            }
                            val copy = buffer.copyOf(read)
                            val maxAbs = computePeakAbs(copy, read)
                            if (maxAbs > ZERO_PCM_PEAK_THRESHOLD) {
                                sawNonZeroFrame = true
                                silentStartMs = 0L
                            } else if (!sawNonZeroFrame && !reportedSilenceError) {
                                val now = System.currentTimeMillis()
                                if (silentStartMs == 0L) {
                                    silentStartMs = now
                                } else if (now - silentStartMs >= SILENT_MIC_TIMEOUT_MS) {
                                    reportedSilenceError = true
                                    onCaptureError?.invoke(
                                        VoiceError.AudioHardwareFailure(
                                            detail = "Microphone capturing silence or blocked by another app",
                                            failedStage = "Mic"
                                        )
                                    )
                                    break
                                }
                            }
                            val level = VoiceActivityDetector.computeNormalizedRms(copy, read)
                            onPcmChunk(copy, read, level)
                        } else if (
                            read == AudioRecord.ERROR_INVALID_OPERATION ||
                            read == AudioRecord.ERROR_BAD_VALUE ||
                            read == AudioRecord.ERROR_DEAD_OBJECT
                        ) {
                            onCaptureError?.invoke(
                                VoiceError.AudioHardwareFailure(
                                    detail = "Microphone read error (code $read)",
                                    failedStage = "Mic"
                                )
                            )
                            break
                        }
                    }
                } finally {
                    // Only release if THIS session still owns the hardware handle
                    synchronized(captureLock) {
                        if (captureSessionSeq.get() == sessionId) {
                            isCapturing.set(false)
                            releaseRecordAndEffectsLocked(record, effects)
                            if (audioRecord === record) {
                                audioRecord = null
                                echoCanceler = null
                                noiseSuppressor = null
                                gainControl = null
                            }
                        } else {
                            // Still guarantee our own local handle is released cleanly
                            releaseEffects(effects)
                            runCatching {
                                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                            }
                            runCatching { record.release() }
                        }
                    }
                }
            }
            captureJob = job
        }
        return null
    }

    fun stopCapture() {
        synchronized(captureLock) {
            stopCaptureLocked()
        }
    }

    private fun stopCaptureLocked() {
        // Bump sequence first so any active coroutine knows it no longer owns the slot
        captureSessionSeq.incrementAndGet()
        isCapturing.set(false)
        captureJob?.cancel()
        captureJob = null
        val rec = audioRecord
        val fx = AudioEffectsBundle(echoCanceler, noiseSuppressor, gainControl)
        audioRecord = null
        echoCanceler = null
        noiseSuppressor = null
        gainControl = null
        if (rec != null) {
            releaseRecordAndEffectsLocked(rec, fx)
        } else {
            releaseEffects(fx)
        }
    }

    private data class AudioEffectsBundle(
        val aec: AcousticEchoCanceler?,
        val ns: NoiseSuppressor?,
        val agc: AutomaticGainControl?
    )

    private fun attachAudioEffects(audioSessionId: Int): AudioEffectsBundle {
        val aec = if (runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)) {
            runCatching { AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val ns = if (runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
            runCatching { NoiseSuppressor.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val agc = if (runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false)) {
            runCatching { AutomaticGainControl.create(audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        return AudioEffectsBundle(aec, ns, agc)
    }

    private fun releaseEffects(bundle: AudioEffectsBundle) {
        runCatching { bundle.aec?.release() }
        runCatching { bundle.ns?.release() }
        runCatching { bundle.agc?.release() }
    }

    private fun releaseRecordAndEffectsLocked(record: AudioRecord, effects: AudioEffectsBundle) {
        releaseEffects(effects)
        runCatching {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        }
        runCatching { record.release() }
    }

    /**
     * Ensures the streaming [AudioTrack] playback loop is active and enqueues a PCM16 chunk.
     * Uses `AudioTrack.playbackHeadPosition` against `totalFramesWritten` to detect TRUE
     * speaker drain completion rather than firing `playing = false` the moment the last
     * chunk leaves the Kotlin channel.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun enqueuePlayback(
        pcm16: ByteArray,
        sampleRateHz: Int = defaultOutputSampleRateHz,
        scope: CoroutineScope = ownScope,
        onFirstAudible: (() -> Unit)? = null,
        onPlaybackStateChanged: ((playing: Boolean) -> Unit)? = null
    ) {
        if (pcm16.isEmpty()) return
        val (cleanPcm, effectiveRate) = normalizeAudioChunk(pcm16, sampleRateHz)
        if (cleanPcm.isEmpty()) return

        if (onPlaybackStateChanged != null) {
            latestPlaybackStateListener = onPlaybackStateChanged
        }
        registerDynamicRouting()

        synchronized(playbackLock) {
            if (playbackJob?.isActive != true) {
                val myPlaySeq = playbackSessionSeq.incrementAndGet()
                val queue = Channel<PlaybackItem>(Channel.UNLIMITED)
                playbackQueue = queue
                playbackJob = scope.launch(Dispatchers.IO) {
                    var activeItemListener: ((Boolean) -> Unit)? = onPlaybackStateChanged
                    try {
                        for (item in queue) {
                            if (!isActive || playbackSessionSeq.get() != myPlaySeq) break
                            val burstAtStart = playbackBurstSeq.get()
                            if (item.onPlaybackStateChanged != null) {
                                activeItemListener = item.onPlaybackStateChanged
                            }
                            val track = synchronized(playbackLock) {
                                ensureTrackLocked(item.sampleRateHz)
                            } ?: continue
                            val startingNewBurst = !isPlaying.getAndSet(true)
                            if (startingNewBurst) {
                                (activeItemListener ?: latestPlaybackStateListener)?.invoke(true)
                            }
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                runCatching { track.play() }
                            }
                            val bytes = item.pcm16
                            var offset = 0
                            var firedFirst = false
                            val burstStartHead = (runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L))
                            var burstFramesWritten = 0L
                            while (offset < bytes.size && isActive && isPlaying.get() &&
                                playbackSessionSeq.get() == myPlaySeq &&
                                playbackBurstSeq.get() == burstAtStart
                            ) {
                                val written = runCatching {
                                    track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
                                }.getOrDefault(-1)
                                if (written <= 0) break
                                val writtenFrames = (written / 2).toLong()
                                totalFramesWritten.addAndGet(writtenFrames)
                                burstFramesWritten += writtenFrames
                                if (!firedFirst) {
                                    firedFirst = true
                                    item.onFirstAudible?.invoke()
                                }
                                offset += written
                            }

                            // Wait for AudioTrack hardware head to finish draining this burst before signalling idle
                            if (queue.isEmpty && isPlaying.get() && playbackSessionSeq.get() == myPlaySeq && playbackBurstSeq.get() == burstAtStart) {
                                val maxWaitMs = ((burstFramesWritten * 1000L) / item.sampleRateHz.coerceAtLeast(8000)) + 260L
                                val waitStartMs = System.currentTimeMillis()
                                var lastDeltaHead = -1L
                                var stalledSinceMs = waitStartMs
                                while (isActive && queue.isEmpty && isPlaying.get() &&
                                    playbackSessionSeq.get() == myPlaySeq &&
                                    playbackBurstSeq.get() == burstAtStart
                                ) {
                                    val nowMs = System.currentTimeMillis()
                                    val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                                    val deltaHead = if (head >= burstStartHead) (head - burstStartHead) else head
                                    if (deltaHead != lastDeltaHead) {
                                        lastDeltaHead = deltaHead
                                        stalledSinceMs = nowMs
                                    }
                                    val elapsed = nowMs - waitStartMs
                                    val stalledMs = nowMs - stalledSinceMs
                                    if (PlaybackDrainTracker.isBurstDrained(
                                            burstWrittenFrames = burstFramesWritten,
                                            burstDeltaHeadFrames = deltaHead,
                                            elapsedWaitMs = elapsed,
                                            maxWaitMs = maxWaitMs,
                                            stalledForMs = stalledMs
                                        )
                                    ) {
                                        break
                                    }
                                    delay(15L)
                                }
                                if (queue.isEmpty && playbackBurstSeq.get() == burstAtStart && isPlaying.getAndSet(false)) {
                                    (activeItemListener ?: latestPlaybackStateListener)?.invoke(false)
                                }
                            }
                        }
                    } finally {
                        if (playbackSessionSeq.get() == myPlaySeq && isPlaying.getAndSet(false)) {
                            (activeItemListener ?: latestPlaybackStateListener)?.invoke(false)
                        }
                    }
                }
            }
            playbackQueue.trySend(PlaybackItem(cleanPcm, effectiveRate, onFirstAudible, onPlaybackStateChanged))
        }
    }

    /**
     * Instant barge-in flush: bumps burst sequence, drains queued chunks, resets written frame count,
     * and pauses/flushes `AudioTrack` cleanly without tearing down the reusable track handle.
     */
    fun flushPlayback() {
        synchronized(playbackLock) {
            playbackBurstSeq.incrementAndGet()
            isPlaying.set(false)
            totalFramesWritten.set(0L)
            while (playbackQueue.tryReceive().isSuccess) {
                // Drain queued audio chunks immediately
            }
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
            }
        }
    }

    fun releasePlayback() {
        synchronized(playbackLock) {
            playbackSessionSeq.incrementAndGet()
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
    }

    fun releaseAll() {
        unregisterDynamicRouting()
        stopCapture()
        releasePlayback()
        abandonAudioFocus()
        focusLossHandler = null
        routeChangeListener = null
        latestPlaybackStateListener = null
    }

    private fun ensureTrackLocked(sampleRateHz: Int): AudioTrack? {
        if (audioTrack != null && currentTrackSampleRate == sampleRateHz) return audioTrack
        val old = audioTrack
        audioTrack = null
        totalFramesWritten.set(0L)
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
        ).coerceAtLeast(sampleRateHz / 10 * 2) // Low-latency ~100ms base frame buffer
        val created = runCatching {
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
        audioTrack = created
        return created
    }

    companion object {
        const val ZERO_PCM_PEAK_THRESHOLD = 4
        const val SILENT_MIC_TIMEOUT_MS = 2500L

        internal fun selectOutputRouteFromDeviceTypes(
            outputDeviceTypes: Collection<Int>,
            fallback: AudioOutputRoute = AudioOutputRoute.SPEAKER
        ): AudioOutputRoute {
            val hasBluetooth = outputDeviceTypes.any { type ->
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                        ))
            }
            if (hasBluetooth) return AudioOutputRoute.BLUETOOTH
            val hasWiredHeadset = outputDeviceTypes.any { type ->
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && (
                        type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            type == AudioDeviceInfo.TYPE_USB_DEVICE
                        ))
            }
            if (hasWiredHeadset) return AudioOutputRoute.EARPIECE
            return fallback
        }

        private fun resolveConnectedRoute(
            audioManager: AudioManager,
            fallback: AudioOutputRoute
        ): AudioOutputRoute {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return fallback
            val types = runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            }.getOrDefault(emptyList())
            return selectOutputRouteFromDeviceTypes(types, fallback)
        }

        fun computePeakAbs(pcm16: ByteArray, length: Int = pcm16.size): Int {
            var peak = 0
            var i = 0
            while (i + 1 < length) {
                val lo = pcm16[i].toInt() and 0xFF
                val hi = pcm16[i + 1].toInt()
                val sample = abs(((hi shl 8) or lo).toShort().toInt())
                if (sample > peak) peak = sample
                i += 2
            }
            return peak
        }

        /**
         * Strips a standard RIFF/WAVE header if present and extracts its embedded sample rate.
         */
        fun normalizeAudioChunk(bytes: ByteArray, defaultSampleRateHz: Int): Pair<ByteArray, Int> {
            if (bytes.size > 44 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'A'.code.toByte() &&
                bytes[10] == 'V'.code.toByte() &&
                bytes[11] == 'E'.code.toByte()
            ) {
                val rate = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    .takeIf { it in 8000..48000 } ?: defaultSampleRateHz
                // Locate "data" subchunk
                var idx = 12
                while (idx + 8 <= bytes.size) {
                    val id = String(bytes, idx, 4, Charsets.US_ASCII)
                    val sz = ByteBuffer.wrap(bytes, idx + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (id == "data") {
                        val start = idx + 8
                        val end = if (sz > 0) (start + sz).coerceAtMost(bytes.size) else bytes.size
                        return bytes.copyOfRange(start, end) to rate
                    }
                    idx += 8 + sz.coerceAtLeast(0)
                }
                return bytes.copyOfRange(44, bytes.size) to rate
            }
            return bytes to defaultSampleRateHz
        }

        /**
         * Pure-Kotlin linear resampler for Mono PCM16 (e.g., 16kHz -> 24kHz for OpenAI Realtime).
         */
        fun resamplePcm16(pcm16: ByteArray, fromRateHz: Int, toRateHz: Int): ByteArray {
            if (fromRateHz <= 0 || toRateHz <= 0 || fromRateHz == toRateHz || pcm16.size < 4) {
                return pcm16
            }
            val inSamples = pcm16.size / 2
            val ratio = fromRateHz.toDouble() / toRateHz.toDouble()
            val outSamples = (inSamples / ratio).toInt().coerceAtLeast(1)
            val out = ByteArray(outSamples * 2)
            val inBuf = ByteBuffer.wrap(pcm16, 0, inSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
            val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            val src = ShortArray(inSamples)
            for (i in 0 until inSamples) src[i] = inBuf.short
            for (i in 0 until outSamples) {
                val pos = i * ratio
                val idx0 = pos.toInt().coerceIn(0, inSamples - 1)
                val idx1 = (idx0 + 1).coerceIn(0, inSamples - 1)
                val frac = pos - idx0
                val sample = (src[idx0] * (1.0 - frac) + src[idx1] * frac).toInt().coerceIn(-32768, 32767)
                outBuf.putShort(sample.toShort())
            }
            return out
        }

        /**
         * Tracks sustained silent/zero PCM frames deterministically (unit-testable).
         */
        class SilenceCaptureMonitor(private val timeoutMs: Long = SILENT_MIC_TIMEOUT_MS) {
            private var sawNonZero = false
            private var silentSinceMs = 0L

            fun reset() {
                sawNonZero = false
                silentSinceMs = 0L
            }

            /**
             * Returns `true` if the mic has delivered only zero/near-zero frames for >= [timeoutMs].
             */
            fun recordFrame(pcm16: ByteArray, length: Int, nowMs: Long): Boolean {
                if (sawNonZero) return false
                val peak = computePeakAbs(pcm16, length)
                if (peak > ZERO_PCM_PEAK_THRESHOLD) {
                    sawNonZero = true
                    silentSinceMs = 0L
                    return false
                }
                if (silentSinceMs == 0L) {
                    silentSinceMs = nowMs
                    return false
                }
                return (nowMs - silentSinceMs) >= timeoutMs
            }
        }

        /**
         * Pure-Kotlin evaluator verifying true `AudioTrack` drain completion using written frames vs
         * `playbackHeadPosition` with a bounded safety ceiling so playback never prematurely reports finished.
         */
        object PlaybackDrainTracker {
            fun isDrained(
                writtenFrames: Long,
                playbackHeadFrames: Long,
                elapsedWaitMs: Long,
                maxWaitMs: Long
            ): Boolean {
                if (writtenFrames <= 0L) return true
                if (playbackHeadFrames >= writtenFrames) return true
                return elapsedWaitMs >= maxWaitMs
            }

            fun isBurstDrained(
                burstWrittenFrames: Long,
                burstDeltaHeadFrames: Long,
                elapsedWaitMs: Long,
                maxWaitMs: Long,
                stalledForMs: Long = 0L,
                stallThresholdMs: Long = 220L
            ): Boolean {
                if (burstWrittenFrames <= 0L) return true
                if (burstDeltaHeadFrames >= burstWrittenFrames) return true
                if (stalledForMs >= stallThresholdMs && elapsedWaitMs >= stallThresholdMs) return true
                return elapsedWaitMs >= maxWaitMs
            }
        }
    }
}
