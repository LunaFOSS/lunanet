package com.lunanet.app

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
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
internal class NestedScrollTest {
    @get:Rule val ui = createComposeRule()
    private val page = ScrollState(100)
    private val panel get() = ui.onNodeWithTag("panel")

    private fun show(content: @Composable (Modifier) -> Unit) {
        ui.setContent {
            LunaTheme {
                Column(Modifier.fillMaxSize().verticalScroll(page)) {
                    Spacer(Modifier.fillMaxWidth().height(260.dp).testTag("static"))
                    content(Modifier.fillMaxWidth().heightIn(max = 180.dp).testTag("panel"))
                    Spacer(Modifier.height(1000.dp))
                }
            }
        }
    }

    @Test fun overflowKeepsDragsAndFlingsInsideTheListAtBothEnds() {
        val list = LazyListState()
        show { modifier ->
            ScrollList(modifier, list) {
                items(5) { Spacer(Modifier.fillMaxWidth().height(48.dp)) }
            }
        }
        repeat(2) {
            panel.performTouchInput { swipeUp(durationMillis = 120) }
            ui.runOnIdle {
                assertFalse(list.canScrollForward)
                assertTrue(list.canScrollBackward)
                assertEquals(100, page.value)
            }
        }
        repeat(2) {
            panel.performTouchInput { swipeDown(durationMillis = 120) }
            ui.runOnIdle {
                assertTrue(list.canScrollForward)
                assertFalse(list.canScrollBackward)
                assertEquals(100, page.value)
            }
        }
        ui.onNodeWithTag("static").performTouchInput { swipeUp() }
        ui.runOnIdle { assertTrue(page.value > 100) }
    }

    @Test fun aShortListScrollsWithThePage() {
        show { modifier ->
            ScrollList(modifier) {
                items(2) { Spacer(Modifier.fillMaxWidth().height(64.dp)) }
            }
        }
        panel.performTouchInput { swipeUp() }
        ui.runOnIdle { assertTrue(page.value > 100) }
    }

    @Test fun aResizedViewportStopsCapturingScrollWhenTheContentFits() {
        var height by mutableStateOf(220.dp)
        val inner = ScrollState(0)
        show { modifier ->
            Box(modifier.keepScrollInside(inner).verticalScroll(inner)) {
                Spacer(Modifier.fillMaxWidth().height(height))
            }
        }
        panel.performTouchInput { swipeUp() }
        ui.runOnIdle {
            assertTrue(inner.value > 0)
            assertEquals(100, page.value)
            height = 140.dp
        }
        panel.performTouchInput { swipeUp() }
        ui.runOnIdle {
            assertEquals(0, inner.value)
            assertTrue(page.value > 100)
        }
    }
}
