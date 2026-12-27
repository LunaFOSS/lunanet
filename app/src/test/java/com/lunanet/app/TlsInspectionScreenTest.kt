package com.lunanet.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TlsInspectionScreenTest : InspectionSamples() {
    @get:Rule val ui = createComposeRule()

    @Test fun offerAndExtensionListsOpenSeparatelyOnANarrowScreen() {
        val report = inspectTraffic(false, "tcp", "", record(client), byteArrayOf())
        ui.setContent {
            LunaTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Disclosure("Protocol details", initiallyOpen = true) { ProtocolInspectionResult(report) }
                }
            }
        }
        val suite = ui.onNodeWithText("TLS_AES_128_GCM_SHA256", substring = true)
        val extension = ui.onNodeWithText("server_name (0x0000)", substring = true)
        suite.assertDoesNotExist()
        ui.onNodeWithText("Cipher suites offered").performScrollTo().performClick()
        suite.performScrollTo().assertIsDisplayed()
        extension.assertDoesNotExist()
        ui.onNodeWithText("Client extensions").performScrollTo().performClick()
        extension.performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Cipher suites offered").performScrollTo().performClick()
        suite.assertDoesNotExist()
        extension.performScrollTo().assertIsDisplayed()
    }
}
