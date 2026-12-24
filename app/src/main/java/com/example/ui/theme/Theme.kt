package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class JarvisExtendedColors(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val raised: Color,
    val border: Color,
    val accent: Color,
    val accentGlow: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val success: Color,
    val error: Color,
    val warning: Color,
    val gridLine: Color
)

val LocalJarvisColors = staticCompositionLocalOf {
    JarvisExtendedColors(
        isDark = true,
        background = JarvisBgDark,
        surface = JarvisSurfaceDark,
        raised = JarvisRaisedDark,
        border = JarvisBorderDark,
        accent = JarvisCyan,
        accentGlow = JarvisCyanGlow,
        textPrimary = JarvisTextPrimaryDark,
        textSecondary = JarvisTextSecondaryDark,
        success = JarvisSuccess,
        error = JarvisError,
        warning = JarvisWarning,
        gridLine = JarvisGridLineDark
    )
}

object JarvisTheme {
    val colors: JarvisExtendedColors
        @Composable get() = LocalJarvisColors.current
}

enum class ThemeMode(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System");

    companion object {
        fun fromName(name: String): ThemeMode = entries.firstOrNull { it.name == name } ?: DARK
    }
}

private val JarvisShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun JarvisAppTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    accentPreset: AccentPreset = AccentPreset.CYAN,
    textScale: Float = 1f,
    @Suppress("UNUSED_PARAMETER") dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val accent = if (isDark) accentPreset.darkColor else accentPreset.lightColor

    val extended = if (isDark) {
        JarvisExtendedColors(
            isDark = true,
            background = JarvisBgDark,
            surface = JarvisSurfaceDark,
            raised = JarvisRaisedDark,
            border = JarvisBorderDark,
            accent = accent,
            accentGlow = accent.copy(alpha = 0.28f),
            textPrimary = JarvisTextPrimaryDark,
            textSecondary = JarvisTextSecondaryDark,
            success = JarvisSuccess,
            error = JarvisError,
            warning = JarvisWarning,
            gridLine = accent.copy(alpha = 0.08f)
        )
    } else {
        JarvisExtendedColors(
            isDark = false,
            background = JarvisBgLight,
            surface = JarvisSurfaceLight,
            raised = JarvisRaisedLight,
            border = JarvisBorderLight,
            accent = accent,
            accentGlow = accent.copy(alpha = 0.18f),
            textPrimary = JarvisTextPrimaryLight,
            textSecondary = JarvisTextSecondaryLight,
            success = Color(0xFF0A8767),
            error = Color(0xFFC83E56),
            warning = Color(0xFFB87800),
            gridLine = accent.copy(alpha = 0.08f)
        )
    }

    val colorScheme = if (isDark) {
        darkColorScheme(
            primary = accent,
            onPrimary = Color(0xFF06131F),
            primaryContainer = JarvisRaisedDark,
            onPrimaryContainer = accent,
            secondary = JarvisSuccess,
            onSecondary = Color(0xFF06131F),
            background = JarvisBgDark,
            onBackground = JarvisTextPrimaryDark,
            surface = JarvisSurfaceDark,
            onSurface = JarvisTextPrimaryDark,
            surfaceVariant = JarvisRaisedDark,
            onSurfaceVariant = JarvisTextSecondaryDark,
            outline = JarvisBorderDark,
            outlineVariant = JarvisBorderDark.copy(alpha = 0.6f),
            error = JarvisError,
            onError = Color(0xFF06131F)
        )
    } else {
        lightColorScheme(
            primary = accent,
            onPrimary = Color.White,
            primaryContainer = JarvisRaisedLight,
            onPrimaryContainer = accent,
            secondary = Color(0xFF0A8767),
            onSecondary = Color.White,
            background = JarvisBgLight,
            onBackground = JarvisTextPrimaryLight,
            surface = JarvisSurfaceLight,
            onSurface = JarvisTextPrimaryLight,
            surfaceVariant = JarvisRaisedLight,
            onSurfaceVariant = JarvisTextSecondaryLight,
            outline = JarvisBorderLight,
            outlineVariant = JarvisBorderLight.copy(alpha = 0.6f),
            error = Color(0xFFC83E56),
            onError = Color.White
        )
    }

    CompositionLocalProvider(LocalJarvisColors provides extended) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = jarvisTypography(scale = textScale.coerceIn(0.85f, 1.25f)),
            shapes = JarvisShapes,
            content = content
        )
    }
}
