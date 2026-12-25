package com.example.core.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Privacy-safe per-turn voice response latency breakdown measured using monotonic nanoseconds.
 * Contains ZERO API keys, user transcripts, or assistant reply text.
 */
data class TurnLatencyMetrics(
    val turnId: Long,
    val pipelineMode: String,
    val providerLabel: String,
    val modelId: String,
    val speechEndDetectionMs: Long = 0L,
    val sttFinalizationMs: Long = 0L,
    val aiTimeToFirstTokenMs: Long = 0L,
    val ttsTimeToFirstAudioByteMs: Long = 0L,
    val audioPlaybackStartupMs: Long = 0L,
    val totalTimeToFirstAudibleMs: Long = 0L,
    val exceededCeiling: Boolean = false
)

/**
 * Rolling summary exposed to diagnostics/UI without storing conversation text.
 */
data class VoiceLatencySummary(
    val turnCount: Int = 0,
    val lastTurn: TurnLatencyMetrics? = null,
    val p50TotalMs: Long = 0L,
    val p95TotalMs: Long = 0L,
    val exceededCeilingCount: Int = 0
)

/**
 * Lightweight, lock-free monotonic latency tracker (`System.nanoTime()` by default;
 * injectable clock for deterministic unit tests).
 */
class VoiceLatencyTracker(
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val maxHistory: Int = 50,
    private val hardCeilingMs: Long = 5_000L
) {
    private val lock = Any()
    private val turnSeq = AtomicLong(0L)
    private val samples = ArrayDeque<TurnLatencyMetrics>()

    private val _summary = MutableStateFlow(VoiceLatencySummary())
    val summary: StateFlow<VoiceLatencySummary> = _summary.asStateFlow()

    private var activeTurnId: Long = 0L
    private var activeMode: String = ""
    private var activeProvider: String = ""
    private var activeModel: String = ""
    private var speechEndNano: Long = 0L
    private var sttFinalNano: Long = 0L
    private var aiFirstTokenNano: Long = 0L
    private var ttsFirstAudioNano: Long = 0L
    private var firstAudibleNano: Long = 0L
    private var speechEndDetectDelayMs: Long = 0L
    private var turnCompleted: Boolean = false

    fun startTurn(
        pipelineMode: String,
        providerLabel: String,
        modelId: String,
        speechEndDetectionMs: Long = 0L
    ): Long = synchronized(lock) {
        val id = turnSeq.incrementAndGet()
        activeTurnId = id
        activeMode = pipelineMode
        activeProvider = providerLabel
        activeModel = modelId
        speechEndNano = nanoClock()
        sttFinalNano = 0L
        aiFirstTokenNano = 0L
        ttsFirstAudioNano = 0L
        firstAudibleNano = 0L
        speechEndDetectDelayMs = speechEndDetectionMs.coerceAtLeast(0L)
        turnCompleted = false
        id
    }

    fun markSttFinal(turnId: Long = activeTurnId) = synchronized(lock) {
        if (turnId == activeTurnId && activeTurnId > 0L && sttFinalNano == 0L) {
            sttFinalNano = nanoClock()
        }
    }

    fun markAiFirstToken(turnId: Long = activeTurnId) = synchronized(lock) {
        if (turnId == activeTurnId && activeTurnId > 0L && aiFirstTokenNano == 0L) {
            aiFirstTokenNano = nanoClock()
        }
    }

    fun markTtsFirstAudioByte(turnId: Long = activeTurnId) = synchronized(lock) {
        if (turnId == activeTurnId && activeTurnId > 0L && ttsFirstAudioNano == 0L) {
            ttsFirstAudioNano = nanoClock()
        }
    }

    fun markFirstAudibleFrame(turnId: Long = activeTurnId): TurnLatencyMetrics? = synchronized(lock) {
        if (turnId != activeTurnId || activeTurnId <= 0L || turnCompleted) return@synchronized null
        val now = nanoClock()
        firstAudibleNano = now
        turnCompleted = true

        val sttEnd = if (sttFinalNano > 0L) sttFinalNano else speechEndNano
        val aiStart = if (sttFinalNano > 0L) sttFinalNano else speechEndNano
        val ttsStart = when {
            aiFirstTokenNano > 0L -> aiFirstTokenNano
            sttFinalNano > 0L -> sttFinalNano
            else -> speechEndNano
        }
        val playStart = when {
            ttsFirstAudioNano > 0L -> ttsFirstAudioNano
            aiFirstTokenNano > 0L -> aiFirstTokenNano
            else -> speechEndNano
        }

        val sttMs = if (sttFinalNano > 0L) nanosToMs(sttFinalNano - speechEndNano) else 0L
        val aiTtftMs = if (aiFirstTokenNano > 0L) nanosToMs(aiFirstTokenNano - aiStart) else 0L
        val ttsTtfbMs = if (ttsFirstAudioNano > 0L) nanosToMs(ttsFirstAudioNano - ttsStart) else 0L
        val playStartupMs = nanosToMs(now - playStart)
        val totalMs = nanosToMs(now - speechEndNano)

        val metrics = TurnLatencyMetrics(
            turnId = activeTurnId,
            pipelineMode = activeMode,
            providerLabel = activeProvider,
            modelId = activeModel,
            speechEndDetectionMs = speechEndDetectDelayMs,
            sttFinalizationMs = sttMs,
            aiTimeToFirstTokenMs = aiTtftMs,
            ttsTimeToFirstAudioByteMs = ttsTtfbMs,
            audioPlaybackStartupMs = playStartupMs,
            totalTimeToFirstAudibleMs = totalMs,
            exceededCeiling = totalMs > hardCeilingMs
        )

        samples.addLast(metrics)
        while (samples.size > maxHistory) {
            samples.removeFirst()
        }
        publishSummaryLocked(metrics)
        metrics
    }

    fun reset() = synchronized(lock) {
        activeTurnId = 0L
        turnCompleted = false
        samples.clear()
        _summary.value = VoiceLatencySummary()
    }

    private fun publishSummaryLocked(last: TurnLatencyMetrics) {
        val sorted = samples.map { it.totalTimeToFirstAudibleMs }.sorted()
        val p50 = percentile(sorted, 0.50)
        val p95 = percentile(sorted, 0.95)
        val exceeded = samples.count { it.exceededCeiling }
        _summary.value = VoiceLatencySummary(
            turnCount = samples.size,
            lastTurn = last,
            p50TotalMs = p50,
            p95TotalMs = p95,
            exceededCeilingCount = exceeded
        )
    }

    private fun nanosToMs(deltaNanos: Long): Long =
        (deltaNanos.coerceAtLeast(0L) / 1_000_000L)

    companion object {
        internal fun percentile(sortedAsc: List<Long>, q: Double): Long {
            if (sortedAsc.isEmpty()) return 0L
            val idx = ceil(q * sortedAsc.size).toInt().coerceIn(1, sortedAsc.size) - 1
            return sortedAsc[idx]
        }
    }
}
