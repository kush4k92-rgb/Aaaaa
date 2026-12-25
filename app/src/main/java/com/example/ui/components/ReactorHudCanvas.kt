package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JarvisTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class ReactorStyle(val displayName: String) {
    ARC_CORE("Arc Core"),
    ORBITAL_MATRIX("Orbital Matrix"),
    PULSE_RING("Pulse Ring"),
    HEX_CHAMBER("Hex Chamber"),
    NEURAL_WEB("Neural Web"),
    SONAR_RADAR("Sonar Radar"),
    CHRONO_DIAL("Chrono Dial"),
    QUANTUM_PRISM("Quantum Prism"),
    SPECTRUM_ORB("Spectrum Orb"),
    MINIMAL_HALO("Minimal Halo");

    companion object {
        fun fromName(name: String): ReactorStyle = entries.firstOrNull { it.name == name } ?: ARC_CORE
    }
}

enum class SessionVisualState(val statusPill: String) {
    IDLE("SYSTEM READY"),
    CONNECTING("CONNECTING"),
    READY("READY"),
    LISTENING("LISTENING"),
    TRANSCRIBING("TRANSCRIBING"),
    UNDERSTANDING("UNDERSTANDING"),
    THINKING("THINKING"),
    EXECUTING("EXECUTING"),
    SPEAKING("SPEAKING"),
    RECONNECTING("RECONNECTING"),
    INTERRUPTED("INTERRUPTED"),
    PAUSED("PAUSED"),
    ERROR("ERROR"),
    STOPPED("STOPPED"),
    ENDED("ENDED")
}

@Composable
fun TechnicalGridBackground(
    modifier: Modifier = Modifier
) {
    val gridColor = JarvisTheme.colors.gridLine
    val accentGlow = JarvisTheme.colors.accent.copy(alpha = 0.09f)
    Canvas(modifier = modifier) {
        val step = 34.dp.toPx()
        var x = step * 0.5f
        while (x < size.width) {
            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
            x += step
        }
        var y = step * 0.5f
        while (y < size.height) {
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += step
        }
        // Subtle radial ambient vignette behind center reactor
        val center = Offset(size.width / 2f, size.height * 0.48f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(accentGlow, Color.Transparent),
                center = center,
                radius = min(size.width, size.height) * 0.58f
            ),
            radius = min(size.width, size.height) * 0.58f,
            center = center
        )
    }
}

