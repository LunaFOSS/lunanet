package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class GroupViewChangesTest {
    @get:Rule val ui = createComposeRule()
    private val original = doc("id" to newId(), "name" to "Media", "apps" to "example.reader, example.player")
    private val profile = initial().profiles.single().replace("appGroups", original)
    private val query = HistoryQuery(appGroup = profile.activityGroup(original))
    private val included = SavedActivityView(newId(), "Streaming", HistorySource.EVENTS, query, alert = ActivityAlert())
    private val hidden = SavedActivityView(newId(), "Other apps", HistorySource.DAILY, query.copy(excludeApps = true))
    private val draft = original.change("apps" to "example.player, example.music")

    @Test fun effectiveMembershipMatchesTheViewQueryForBothFilterDirections() {
        val unknown = draft.change("apps" to "?, example.music")
        val views = listOf(included, hidden).flatMap { view ->
            listOf(view, view.copy(query = view.query.copy(apps = setOf("", "example.reader"))))
        }
        val proposed = profile.activityGroup(unknown)
        for (change in groupViewChanges(profile, original, unknown, views)) {
            val before = change.view.query
            val after = before.copy(appGroup = proposed)
            val rows = listOf("", "example.reader", "example.player", "example.music", "example.mail")
                .mapIndexed { i, pkg -> HistoryEntry("event-$i", 10L, app = pkg) }
            fun HistoryQuery.matches() = run(rows, 20L, java.time.ZoneOffset.UTC)!!.matching.mapTo(mutableSetOf()) { it.app }
            assertEquals(after.matches() - before.matches(), change.included)
            assertEquals(before.matches() - after.matches(), change.excluded)
        }
        val rename = original.change("name" to "Entertainment")
        assertFalse(groupViewChanges(profile, original, rename, views).any { it.changed })
    }

    @Test fun collapsedSummaryCountsAffectedAlertsAndRowsShowAppChangesOnExpansion() {
        val app = RuntimeEnvironment.getApplication()
        app.installSample("Reader", android.R.drawable.ic_menu_agenda)
        app.installSample("Music", android.R.drawable.ic_media_play)
        val unchanged = included.copy(id = newId(), name = "All players",
            query = query.copy(apps = setOf("example.reader", "example.music")))
        ui.setContent {
            LunaTheme { Sheet("Edit app group", {}) {
                GroupViewChanges(profile, original, draft, listOf(unchanged, included, hidden))
            } }
        }
        ui.onNodeWithText("2 of 3 affected", substring = true).assertIsDisplayed()
        ui.onNodeWithText("1 active alert", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Streaming").assertDoesNotExist()
        ui.onNodeWithText("Saved views").performClick()
        ui.awaitText("Reader")
        ui.awaitText("Music")
        ui.onAllNodesWithText("Will include").assertCountEquals(2)
        ui.onAllNodesWithText("Will exclude").assertCountEquals(2)
        ui.onNodeWithText("App filter unchanged").assertIsDisplayed()
        ui.preview("app-group-view-changes", dialogWithText("Edit app group"))
    }
}
