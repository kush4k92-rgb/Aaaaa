package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// JARVIS 2.0 Dark Navy / OLED HUD Tokens (exact visual lock)
val JarvisBgDark = Color(0xFF080E1A)
val JarvisSurfaceDark = Color(0xFF101C2D)
val JarvisRaisedDark = Color(0xFF142338)
val JarvisBorderDark = Color(0xFF203249)
val JarvisCyan = Color(0xFF32DFF5)
val JarvisCyanSoft = Color(0xFF1A6D7E)
val JarvisCyanGlow = Color(0x4D32DFF5)
val JarvisTextPrimaryDark = Color(0xFFEDF5FF)
val JarvisTextSecondaryDark = Color(0xFF8B9EB7)
val JarvisSuccess = Color(0xFF43E5BA)
val JarvisError = Color(0xFFFF899B)
val JarvisWarning = Color(0xFFFFC857)
val JarvisGridLineDark = Color(0x1432DFF5)

// Light Theme Tokens
val JarvisBgLight = Color(0xFFF2F6FC)
val JarvisSurfaceLight = Color(0xFFFFFFFF)
val JarvisRaisedLight = Color(0xFFE7EFFA)
val JarvisBorderLight = Color(0xFFC8D7EA)
val JarvisTextPrimaryLight = Color(0xFF0B1626)
val JarvisTextSecondaryLight = Color(0xFF526680)
val JarvisGridLineLight = Color(0x120A7E91)

// Configurable Accent Swatches (Appearance Settings)
enum class AccentPreset(val label: String, val darkColor: Color, val lightColor: Color) {
    CYAN("Neon Cyan", Color(0xFF32DFF5), Color(0xFF008394)),
    EMERALD("Bio Emerald", Color(0xFF43E5BA), Color(0xFF0A8767)),
    ELECTRIC("Arc Blue", Color(0xFF58A6FF), Color(0xFF1D62C9)),
    VIOLET("Neural Violet", Color(0xFFA78BFA), Color(0xFF6D4AFF)),
    AMBER("Solar Amber", Color(0xFFFFC857), Color(0xFFB87800)),
    ROSE("Pulse Rose", Color(0xFFFF899B), Color(0xFFC83E56));

    companion object {
        fun fromName(name: String): AccentPreset = entries.firstOrNull { it.name == name } ?: CYAN
    }
}
