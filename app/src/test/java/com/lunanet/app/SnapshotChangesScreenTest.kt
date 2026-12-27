package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h760dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SnapshotChangesScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun searchByChangedAddressAndReviewOnlyItsGroupBeforeRestore() {
        val current = initial()
        val profile = current.profiles.single()
        val group = doc("id" to newId(), "name" to "Lab servers", "ips" to "192.0.2.1")
        val old = current.withProfile(profile.replace("destinationGroups", group))
        val added = List(9) { newRule().change("name" to "Rule $it", "ports" to "${8000 + it}") }
        val saved = current.withProfile(profile.replace("destinationGroups", group.change("ips" to "192.0.2.8"))
            .change("rules" to JSONArray(added)))
        val changes = snapshotDifferences(old, saved)
        var target: RestoreTarget? = null
        ui.setContent {
            LunaTheme {
                SheetFrame("Compare", {}) {
                    SnapshotChanges(changes) { target = it }
                }
            }
        }
        ui.onNodeWithText("Search changes").performTextInput("192.0.2.8")
        ui.awaitText("Lab servers")
        ui.onNodeWithText("Lab servers").performScrollTo().performClick()
        ui.awaitText("Restore group")
        val detail = hasAnyAncestor(dialogWithText("Restore group"))
        ui.onNode(detail and hasText("192.0.2.1")).assertIsDisplayed()
        ui.onNode(detail and hasText("192.0.2.8")).assertIsDisplayed()
        ui.preview("snapshot-group-differences", dialogWithText("Restore group"))
        ui.onNode(detail and hasContentDescription("Close")).performClick()
        assertNull(target)
        ui.onNodeWithText("Search changes").assertTextContains("192.0.2.8")
        ui.onNodeWithText("Lab servers").performClick()
        ui.onNodeWithText("Restore group").performClick()
        assertEquals(RestoreTarget(RestoreKind.GROUP, profile.id, group.id), target)
    }
}
