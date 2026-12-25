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
 * Pure-Kotlin, testable Voice Activity Detector with:
 * - Adaptive EMA noise floor updated strictly during silence frames
 * - Patient end-of-speech silence detection (default 1900ms, within 1800ms–2200ms)
 * - Max utterance guard (default 30s)
 * - Sustained barge-in detection during SPEAKING (>= 180ms above AEC-adjusted RMS floor)
 */
class VoiceActivityDetector(
    val minSpeechMs: Long = 240L,
    val endOfSpeechSilenceMs: Long = 1900L,
    val maxUtteranceMs: Long = 30_000L,
    val bargeInHoldMs: Long = 180L,
    val baseSpeechThreshold: Float = 0.065f,
    val baseBargeInThreshold: Float = 0.14f,
    val noiseFloorMultiplier: Float = 2.6f,
    val bargeInNoiseMultiplier: Float = 3.6f
) {
    var noiseFloor: Float = 0.015f
        private set

    var isSpeechActive: Boolean = false
        private set

    private var speechStartedAtMs: Long = 0L
    private var lastSpeechAtMs: Long = 0L
    private var bargeInStartedAtMs: Long = 0L
    private var bargeInEmittedForCurrentBurst: Boolean = false

    fun reset() {
        isSpeechActive = false
        speechStartedAtMs = 0L
        lastSpeechAtMs = 0L
        bargeInStartedAtMs = 0L
        bargeInEmittedForCurrentBurst = false
    }

    fun currentSpeechThreshold(): Float =
        maxOf(baseSpeechThreshold, noiseFloor * noiseFloorMultiplier).coerceIn(0.04f, 0.45f)

    fun currentBargeInThreshold(): Float =
        maxOf(baseBargeInThreshold, noiseFloor * bargeInNoiseMultiplier).coerceIn(0.10f, 0.65f)

    /**
     * Evaluates a normalized RMS energy frame (`0f..1f`).
     * When [isAssistantSpeaking] is true, watches for sustained barge-in instead of normal turn end.
     */
    fun processFrame(
        rmsLevel: Float,
        nowMs: Long,
        isAssistantSpeaking: Boolean
    ): List<VadSignal> {
        val level = rmsLevel.coerceIn(0f, 1f)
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
                    signals += VadSignal.BargeInDetected
                }
            } else {
                bargeInStartedAtMs = 0L
                bargeInEmittedForCurrentBurst = false
            }
            return signals
        }

        // Assistant not speaking: clear barge-in tracking
        bargeInStartedAtMs = 0L
        bargeInEmittedForCurrentBurst = false

        val speechThreshold = currentSpeechThreshold()
        if (level >= speechThreshold) {
            if (!isSpeechActive) {
                isSpeechActive = true
                speechStartedAtMs = nowMs
                lastSpeechAtMs = nowMs
                signals += VadSignal.SpeechStart
            } else {
                lastSpeechAtMs = nowMs
                if ((nowMs - speechStartedAtMs) >= maxUtteranceMs) {
                    isSpeechActive = false
                    signals += VadSignal.SpeechEnd
                }
            }
        } else {
            if (!isSpeechActive) {
                // Adapt noise floor smoothly during silence only
                noiseFloor = (noiseFloor * 0.94f + level * 0.06f).coerceIn(0.005f, 0.25f)
            } else {
                val spokeDuration = lastSpeechAtMs - speechStartedAtMs
                val silenceDuration = nowMs - lastSpeechAtMs
                val totalDuration = nowMs - speechStartedAtMs
                if (totalDuration >= maxUtteranceMs) {
                    isSpeechActive = false
                    signals += VadSignal.SpeechEnd
                } else if (spokeDuration >= minSpeechMs && silenceDuration >= endOfSpeechSilenceMs) {
                    isSpeechActive = false
                    signals += VadSignal.SpeechEnd
                } else if (spokeDuration < minSpeechMs && silenceDuration >= 500L) {
                    // Discard brief transient mic blip
                    isSpeechActive = false
                    speechStartedAtMs = 0L
                    lastSpeechAtMs = 0L
                }
            }
        }
        return signals
    }

    companion object {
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
            return (rms * 4.5).toFloat().coerceIn(0f, 1f)
        }
    }
}
