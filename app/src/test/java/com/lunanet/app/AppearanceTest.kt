package com.lunanet.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun open() {
        ui.awaitText("Activity")
        app.vault.useTestKey()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Appearance").performScrollTo().performClick()
        ui.onNodeWithText("Accent color").assertIsDisplayed()
    }

    private fun stored(key: String, expected: String?) {
        val settings = app.settings
        ui.waitUntil(10_000) { settings.value?.opt(key) == expected }
        assertEquals(expected, Doc(requireNotNull(app.vault.read("settings"))).opt(key))
        ui.waitForIdle()
    }

    @Test fun pickAnAccentAndKeepItWhenSwitchingToAndFromAFullCustomTheme() {
        open()
        ui.preview("appearance", dialogWithText("Appearance"))
        ui.onNodeWithContentDescription("Custom accent").performClick()
        ui.onNodeWithText("Hex").performTextReplacement("not-a-color")
        ui.onNodeWithText("Apply").assertIsNotEnabled()
        ui.onNodeWithText("Hex").performTextReplacement("52d")
        ui.onNodeWithText("Apply").assertIsEnabled().performClick()
        stored("accentSeed", "#5522DD")
        ui.onNodeWithContentDescription("Custom accent").assertIsSelected()
        ui.onNode(hasText("Custom") and hasClickAction()).performClick()
        stored("theme", "CUSTOM")
        ui.onNodeWithText("Background").performClick()
        ui.onNodeWithContentDescription("Paper").performClick()
        ui.preview("appearance-editor", dialogWithText("Hex"))
        ui.onNodeWithText("Apply").performClick()
        stored("themeBackground", "#F6F2E9")
        ui.onNodeWithText("Text").performClick()
        ui.onNodeWithContentDescription("White").performClick()
        ui.onNodeWithText("Adjusted for contrast").assertIsDisplayed()
        ui.onNodeWithText("Apply").performClick()
        stored("themeText", "#FFFFFF")
        ui.preview("appearance-custom", dialogWithText("Appearance"))
        ui.onNodeWithText("Reset").performClick()
        stored("themeBackground", null)
        stored("themeText", null)
        ui.onNodeWithText("Light").performClick()
        stored("theme", "LIGHT")
        ui.onNodeWithContentDescription("Custom accent").assertIsSelected()
        ui.onNodeWithContentDescription("Rose accent").performClick()
        stored("accent", "ROSE")
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h568dp-night")
    fun preciseSizeCanBeChangedAndResetFromTheSameCompactPage() {
        open()
        val size = ui.onNodeWithText("Size")
        size.performScrollTo().performTextReplacement("127")
        stored("uiScale", "1.27")
        size.assertTextContains("127")
        size.performTextReplacement("160")
        stored("uiScale", "1.6")
        ui.onNodeWithText("example.org").performScrollTo().assertIsDisplayed()
        ui.preview("appearance-compact", dialogWithText("Appearance"))
        ui.onNodeWithContentDescription("Reset interface size").performScrollTo().performClick()
        stored("uiScale", "1.0")
        size.assertTextContains("100")
        size.performTextReplacement("70")
        stored("uiScale", "0.7")
        ui.onNodeWithText("Custom").performScrollTo().performClick()
        stored("theme", "CUSTOM")
        ui.onNodeWithText("Cards").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Slate").performClick()
        ui.onNodeWithText("Apply").performClick()
        stored("themeCards", "#607481")
    }

    @Test fun pinchChangesThePreviewAndPersistsTheFinalPercentage() {
        open()
        ui.onNodeWithText("example.org").performTouchInput {
            pinch(start0 = percentOffset(.35f, .5f), end0 = percentOffset(.2f, .5f),
                start1 = percentOffset(.65f, .5f), end1 = percentOffset(.8f, .5f))
        }
        stored("uiScale", "1.6")
        ui.onNodeWithText("Size").assertTextContains("160")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PaletteAppearanceTest {
    @Test fun customColorsKeepTextReadableAcrossBackgroundsAndSelectionStates() {
        fun readable(foreground: Color, background: Color) {
            val a = foreground.luminance()
            val b = background.luminance()
            val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
            assertTrue("Contrast ratio $ratio", ratio >= 4.5f)
        }
        for (bg in listOf("#000000", "#26292E", "#757575", "#767676", "#777777", "#2080AF", "#FFFF00", "#FFFFFF")) {
            for (card in listOf("#FFFFFF", "#000000", "#FF2233")) {
                val options = mapOf("theme" to "CUSTOM", "themeBackground" to bg, "themeCards" to card,
                    "themeAccent" to card, "themeText" to bg)
                with(netColors(options, systemDark = false)) {
                    assertEquals(options.color(ColorSlot.BACKGROUND), background)
                    for (surface in listOf(background, surfaceContainerLow, surfaceContainerHighest, secondaryContainer)) {
                        for (fg in listOf(onSurface, onSurfaceVariant, primary)) readable(fg, surface)
                    }
                    readable(onPrimary, primary)
                    readable(onPrimaryContainer, primaryContainer)
                }
            }
        }
    }

    @Test fun appearanceValidationRejectsInvalidScalesAndNonRgbColors() {
        val cfg = doc("theme" to "CUSTOM", "themeBackground" to "#c0fFee", "accent" to "CUSTOM",
            "accentSeed" to "#224466", "uiScale" to "0.7", "other" to "unrelated")
        cfg.checkAppearance()
        assertFalse("other" in cfg.appearancePreferences())
        assertEquals(.7f, cfg.appearancePreferences().scaleFactor())
        for (bad in listOf("uiScale" to "0.69", "uiScale" to "1.61", "uiScale" to "NaN",
            "theme" to "UNKNOWN", "accent" to "RED", "themeText" to "#fff", "themeCards" to "#ff123456",
            "accentSeed" to "#12345Z", "themeAccent" to 5)) {
            assertThrows(IllegalArgumentException::class.java) { cfg.change(bad).checkAppearance() }
        }
    }
}
