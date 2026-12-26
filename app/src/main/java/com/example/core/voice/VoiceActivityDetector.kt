package com.example.core.voice

import kotlin.math.sqrt

/**
 * Deterministic signals produced by [VoiceActivityDetector] on each incoming audio frame.
 */
sealed interface VadSignal {
    data object SpeechStart : VadSignal
    data object SpeechEnd : VadSignal
    data object BargeInDetected : VadSignal
}

/**
 * Fixed-capacity circular PCM16 buffer (default 350ms @ 16kHz Mono = 11,200 bytes)
 * preserving leading audio before speech onset so first syllables ("Haan", "Hello", "Kya")
 * are never clipped.
 */
class PreRollPcmBuffer(
    capacityMs: Int = 350,
    sampleRateHz: Int = 16000,
    channels: Int = 1
) {
    private val capacityBytes: Int = ((sampleRateHz * channels * 2L * capacityMs) / 1000L)
        .toInt()
        .coerceAtLeast(640)
        .let { if (it % 2 == 0) it else it + 1 }

    private val ring = ByteArray(capacityBytes)
    private var writePos = 0
    private var filledBytes = 0

    fun write(pcm: ByteArray, length: Int = pcm.size) {
        if (length <= 0 || pcm.isEmpty()) return
        val len = length.coerceAtMost(pcm.size)
        synchronized(this) {
            if (len >= capacityBytes) {
                val start = len - capacityBytes
                System.arraycopy(pcm, start, ring, 0, capacityBytes)
                writePos = 0
                filledBytes = capacityBytes
                return
            }
            val firstPart = (capacityBytes - writePos).coerceAtMost(len)
            System.arraycopy(pcm, 0, ring, writePos, firstPart)
            val remaining = len - firstPart
            if (remaining > 0) {
                System.arraycopy(pcm, firstPart, ring, 0, remaining)
            }
            writePos = (writePos + len) % capacityBytes
            filledBytes = (filledBytes + len).coerceAtMost(capacityBytes)
        }
    }

    /**
     * Returns oldest-to-newest pre-roll PCM bytes and clears the ring buffer.
     */
    fun drain(): ByteArray = synchronized(this) {
        if (filledBytes == 0) return ByteArray(0)
        val out = ByteArray(filledBytes)
        if (filledBytes < capacityBytes) {
            val start = (writePos - filledBytes + capacityBytes) % capacityBytes
            if (start + filledBytes <= capacityBytes) {
                System.arraycopy(ring, start, out, 0, filledBytes)
            } else {
                val tail = capacityBytes - start
                System.arraycopy(ring, start, out, 0, tail)
                System.arraycopy(ring, 0, out, tail, filledBytes - tail)
            }
        } else {
            val tail = capacityBytes - writePos
            System.arraycopy(ring, writePos, out, 0, tail)
            System.arraycopy(ring, 0, out, tail, writePos)
        }
        writePos = 0
        filledBytes = 0
        out
    }

    fun clear() = synchronized(this) {
        writePos = 0
        filledBytes = 0
    }
}

/**
 * Pure-Kotlin, adaptive Voice Activity Detector tuned for low-latency Hindi, Hinglish, Bhojpuri,
 * English, and mixed conversational speech:
 * - 350ms circular pre-roll PCM buffer so the very first syllable is never clipped.
 * - Adaptive endpointing silence tails (unless explicitly overridden by `endOfSpeechSilenceMs`):
 *   - Short complete commands ("haan", "nahi", "ruko", "stop", "hello", "ok"): ~520ms (450–600ms).
 *   - Normal complete sentences: ~800ms (700–900ms).
 *   - Hesitations, trailing conjunctions/fillers ("aur", "lekin", "toh", "matlab", "umm", "and", "but"),
 *     or mid-sentence pauses ("ruk-ruk ke bolna"): extends smoothly to ~1600ms (1400–1800ms).
 * - Bounded max utterance guard (default 30s).
 * - Sustained barge-in detection during SPEAKING (>= 180ms above AEC-adjusted RMS floor).
 */
