package com.lunanet.app

import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TrafficMapTest {
    @get:Rule val ui = createComposeRule()

    @Test fun worldIncludesIslandsAndExcludesEnclavesFromSurroundingLand() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val countries = readWorld(context.assets.open("world.bin"))
        assertTrue(countries.map { it.code }.containsAll(countryCodes))
        val byCode = countries.associateBy { it.code }
        val lesotho = byCode.getValue("LS").label
        assertTrue(lesotho in byCode.getValue("LS"))
        assertFalse(lesotho in byCode.getValue("ZA"))
        val active = listOf(byCode.getValue("US"), byCode.getValue("SG"))
        val size = Size(320f, 180f)
        val map = MapViewport()
        assertEquals("US", map.pick(active, Offset(68f, 54f), size.width, 1f))
        assertEquals("SG", map.pick(active, Offset(251f, 89f), size.width, 4f))
        assertNull(map.pick(active, Offset(22f, 90f), size.width, 4f))
        val moved = map.transform(size, 3f, Offset(68f, 54f), Offset(30f, 5f))
        assertEquals("US", moved.pick(active, Offset(98f, 59f), size.width, 1f))
        assertEquals(Offset.Zero, moved.transform(size, .1f).origin)
    }

    @Test fun shadedCountriesToggleAndZoomControlsResetTheView() {
        var selected by mutableStateOf<String?>(null)
        val values = mapOf("US" to 20L, "BR" to 40L, "NL" to 4L, "JP" to 8L, "SG" to 1L)
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK", "accent" to "TEAL")) {
                Surface { TrafficMap(values, selected) { selected = it } }
            }
        }
        ui.waitUntil(10_000) { ui.onAllNodesWithContentDescription("Traffic map").fetchSemanticsNodes().isNotEmpty() }
        val map = ui.onNodeWithContentDescription("Traffic map")
        map.performTouchInput { click(percentOffset(.26f, .28f)) }
        ui.runOnIdle { assertEquals("US", selected) }
        ui.preview("traffic-map-compact")
        map.performTouchInput { click(percentOffset(.26f, .28f)) }
        ui.runOnIdle { assertNull(selected) }
        val reset = ui.onNodeWithContentDescription("Reset map")
        reset.assertIsNotEnabled()
        ui.onNodeWithContentDescription("Zoom in").assertIsDisplayed().performClick()
        reset.assertIsEnabled().performClick().assertIsNotEnabled()
    }

    @Test fun liveTrafficAndNavigationReuseGeographyWhileThemeChangesRefreshIt() {
        val state = TrafficMapState()
        var visible by mutableStateOf(true)
        var dark by mutableStateOf(false)
        var values by mutableStateOf(mapOf("US" to 100L, "BR" to 1L))
        ui.setContent {
            LunaTheme(mapOf("theme" to if (dark) "DARK" else "LIGHT", "accent" to "TEAL")) {
                if (visible) TrafficMap(values, null, state) {}
            }
        }
        ui.waitUntil(10_000) { state.background != null }
        val original = ui.runOnIdle { checkNotNull(state.background) }
        val map = ui.onNodeWithContentDescription("Traffic map")
        fun usColor() = map.captureToImage().toPixelMap().run { this[width / 4, height * 3 / 10] }
        val high = usColor()
        ui.runOnIdle { values = mapOf("US" to 1L, "BR" to 100L) }
        assertNotEquals(high, usColor())
        ui.onNodeWithContentDescription("Zoom in").performClick()
        ui.runOnIdle { visible = false }
        map.assertDoesNotExist()
        ui.runOnIdle { visible = true }
        ui.onNodeWithContentDescription("Reset map").assertIsEnabled()
        ui.runOnIdle {
            assertSame(original, state.background)
            dark = true
        }
        ui.waitUntil(10_000) { state.background !== original }
        ui.runOnIdle { assertSame(original.countries, state.background?.countries) }
    }
}
