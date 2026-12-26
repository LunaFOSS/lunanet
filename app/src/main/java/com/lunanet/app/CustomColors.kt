package com.lunanet.app

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance

// Black and white have equal contrast at this relative luminance.
internal fun Color.usesLightInk() = luminance() < .17913f
internal fun Color.ink() = if (usesLightInk()) Color.White else Color.Black
private fun Color.mix(other: Color, amount: Float) = other.copy(alpha = amount).compositeOver(this)
private fun contrast(a: Float, b: Float) = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)

// Keep the closest readable mix of the requested color and
// the corresponding high-contrast color. Check the rounded sRGB result.
private inline fun Color.adjust(towards: Color, accepts: (Float) -> Boolean): Color {
    if (accepts(luminance())) return this
    var low = 0f
    var high = 1f
    repeat(10) {
        val mid = (low + high) / 2
        if (accepts(mix(towards, mid).luminance())) high = mid else low = mid
    }
    return mix(towards, high)
}

private fun ColorScheme.foreground(value: Color, minimum: Float = 4.5f): Color {
    val levels = listOf(background, surfaceContainerLowest, surfaceContainerLow, surfaceContainer,
        surfaceContainerHigh, surfaceContainerHighest).map { it.luminance() }
    return value.adjust(background.ink()) { level -> levels.all { contrast(it, level) >= minimum } }
}

internal fun ColorScheme.withAccent(color: Color): ColorScheme {
    val accent = foreground(color)
    val secondary = foreground(accent.mix(onSurface, .35f))
    val tertiary = foreground(accent.mix(onSurface, .65f))

    // A selected row can contain ordinary text, secondary labels and icons.
    val rowColors = listOf(onSurface, onSurfaceVariant, accent).map { it.luminance() }
    fun rowFill(tint: Color, amount: Float): Color {
        fun readable(level: Float) = rowColors.all { contrast(it, level) >= 4.5f }
        val fill = background.mix(tint, amount).adjust(background, ::readable)
        val separation = contrast(fill.luminance(), background.luminance())
        if (separation >= 1.15f) return fill
        val alternative = background.mix(if (background.usesLightInk()) Color.Black else Color.White, amount)
        val level = alternative.luminance()
        return if (readable(level) && contrast(level, background.luminance()) > separation) alternative else fill
    }

    return copy(
        primary = accent, onPrimary = accent.ink(), surfaceTint = accent,
        primaryContainer = rowFill(accent, .24f), onPrimaryContainer = accent,
        secondary = secondary, onSecondary = secondary.ink(),
        secondaryContainer = rowFill(secondary, .22f), onSecondaryContainer = onSurface,
        tertiary = tertiary, onTertiary = tertiary.ink(),
        tertiaryContainer = rowFill(tertiary, .32f), onTertiaryContainer = onSurface,
        inversePrimary = accent.adjust(inverseOnSurface) { contrast(it, inverseSurface.luminance()) >= 4.5f },
    )
}

internal fun ColorScheme.customColors(background: Color, card: Color?, accent: Color?, text: Color?): ColorScheme {
    val ink = background.ink()
    val inkLevel = ink.luminance()
    fun surface(value: Color) = value.adjust(background) { contrast(it, inkLevel) >= 4.5f }
    val cards = surface(card ?: background.mix(ink, .06f))
    val high = surface(cards.mix(ink, .035f))
    val highest = surface(cards.mix(ink, .08f))
    val surfaces = copy(
        background = background, surface = background,
        surfaceContainerLowest = background, surfaceContainerLow = cards, surfaceContainer = cards,
        surfaceContainerHigh = high, surfaceContainerHighest = highest, surfaceVariant = high,
        surfaceBright = if (ink == Color.White) highest else background,
        surfaceDim = if (ink == Color.White) background else highest,
    )
    val body = surfaces.foreground(text ?: onSurface)
    val danger = surfaces.foreground(error)
    val dangerFill = background.mix(danger, .22f)
    return surfaces.copy(
        onBackground = body, onSurface = body, onSurfaceVariant = surfaces.foreground(body.mix(background, .25f)),
        outline = surfaces.foreground(body.mix(background, .48f), 3f), outlineVariant = background.mix(body, .21f),
        error = danger, onError = danger.ink(), errorContainer = dangerFill, onErrorContainer = dangerFill.ink(),
        inverseSurface = body, inverseOnSurface = background,
    ).withAccent(accent ?: primary)
}
