package com.lunanet.app

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class VpnFilterBarTest {
    @get:Rule val ui = createComposeRule()

    @Test fun filtersStayReachableWithoutScrollingAndOnlyOneIsSelected() {
        val width = mutableStateOf(375.dp)
        val selected = mutableStateOf(ServerFilter.ALL)
        ui.setContent {
            LunaTheme(mapOf("accent" to "TEAL")) {
                Surface(Modifier.width(width.value).testTag("filters")) {
                    VpnFilterBar(selected.value) { selected.value = it }
                }
            }
        }
        val bar = ui.onNodeWithTag("filters")
        ui.onNodeWithContentDescription("All").assertIsSelected()
        for (available in listOf(375, 324, 288, 284)) {
            ui.runOnIdle { width.value = available.dp }
            for (label in listOf("All", "Selected", "Favorites", "Recent", "WireGuard", "Tailscale")) {
                val button = ui.onNodeWithContentDescription(label)
                button.assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                button.performClick().assertIsSelected()
                ui.onAllNodes(isSelected()).assertCountEquals(1)
                bar.assertHeightIsEqualTo(if (available < 288) 96.dp else 48.dp)
                if (available == 375 && label == "WireGuard") {
                    ui.preview("vpn-filters", hasTestTag("filters"))
                }
            }
        }
    }
}
