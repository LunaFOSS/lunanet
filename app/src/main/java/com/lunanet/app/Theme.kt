package com.lunanet.app

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp

internal enum class ThemeMode { SYSTEM, LIGHT, DARK, CUSTOM }
internal enum class Accent { SYSTEM, TEAL, INDIGO, VIOLET, ROSE, AMBER, GRAPHITE, CUSTOM }
internal enum class ColorSlot(val key: String, val label: String) {
    BACKGROUND("themeBackground", "Background"), CARDS("themeCards", "Cards"),
    ACCENT("themeAccent", "Accent"), TEXT("themeText", "Text"), SEED("accentSeed", "Custom accent");

    fun displayed(colors: ColorScheme) = when (this) {
        BACKGROUND -> colors.background
        CARDS -> colors.surfaceContainerLow
        ACCENT, SEED -> colors.primary
        TEXT -> colors.onSurface
    }
}

internal val sizePercent = 70..160
internal val appearanceKeys = setOf("theme", "accent", "uiScale") + ColorSlot.entries.map { it.key }
private val rgbHex = Regex("#[0-9a-fA-F]{6}")

internal fun Doc.checkAppearance() {
    for (key in appearanceKeys) {
        if (!has(key)) continue
        val value = get(key)
        require(value is String)
        require(when (key) {
            "theme" -> ThemeMode.entries.any { it.name == value }
            "accent" -> Accent.entries.any { it.name == value }
            "uiScale" -> value.toFloatOrNull()?.let { it in sizePercent.first / 100f..sizePercent.last / 100f } == true
            else -> rgbHex.matches(value)
        })
    }
}

internal fun Doc?.appearancePreferences() = buildMap<String, String> {
    if (this@appearancePreferences != null) {
        for (key in appearanceKeys) if (!isNull(key)) put(key, text(key))
    }
}

internal fun Map<String, String>.scaleFactor() =
    get("uiScale")?.toFloatOrNull()?.takeIf { it.isFinite() }
        ?.coerceIn(sizePercent.first / 100f, sizePercent.last / 100f) ?: 1f

internal fun Map<String, String>.color(slot: ColorSlot): Color? {
    val value = get(slot.key)?.takeIf { rgbHex.matches(it) } ?: return null
    return Color(value.substring(1).toInt(16) or 0xff000000.toInt())
}

private fun preset(accent: String, dark: Boolean): Color {
    return Color(when (accent) {
        "INDIGO" -> if (dark) 0xFFB7C3FF else 0xFF4E5D94
        "VIOLET" -> if (dark) 0xFFCFBCFF else 0xFF6A538F
        "ROSE" -> if (dark) 0xFFFFB2BC else 0xFF8E4A55
        "AMBER" -> if (dark) 0xFFE6C264 else 0xFF7A5900
        "GRAPHITE" -> if (dark) 0xFFB7C6CE else 0xFF4F5B62
        else -> if (dark) 0xFF93CFC4 else 0xFF2F6F66
    })
}

internal fun netColors(preferences: Map<String, String>, systemDark: Boolean, dynamic: ColorScheme? = null): ColorScheme {
    val custom = preferences["theme"] == "CUSTOM"
    val background = preferences.color(ColorSlot.BACKGROUND) ?: Color(0xff26292e)
    val dark = when (preferences["theme"]) {
        "LIGHT" -> false
        "DARK" -> true
        "CUSTOM" -> background.usesLightInk()
        else -> systemDark
    }
    val accent = if (custom) "TEAL" else preferences["accent"] ?: "TEAL"
    if (accent == "SYSTEM" && dynamic != null) return dynamic
    val color = preset(accent, dark)
    val scheme = if (dark) darkColorScheme(
        primary = color, onPrimary = Color(0xFF102C27),
        primaryContainer = color.copy(alpha = 0.18f).compositeOver(Color(0xFF14181B)),
        onPrimaryContainer = color, secondary = color, onSecondary = Color(0xFF102C27),
        secondaryContainer = color.copy(alpha = 0.16f).compositeOver(Color(0xFF14181B)),
        onSecondaryContainer = color, tertiary = Color(0xFFB4C6F8),
        background = Color(0xFF14181B), onBackground = Color(0xFFD9E0E3),
        surface = Color(0xFF14181B), onSurface = Color(0xFFD9E0E3),
        surfaceContainerLowest = Color(0xFF0E1114), surfaceContainerLow = Color(0xFF1D2327),
        surfaceContainer = Color(0xFF1D2327), surfaceContainerHigh = Color(0xFF262C31),
        surfaceContainerHighest = Color(0xFF31383D), surfaceVariant = Color(0xFF262C31),
        onSurfaceVariant = Color(0xFFAFB8BD), outline = Color(0xFF7E888E),
        outlineVariant = Color(0xFF343B40), error = Color(0xFFE8A9A5)
    ) else lightColorScheme(
        primary = color, onPrimary = Color.White,
        primaryContainer = color.copy(alpha = 0.12f).compositeOver(Color(0xFFF4F6F4)),
        onPrimaryContainer = color, secondary = color, onSecondary = Color.White,
        secondaryContainer = color.copy(alpha = 0.12f).compositeOver(Color(0xFFF4F6F4)),
        onSecondaryContainer = color, tertiary = Color(0xFF495D97),
        background = Color(0xFFF4F6F4), onBackground = Color(0xFF232A2E),
        surface = Color(0xFFF4F6F4), onSurface = Color(0xFF232A2E),
        surfaceContainerLowest = Color(0xFFFCFDFB), surfaceContainerLow = Color(0xFFEAEFEB),
        surfaceContainer = Color(0xFFE9ECE8), surfaceContainerHigh = Color(0xFFE3E7E2),
        surfaceContainerHighest = Color(0xFFDDE1DC), surfaceVariant = Color(0xFFE4E8E3),
        onSurfaceVariant = Color(0xFF565F65), outlineVariant = Color(0xFFD1D7D2)
    )
    return when {
        custom -> scheme.customColors(background, preferences.color(ColorSlot.CARDS),
            preferences.color(ColorSlot.ACCENT), preferences.color(ColorSlot.TEXT))
        accent == "CUSTOM" -> scheme.withAccent(preferences.color(ColorSlot.SEED) ?: color)
        else -> scheme
    }
}

@Composable
internal fun rememberNetColors(preferences: Map<String, String>): ColorScheme {
    val systemDark = isSystemInDarkTheme()
    val context = LocalContext.current
    return remember(preferences, systemDark, context) {
        val dynamic = if (preferences["theme"] != "CUSTOM" && preferences["accent"] == "SYSTEM" && Build.VERSION.SDK_INT >= 31) {
            val dark = when (preferences["theme"]) { "LIGHT" -> false; "DARK" -> true; else -> systemDark }
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else null
        netColors(preferences, systemDark, dynamic)
    }
}

internal val LocalUnscaledDensity = staticCompositionLocalOf<Density?> { null }

@Composable
fun LunaTheme(preferences: Map<String, String> = emptyMap(), content: @Composable () -> Unit) {
    val scheme = rememberNetColors(preferences)
    val density = LocalDensity.current
    val scale = preferences.scaleFactor()
    CompositionLocalProvider(
        LocalUnscaledDensity provides density,
        LocalDensity provides Density(density.density * scale, density.fontScale),
    ) {
        MaterialTheme(colorScheme = scheme, typography = Typography(
            titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 21.sp, lineHeight = 27.sp),
            titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
            bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp),
            bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
            labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp)
        ), content = content)
    }
}