@Composable
fun ReactorHudCanvas(
    state: SessionVisualState,
    style: ReactorStyle = ReactorStyle.ARC_CORE,
    animationEnabled: Boolean = true,
    intensity: Float = 0.85f,
    reduceMotion: Boolean = false,
    audioLevel: Float = 0f,
    contentDescriptionText: String = "Voice reactor. Tap to toggle live voice session.",
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val tint = when (state) {
        SessionVisualState.ERROR -> colors.error
        SessionVisualState.SPEAKING -> colors.success
        SessionVisualState.THINKING, SessionVisualState.EXECUTING, SessionVisualState.UNDERSTANDING -> colors.warning
        SessionVisualState.PAUSED, SessionVisualState.ENDED, SessionVisualState.INTERRUPTED -> colors.textSecondary
        else -> colors.accent
    }

    val effectiveAnimated = animationEnabled && !reduceMotion
    val speedFactor = when (state) {
        SessionVisualState.LISTENING -> 1.75f
        SessionVisualState.THINKING, SessionVisualState.EXECUTING -> 2.1f
        SessionVisualState.SPEAKING -> 1.9f
        SessionVisualState.TRANSCRIBING, SessionVisualState.UNDERSTANDING -> 1.4f
        SessionVisualState.PAUSED, SessionVisualState.ENDED -> 0.15f
        else -> 0.75f
    } * intensity.coerceIn(0.3f, 1.5f)

    val transition = rememberInfiniteTransition(label = "jarvis_reactor")
    val phase by if (effectiveAnimated) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (14000 / speedFactor.coerceAtLeast(0.25f)).toInt(), easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "reactor_phase"
        )
    } else {
        remember { androidx.compose.runtime.mutableFloatStateOf(24f) }
    }

    val pulse by if (effectiveAnimated) {
        transition.animateFloat(
            initialValue = 0.88f,
            targetValue = 1.08f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = (1800 / speedFactor.coerceAtLeast(0.35f)).toInt(), easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "reactor_pulse"
        )
    } else {
        remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
    }

    val waveAmp = when (state) {
        SessionVisualState.LISTENING -> 0.9f + audioLevel * 0.45f
        SessionVisualState.SPEAKING -> 1.0f + audioLevel * 0.3f
        SessionVisualState.THINKING, SessionVisualState.EXECUTING -> 0.65f
        SessionVisualState.ERROR -> 0.4f
        SessionVisualState.PAUSED, SessionVisualState.ENDED -> 0.18f
        else -> 0.58f
    } * intensity.coerceIn(0.4f, 1.4f)

    val interactionSource = remember { MutableInteractionSource() }
    val clickableModifier = if (onClick != null) {
        Modifier
            .semantics { contentDescription = contentDescriptionText }
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = false, color = tint),
                onClick = onClick
            )
    } else {
        Modifier
    }

    Box(modifier = modifier.then(clickableModifier)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val r = min(size.width, size.height) * 0.46f

            // Ambient radial reactor glow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        tint.copy(alpha = 0.34f * pulse.coerceAtMost(1.05f)),
                        tint.copy(alpha = 0.12f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = r * 1.18f
                ),
                radius = r * 1.18f,
                center = center
            )

            when (style) {
                ReactorStyle.ARC_CORE -> drawArcCore(center, r, tint, phase, pulse, waveAmp)
                ReactorStyle.ORBITAL_MATRIX -> drawOrbitalMatrix(center, r, tint, phase, pulse, waveAmp)
                ReactorStyle.PULSE_RING -> drawPulseRing(center, r, tint, phase, pulse, waveAmp)
                ReactorStyle.HEX_CHAMBER -> drawHexChamber(center, r, tint, phase, waveAmp)
                ReactorStyle.NEURAL_WEB -> drawNeuralWeb(center, r, tint, phase, pulse)
                ReactorStyle.SONAR_RADAR -> drawSonarRadar(center, r, tint, phase, waveAmp)
                ReactorStyle.CHRONO_DIAL -> drawChronoDial(center, r, tint, phase, waveAmp)
                ReactorStyle.QUANTUM_PRISM -> drawQuantumPrism(center, r, tint, phase, waveAmp)
                ReactorStyle.SPECTRUM_ORB -> drawSpectrumOrb(center, r, tint, phase, waveAmp)
                ReactorStyle.MINIMAL_HALO -> drawMinimalHalo(center, r, tint, phase, pulse, waveAmp)
            }
        }
    }
}

