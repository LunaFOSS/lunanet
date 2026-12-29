package com.lunanet.app

import android.content.ClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h700dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SubnetCalculatorTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun compareConvertAndCopyAnExactRangeWithTheVpnOff() {
        ui.awaitText("Tools")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Subnet calculator").performScrollTo().performClick()
        ui.onNodeWithText("Address or subnet").performTextReplacement("192.0.2.41/27")
        ui.onNodeWithText("Compare with (optional)").performTextReplacement("192.0.2.63")
        ui.onNodeWithText("Overlap").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("192.0.2.32/27").performScrollTo().assertIsDisplayed()
        ui.preview("subnet-comparison", dialogWithText("Subnet calculator"))

        ui.onNodeWithText("Convert").performScrollTo().performClick()
        ui.onNodeWithText("0xc0000229").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Range to CIDR").performScrollTo().performClick()
        ui.onNodeWithText("First address").assertTextContains("192.0.2.32")
        ui.onNodeWithText("Last address").assertTextContains("192.0.2.63")
        ui.onNodeWithText("First address").performTextReplacement("192.0.2.64")
        ui.onNodeWithText("The first address must come before or equal the last address.").assertExists()
        ui.onNodeWithText("First address").performTextReplacement("192.0.2.55")
        ui.onNodeWithContentDescription("Copy 2 CIDR blocks").performScrollTo().performClick()
        val clipboard = ui.activity.getSystemService(ClipboardManager::class.java)
        assertEquals("192.0.2.55/32\n192.0.2.56/29", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        ui.onNodeWithText("Subnet").performScrollTo().performClick()
        ui.onNodeWithText("Overlap").assertExists()
    }
}