class VoiceActivityDetector(
    val minSpeechMs: Long = 160L,
    val endOfSpeechSilenceMs: Long? = null,
    @Volatile var shortCommandSilenceMs: Long = 380L,
    @Volatile var normalSentenceSilenceMs: Long = 580L,
    @Volatile var hesitationSilenceMs: Long = 1150L,
    val maxUtteranceMs: Long = 30_000L,
    val bargeInHoldMs: Long = 165L,
    val baseSpeechThreshold: Float = 0.052f,
    val baseBargeInThreshold: Float = 0.145f,
    val noiseFloorMultiplier: Float = 2.3f,
    val bargeInNoiseMultiplier: Float = 3.5f,
    preRollMs: Int = 350,
    sampleRateHz: Int = 16000
) {
    private val preRollBuffer = PreRollPcmBuffer(capacityMs = preRollMs, sampleRateHz = sampleRateHz)

    var noiseFloor: Float = 0.014f
        private set

    var smoothedRms: Float = 0f
        private set

    var isSpeechActive: Boolean = false
        private set

    var lastCommitSilenceMs: Long = 0L
        private set

    private var speechStartedAtMs: Long = 0L
    private var lastSpeechAtMs: Long = 0L
    private var internalSilenceStartMs: Long = 0L
    private var internalPauseCount: Int = 0
    private var activeSpeechFramesMs: Long = 0L
    private var lastFrameAtMs: Long = 0L
    private var bargeInStartedAtMs: Long = 0L
    private var bargeInEmittedForCurrentBurst: Boolean = false

    fun reset() {
        isSpeechActive = false
        smoothedRms = 0f
        speechStartedAtMs = 0L
        lastSpeechAtMs = 0L
        internalSilenceStartMs = 0L
        internalPauseCount = 0
        activeSpeechFramesMs = 0L
        lastFrameAtMs = 0L
        bargeInStartedAtMs = 0L
        bargeInEmittedForCurrentBurst = false
        preRollBuffer.clear()
    }

    /**
     * Resets post-playback echo gate, active speech, pause, barge-in, and pre-roll state after an
     * assistant turn finishes draining while preserving the calibrated ambient [noiseFloor].
     * Ensures Turn 2, 3, 4+ begin cleanly with zero stale barge-in or speech-onset latches.
     */
    fun resetAfterAssistantTurn() {
        isSpeechActive = false
        smoothedRms = noiseFloor
        speechStartedAtMs = 0L
        lastSpeechAtMs = 0L
        internalSilenceStartMs = 0L
        internalPauseCount = 0
        activeSpeechFramesMs = 0L
        lastFrameAtMs = 0L
        bargeInStartedAtMs = 0L
        bargeInEmittedForCurrentBurst = false
        preRollBuffer.clear()
    }

    fun applyResponseSpeedTarget(targetSec: Int) {
        val profile = silenceProfileForTargetSec(targetSec)
        shortCommandSilenceMs = profile.shortMs
        normalSentenceSilenceMs = profile.normalMs
        hesitationSilenceMs = profile.hesitationMs
    }

    fun pushPreRollFrame(pcm16: ByteArray, length: Int = pcm16.size) {
        if (!isSpeechActive && length > 0) {
            preRollBuffer.write(pcm16, length)
        }
    }

    fun drainPreRoll(): ByteArray = preRollBuffer.drain()

    fun currentSpeechThreshold(): Float =
        maxOf(baseSpeechThreshold, noiseFloor * noiseFloorMultiplier).coerceIn(0.035f, 0.45f)

    fun currentBargeInThreshold(): Float =
        maxOf(baseBargeInThreshold, noiseFloor * bargeInNoiseMultiplier).coerceIn(0.10f, 0.65f)

    /**
     * Computes adaptive end-of-speech silence tail in milliseconds based on:
     * 1) Explicit [endOfSpeechSilenceMs] override if caller locked a fixed timeout.
     * 2) Trailing hesitation / filler / conjunction words or prior mid-sentence pauses.
     * 3) Short complete commands vs ordinary multi-word sentences.
     */
    fun adaptiveSilenceTargetMs(partialTranscriptHint: String = ""): Long {
        if (endOfSpeechSilenceMs != null) return endOfSpeechSilenceMs
        val cleanHint = partialTranscriptHint.trim().lowercase()
        if (cleanHint.isNotEmpty()) {
            val words = cleanHint.split(Regex("\\s+")).filter { it.isNotBlank() }
            val lastWord = words.lastOrNull()?.trimEnd(',', '.', '?', '!', '।', ':').orEmpty()
            if (lastWord in HESITATION_WORDS || cleanHint.endsWith("...") || cleanHint.endsWith(",")) {
                return hesitationSilenceMs
            }
            if (words.size <= 2 && lastWord in SHORT_COMMAND_WORDS) {
                return shortCommandSilenceMs
            }
        }
        if (internalPauseCount >= 1) {
            // User spoke, paused briefly (>200ms), and resumed ("ruk-ruk ke bolna") -> be patient
            return hesitationSilenceMs
        }
        val spokenMs = (lastSpeechAtMs - speechStartedAtMs).coerceAtLeast(0L)
        return if (spokenMs in 1L..850L && cleanHint.split(Regex("\\s+")).count { it.isNotBlank() } <= 3) {
            shortCommandSilenceMs
        } else {
            normalSentenceSilenceMs
        }
    }

    /**
     * Evaluates a normalized RMS energy frame (`0f..1f`).
     * When [isAssistantSpeaking] is true, watches for sustained barge-in instead of normal turn end.
     */
    fun processFrame(
        rmsLevel: Float,
        nowMs: Long,
        isAssistantSpeaking: Boolean,
        partialTranscriptHint: String = ""
    ): List<VadSignal> {
        val level = rmsLevel.coerceIn(0f, 1f)
        val deltaMs = if (lastFrameAtMs in 1L until nowMs) (nowMs - lastFrameAtMs).coerceAtMost(200L) else 40L
        lastFrameAtMs = nowMs

        // Light attack/release smoothing to catch soft onsets without dragging silence tail
        smoothedRms = if (level >= smoothedRms) {
            smoothedRms * 0.25f + level * 0.75f
        } else {
            smoothedRms * 0.55f + level * 0.45f
        }
        val effective = maxOf(level, smoothedRms)
        val signals = mutableListOf<VadSignal>()

        if (isAssistantSpeaking) {
            val threshold = currentBargeInThreshold()
            if (level >= threshold) {
                if (bargeInStartedAtMs == 0L) {
                    bargeInStartedAtMs = nowMs
                }
                if (!bargeInEmittedForCurrentBurst && (nowMs - bargeInStartedAtMs) >= bargeInHoldMs) {
                    bargeInEmittedForCurrentBurst = true
                    isSpeechActive = true
                    speechStartedAtMs = nowMs
                    lastSpeechAtMs = nowMs
                    internalSilenceStartMs = 0L
                    internalPauseCount = 0
                    activeSpeechFramesMs = deltaMs
                    signals += VadSignal.BargeInDetected
                }
            } else {
                bargeInStartedAtMs = 0L
                bargeInEmittedForCurrentBurst = false
            }
            return signals
        }

        bargeInStartedAtMs = 0L
        bargeInEmittedForCurrentBurst = false

        val speechThreshold = currentSpeechThreshold()
        val isSpeakingFrame = if (isSpeechActive) level >= speechThreshold else effective >= speechThreshold
        if (isSpeakingFrame) {
            if (!isSpeechActive) {
                isSpeechActive = true
                speechStartedAtMs = nowMs
                lastSpeechAtMs = nowMs
                internalSilenceStartMs = 0L
                internalPauseCount = 0
                activeSpeechFramesMs = deltaMs
                signals += VadSignal.SpeechStart
            } else {
                if (internalSilenceStartMs > 0L && (nowMs - internalSilenceStartMs) >= 200L) {
                    internalPauseCount++
                }
                internalSilenceStartMs = 0L
                lastSpeechAtMs = nowMs
                activeSpeechFramesMs += deltaMs
                if ((nowMs - speechStartedAtMs) >= maxUtteranceMs) {
                    isSpeechActive = false
                    lastCommitSilenceMs = 0L
                    signals += VadSignal.SpeechEnd
                }
            }
        } else {
            if (!isSpeechActive) {
                noiseFloor = (noiseFloor * 0.94f + level * 0.06f).coerceIn(0.005f, 0.25f)
            } else {
                if (internalSilenceStartMs == 0L) {
                    internalSilenceStartMs = lastSpeechAtMs.takeIf { it > 0L } ?: nowMs
                }
                val spokeDuration = lastSpeechAtMs - speechStartedAtMs
                val silenceDuration = nowMs - lastSpeechAtMs
                val totalDuration = nowMs - speechStartedAtMs
                val targetSilenceMs = adaptiveSilenceTargetMs(partialTranscriptHint)
                if (totalDuration >= maxUtteranceMs) {
                    isSpeechActive = false
                    lastCommitSilenceMs = silenceDuration.coerceAtLeast(0L)
                    signals += VadSignal.SpeechEnd
                } else if (spokeDuration >= minSpeechMs && silenceDuration >= targetSilenceMs) {
                    isSpeechActive = false
                    lastCommitSilenceMs = silenceDuration.coerceAtLeast(0L)
                    signals += VadSignal.SpeechEnd
                } else if (spokeDuration < minSpeechMs && silenceDuration >= 420L) {
                    isSpeechActive = false
                    speechStartedAtMs = 0L
                    lastSpeechAtMs = 0L
                    internalSilenceStartMs = 0L
                    internalPauseCount = 0
                    activeSpeechFramesMs = 0L
                }
            }
        }
        return signals
    }

    data class SilenceProfile(val shortMs: Long, val normalMs: Long, val hesitationMs: Long)

    companion object {
        fun silenceProfileForTargetSec(targetSec: Int): SilenceProfile = when (targetSec.coerceIn(1, 15)) {
            in 1..2 -> SilenceProfile(shortMs = 280L, normalMs = 420L, hesitationMs = 800L)
            in 3..5 -> SilenceProfile(shortMs = 380L, normalMs = 580L, hesitationMs = 1150L)
            else -> SilenceProfile(shortMs = 450L, normalMs = 750L, hesitationMs = 1550L)
        }

        private val SHORT_COMMAND_WORDS = setOf(
            "haan", "han", "ji", "nahi", "na", "ruko", "stop", "bas", "chalo",
            "hello", "hi", "hey", "ok", "okay", "yes", "no", "theek", "thik", "done", "cancel",
            "back", "home", "play", "pause", "next", "previous", "open", "kholo", "band",
            "chalao", "suno", "jao", "nikalo", "dikhao", "mute", "unmute", "search", "scroll"
        )

        private val HESITATION_WORDS = setOf(
            "aur", "lekin", "par", "magar", "toh", "matlab", "ki", "kyunki", "phir", "ya",
            "umm", "uh", "erm", "woh", "yeh", "jaise", "and", "but", "or", "so", "because",
            "then", "like", "actually", "basically", "wait"
        )

        fun computeNormalizedRms(pcm16: ByteArray, length: Int = pcm16.size): Float {
            val sampleCount = length / 2
            if (sampleCount <= 0) return 0f
            var sumSq = 0.0
            var i = 0
            while (i + 1 < length) {
                val lo = pcm16[i].toInt() and 0xFF
                val hi = pcm16[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                val norm = sample / 32768.0
                sumSq += norm * norm
                i += 2
            }
            val rms = sqrt(sumSq / sampleCount)
            return (rms * 5.0).toFloat().coerceIn(0f, 1f)
        }
    }
}