private fun DrawScope.drawArcCore(
    center: Offset,
    r: Float,
    tint: Color,
    phase: Float,
    pulse: Float,
    waveAmp: Float
) {
    // Subtle outer orbital ellipses matching the screenshot
    rotate(degrees = -18f + phase * 0.1f, pivot = center) {
        drawOval(
            color = tint.copy(alpha = 0.28f),
            topLeft = Offset(center.x - r * 1.06f, center.y - r * 0.44f),
            size = Size(r * 2.12f, r * 0.88f),
            style = Stroke(width = 1.6.dp.toPx())
        )
    }
    rotate(degrees = 24f - phase * 0.08f, pivot = center) {
        drawOval(
            color = tint.copy(alpha = 0.24f),
            topLeft = Offset(center.x - r * 1.02f, center.y - r * 0.36f),
            size = Size(r * 2.04f, r * 0.72f),
            style = Stroke(width = 1.3.dp.toPx())
        )
    }

    // Orbiting glowing nodes
    for (i in 0..4) {
        val angleRad = ((phase + i * 72f) * PI / 180.0)
        val ox = center.x + (r * 0.94f * cos(angleRad)).toFloat()
        val oy = center.y + (r * 0.94f * sin(angleRad)).toFloat()
        drawCircle(tint.copy(alpha = 0.35f), radius = 6.dp.toPx(), center = Offset(ox, oy))
        drawCircle(tint, radius = 2.6.dp.toPx(), center = Offset(ox, oy))
    }

    // Outer thin compass ring
    drawCircle(
        color = tint.copy(alpha = 0.32f),
        radius = r * 0.94f,
        center = center,
        style = Stroke(width = 1.2.dp.toPx())
    )

    // Segmented thick glowing arcs
    rotate(degrees = phase * 0.6f, pivot = center) {
        val arcR = r * 0.83f
        val tl = Offset(center.x - arcR, center.y - arcR)
        val sz = Size(arcR * 2f, arcR * 2f)
        drawArc(tint.copy(alpha = 0.95f), 205f, 70f, false, tl, sz, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
        drawArc(tint.copy(alpha = 0.8f), 25f, 75f, false, tl, sz, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round))
        drawArc(tint.copy(alpha = 0.3f), 115f, 55f, false, tl, sz, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round))
        drawArc(tint.copy(alpha = 0.3f), 295f, 55f, false, tl, sz, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round))
    }

    // Fine radial HUD tick marks
    val tickInner = r * 0.67f
    val tickOuter = r * 0.74f
    for (i in 0 until 72) {
        val a = ((i * 5f - phase * 0.18f) * PI / 180.0)
        val len = if (i % 6 == 0) tickOuter + 4.dp.toPx() else tickOuter
        val start = Offset(center.x + (tickInner * cos(a)).toFloat(), center.y + (tickInner * sin(a)).toFloat())
        val end = Offset(center.x + (len * cos(a)).toFloat(), center.y + (len * sin(a)).toFloat())
        drawLine(
            color = tint.copy(alpha = if (i % 6 == 0) 0.75f else 0.35f),
            start = start,
            end = end,
            strokeWidth = if (i % 6 == 0) 2.dp.toPx() else 1.dp.toPx()
        )
    }

    // Inner glowing ring
    rotate(degrees = -phase * 0.9f, pivot = center) {
        val ir = r * 0.54f * (0.98f + (pulse - 1f) * 0.2f)
        drawCircle(tint.copy(alpha = 0.55f), ir, center, style = Stroke(2.dp.toPx()))
        val tl = Offset(center.x - ir * 0.9f, center.y - ir * 0.9f)
        val sz = Size(ir * 1.8f, ir * 1.8f)
        drawArc(tint, 0f, 110f, false, tl, sz, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
        drawArc(tint, 180f, 110f, false, tl, sz, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
    }

    // Central live audio waveform
    drawWaveform(center, r * 0.44f, r * 0.24f * waveAmp, tint, phase)
}

private fun DrawScope.drawWaveform(
    center: Offset,
    halfWidth: Float,
    maxHeight: Float,
    tint: Color,
    phase: Float
) {
    val samples = 64
    val radPhase = (phase * 3f) * (PI / 180.0)
    val mainPath = Path()
    val echoPath = Path()

    for (i in 0..samples) {
        val t = i.toFloat() / samples.toFloat()
        val x = center.x - halfWidth + t * (halfWidth * 2f)
        val envelope = sin(t * PI).toFloat()
        val wave = sin(t * 22.0 + radPhase).toFloat() * 0.65f +
            sin(t * 36.0 - radPhase * 1.4).toFloat() * 0.35f
        val y = center.y + wave * maxHeight * envelope * envelope
        val yEcho = center.y + (wave * -0.5f) * maxHeight * envelope * envelope
        if (i == 0) {
            mainPath.moveTo(x, y)
            echoPath.moveTo(x, yEcho)
        } else {
            mainPath.lineTo(x, y)
            echoPath.lineTo(x, yEcho)
        }
    }
    drawPath(echoPath, tint.copy(alpha = 0.38f), style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
    drawPath(mainPath, tint.copy(alpha = 0.55f), style = Stroke(5.5.dp.toPx(), cap = StrokeCap.Round))
    drawPath(mainPath, Color.White.copy(alpha = 0.85f), style = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round))
}

private fun DrawScope.drawOrbitalMatrix(center: Offset, r: Float, tint: Color, phase: Float, pulse: Float, waveAmp: Float) {
    for (i in 0..3) {
        rotate(degrees = i * 45f + phase * (if (i % 2 == 0) 0.5f else -0.4f), pivot = center) {
            drawOval(
                color = tint.copy(alpha = 0.4f + i * 0.1f),
                topLeft = Offset(center.x - r * 0.92f, center.y - r * 0.34f),
                size = Size(r * 1.84f, r * 0.68f),
                style = Stroke(1.8.dp.toPx())
            )
            val a = (phase * (i + 1) * 0.5f) * PI / 180.0
            val px = center.x + (r * 0.92f * cos(a)).toFloat()
            val py = center.y + (r * 0.34f * sin(a)).toFloat()
            drawCircle(tint, 4.dp.toPx(), Offset(px, py))
        }
    }
    drawCircle(tint.copy(alpha = 0.7f), r * 0.22f * pulse, center, style = Stroke(2.2.dp.toPx()))
    drawWaveform(center, r * 0.36f, r * 0.18f * waveAmp, tint, phase)
}

private fun DrawScope.drawPulseRing(center: Offset, r: Float, tint: Color, phase: Float, pulse: Float, waveAmp: Float) {
    for (k in 1..4) {
        val factor = ((phase / 360f) + k * 0.25f) % 1f
        drawCircle(
            color = tint.copy(alpha = (1f - factor) * 0.65f),
            radius = r * (0.28f + factor * 0.72f),
            center = center,
            style = Stroke(2.4.dp.toPx())
        )
    }
    drawCircle(tint.copy(alpha = 0.85f), r * 0.34f * pulse, center, style = Stroke(2.dp.toPx()))
    drawWaveform(center, r * 0.28f, r * 0.16f * waveAmp, tint, phase)
}

private fun DrawScope.drawHexChamber(center: Offset, r: Float, tint: Color, phase: Float, waveAmp: Float) {
    for (layer in listOf(0.95f, 0.74f, 0.52f)) {
        val path = Path()
        val rot = phase * (if (layer == 0.74f) -0.5f else 0.35f)
        for (i in 0..5) {
            val a = ((i * 60f + rot) * PI / 180.0)
            val p = Offset(center.x + (r * layer * cos(a)).toFloat(), center.y + (r * layer * sin(a)).toFloat())
            if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
        }
        path.close()
        drawPath(path, tint.copy(alpha = 0.3f + (1f - layer) * 0.9f), style = Stroke(if (layer == 0.52f) 2.5.dp.toPx() else 1.5.dp.toPx()))
    }
    drawWaveform(center, r * 0.38f, r * 0.18f * waveAmp, tint, phase)
}

private fun DrawScope.drawNeuralWeb(center: Offset, r: Float, tint: Color, phase: Float, pulse: Float) {
    val pts = (0 until 12).map { i ->
        val a = ((i * 30f + phase * 0.25f) * PI / 180.0)
        val rad = r * (if (i % 2 == 0) 0.85f else 0.52f * pulse.coerceAtMost(1.06f))
        Offset(center.x + (rad * cos(a)).toFloat(), center.y + (rad * sin(a)).toFloat())
    }
    pts.forEachIndexed { idx, p ->
        val next = pts[(idx + 1) % pts.size]
        val skip = pts[(idx + 5) % pts.size]
        drawLine(tint.copy(alpha = 0.38f), p, next, 1.4.dp.toPx())
        drawLine(tint.copy(alpha = 0.22f), p, skip, 1.dp.toPx())
        drawCircle(tint.copy(alpha = 0.9f), if (idx % 2 == 0) 4.dp.toPx() else 3.dp.toPx(), p)
    }
    drawCircle(tint.copy(alpha = 0.8f), r * 0.16f * pulse, center)
}

private fun DrawScope.drawSonarRadar(center: Offset, r: Float, tint: Color, phase: Float, waveAmp: Float) {
    listOf(0.95f, 0.72f, 0.48f, 0.24f).forEach {
        drawCircle(tint.copy(alpha = 0.32f), r * it, center, style = Stroke(1.2.dp.toPx()))
    }
    drawLine(tint.copy(alpha = 0.2f), Offset(center.x - r, center.y), Offset(center.x + r, center.y), 1.dp.toPx())
    drawLine(tint.copy(alpha = 0.2f), Offset(center.x, center.y - r), Offset(center.x, center.y + r), 1.dp.toPx())
    drawArc(
        brush = Brush.sweepGradient(listOf(Color.Transparent, tint.copy(alpha = 0.5f), Color.Transparent), center),
        startAngle = phase,
        sweepAngle = 70f,
        useCenter = true,
        topLeft = Offset(center.x - r * 0.95f, center.y - r * 0.95f),
        size = Size(r * 1.9f, r * 1.9f)
    )
    drawWaveform(center, r * 0.34f, r * 0.14f * waveAmp, tint, phase)
}

private fun DrawScope.drawChronoDial(center: Offset, r: Float, tint: Color, phase: Float, waveAmp: Float) {
    for (i in 0 until 60) {
        val a = (i * 6f * PI / 180.0)
        val inner = if (i % 5 == 0) r * 0.76f else r * 0.84f
        val outer = r * 0.94f
        drawLine(
            tint.copy(alpha = if (i % 5 == 0) 0.9f else 0.35f),
            Offset(center.x + (inner * cos(a)).toFloat(), center.y + (inner * sin(a)).toFloat()),
            Offset(center.x + (outer * cos(a)).toFloat(), center.y + (outer * sin(a)).toFloat()),
            strokeWidth = if (i % 5 == 0) 2.2.dp.toPx() else 1.dp.toPx()
        )
    }
    rotate(degrees = phase, pivot = center) {
        drawArc(tint, 0f, 120f, false, Offset(center.x - r * 0.65f, center.y - r * 0.65f), Size(r * 1.3f, r * 1.3f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
    }
    rotate(degrees = -phase * 1.3f, pivot = center) {
        drawArc(tint.copy(alpha = 0.7f), 160f, 100f, false, Offset(center.x - r * 0.52f, center.y - r * 0.52f), Size(r * 1.04f, r * 1.04f), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
    }
    drawWaveform(center, r * 0.38f, r * 0.18f * waveAmp, tint, phase)
}

private fun DrawScope.drawQuantumPrism(center: Offset, r: Float, tint: Color, phase: Float, waveAmp: Float) {
    listOf(0f, 30f, 60f).forEachIndexed { idx, deg ->
        rotate(degrees = deg + phase * (if (idx % 2 == 0) 0.45f else -0.35f), pivot = center) {
            val s = r * (0.95f - idx * 0.15f)
            drawRect(
                color = tint.copy(alpha = 0.35f + idx * 0.22f),
                topLeft = Offset(center.x - s / 1.41f, center.y - s / 1.41f),
                size = Size(s * 1.41f, s * 1.41f),
                style = Stroke(2.dp.toPx())
            )
        }
    }
    drawWaveform(center, r * 0.35f, r * 0.16f * waveAmp, tint, phase)
}

private fun DrawScope.drawSpectrumOrb(center: Offset, r: Float, tint: Color, phase: Float, waveAmp: Float) {
    val bars = 48
    for (i in 0 until bars) {
        val a = ((i * (360f / bars)) * PI / 180.0)
        val mod = ((sin(a * 4 + phase * PI / 90.0) + 1.0) * 0.5).toFloat()
        val inner = r * 0.54f
        val outer = inner + r * (0.12f + 0.3f * mod * waveAmp)
        drawLine(
            color = tint.copy(alpha = 0.45f + 0.5f * mod),
            start = Offset(center.x + (inner * cos(a)).toFloat(), center.y + (inner * sin(a)).toFloat()),
            end = Offset(center.x + (outer * cos(a)).toFloat(), center.y + (outer * sin(a)).toFloat()),
            strokeWidth = 3.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
    drawCircle(tint.copy(alpha = 0.7f), r * 0.46f, center, style = Stroke(1.8.dp.toPx()))
    drawWaveform(center, r * 0.34f, r * 0.16f * waveAmp, tint, phase)
}

private fun DrawScope.drawMinimalHalo(center: Offset, r: Float, tint: Color, phase: Float, pulse: Float, waveAmp: Float) {
    drawCircle(tint.copy(alpha = 0.25f), r * 0.88f, center, style = Stroke(1.2.dp.toPx()))
    drawCircle(tint.copy(alpha = 0.9f), r * 0.66f * pulse.coerceAtMost(1.04f), center, style = Stroke(4.dp.toPx()))
    drawWaveform(center, r * 0.4f, r * 0.2f * waveAmp, tint, phase)
}
