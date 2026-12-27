package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class InvestigationScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    private fun start() {
        val application = app
        application.vault.useTestKey()
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { application.history.state.value.ready }
        val pkg = application.installSample("Reader", android.R.drawable.ic_menu_edit)
        val text = "saved payload"
        val data = Base64.getEncoder().encodeToString(text.encodeToByteArray())
        val now = System.currentTimeMillis()
        val event = HistoryEntry("reader", now, app = pkg, ip = "192.0.2.17", protocol = "tcp", up = text.length.toLong(),
            domain = "reader.example", visibility = "tls", status = "closed")
        application.history.recordEvent(event.metadata().change("sentPreview" to data))
        application.history.recordEvent(event.copy(id = "dns", dns = true, time = now - 500,
            protocol = "udp", domain = "notes.example", dnsCode = "NOERROR", dnsAnswers = listOf(event.ip)).metadata())
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText(event.domain)
    }

    private fun back() = ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }

    private fun createInvestigation(name: String) {
        ui.onNodeWithText("New investigation").performScrollTo().performClick()
        ui.onNodeWithText("Investigation name").performTextInput(name)
        ui.onNodeWithText("Create").performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText("Investigation name").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithText(name).performScrollTo().assertIsDisplayed()
    }

    @Test fun aSessionBookmarkKeepsTheCaptureAndAnnotationsAfterClearingHistory() {
        start()
        val history = app.history
        val library = history.investigations.library
        ui.onNodeWithText("reader.example").performClick()
        ui.onNodeWithContentDescription("Bookmark event").performClick()
        ui.awaitText("Save bookmark")
        ui.onNodeWithText("Notes").performTextInput("Unexpected transfer")
        ui.onNodeWithText("Tags").performTextInput("work, urgent, Work")
        createInvestigation("Background sync")
        ui.preview("bookmark-editor", dialogWithText("Save bookmark"))
        ui.onNodeWithText("Save bookmark").performClick()
        ui.waitUntil(10_000) { library.value.bookmarks.size == 1 && ui.onAllNodesWithText("Save bookmark")
            .fetchSemanticsNodes().isEmpty() }
        val mark = library.value.bookmarks.getValue("reader")
        assertEquals(listOf("work", "urgent"), mark.tags)
        assertEquals(setOf(library.value.cases.single().id), mark.caseIds)
        back()
        ui.onNodeWithContentDescription("Bookmarked").assertIsDisplayed()
        history.delete()
        ui.waitUntil(10_000) { history.state.value.events.isEmpty() }
        ui.onNodeWithContentDescription("Bookmarks").performClick()
        ui.awaitText("reader.example")
        ui.awaitText("In Background sync", substring = true)
        ui.onNodeWithText("Investigations").performClick()
        ui.onNodeWithText("Background sync").performClick()
        ui.awaitText("Search bookmarks")
        ui.onNodeWithText("Search bookmarks").performTextInput("unexpected reader")
        ui.awaitText("1 event", substring = true)
        ui.preview("investigations", dialogWithText("Bookmarks"))
        ui.onNodeWithText("reader.example").performClick()
        ui.onNodeWithText("Request and response data").performScrollTo().performClick()
        ui.awaitText("saved payload")
        back()
        ui.onNodeWithText("Search bookmarks").assertTextContains("unexpected reader")
        ui.onNodeWithContentDescription("Edit bookmark for reader.example").performClick()
        ui.onNodeWithText("Notes").performTextReplacement("Resolved")
        ui.onNodeWithText("Save changes").performClick()
        ui.awaitText("No matching bookmarks.")
        ui.onNodeWithText("Reset").performClick()
        ui.awaitText("Resolved", substring = true)
        ui.onNodeWithContentDescription("Edit bookmark for reader.example").performClick()
        ui.onNodeWithText("Remove bookmark").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals("Resolved", library.value.bookmarks.getValue("reader").note)
        ui.onNodeWithText("Remove bookmark").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(10_000) { library.value.bookmarks.isEmpty() }
        assertEquals(1, library.value.cases.size)
    }

    @Test fun chooseExistingBookmarksAndDeleteOnlyTheOpenInvestigation() {
        start()
        val library = app.history.investigations
        kotlinx.coroutines.runBlocking {
            val ids = app.history.state.value.events.filter { it.id in setOf("reader", "dns") }
            assertEquals(2, ids.size)
            assertNull(library.saveAll(ids, emptySet()))
        }
        ui.onNodeWithContentDescription("Bookmarks").performClick()
        ui.awaitText("All bookmarks")
        ui.onNodeWithText("Investigations").performClick()
        createInvestigation("Transfer review")
        ui.awaitText("Choose bookmarks")
        ui.onNodeWithText("Choose bookmarks").performClick()
        ui.awaitText("Save changes")
        val editor = hasAnyAncestor(dialogWithText("Save changes"))
        ui.waitUntil(10_000) { ui.onAllNodes(editor and hasText("reader.example")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(editor and hasText("reader.example")).performClick()
        ui.preview("choose-bookmarks", dialogWithText("Save changes"))
        ui.onNodeWithText("Save changes").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Save changes").fetchSemanticsNodes().isEmpty() }
        ui.awaitText("1 bookmark", substring = true)
        ui.onNode(hasAnyAncestor(dialogWithText("Bookmarks")) and hasText("notes.example")).assertDoesNotExist()
        ui.onNodeWithContentDescription("Bookmark actions").performClick()
        ui.onNodeWithText("Delete all bookmarks and investigations").assertDoesNotExist()
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithContentDescription("Delete investigation Transfer review").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { library.library.value.cases.isEmpty() }
        ui.awaitText("Unfiled")
        ui.onNodeWithText("Unfiled").performClick()
        ui.awaitText("2 bookmarks", substring = true)
        assertTrue(library.library.value.bookmarks.values.all { it.caseIds.isEmpty() })
        assertEquals(2, library.library.value.bookmarks.size)
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h760dp")
    fun bulkBookmarkKeepsTheFilterScopeAndDeletingACollectionLeavesTheBookmark() {
        start()
        val library = app.history.investigations.library
        ui.onNodeWithContentDescription("Search activity").performClick()
        ui.onNodeWithText("Search activity").performTextInput("notes.example")
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText("reader.example").fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithText("notes.example").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.onNodeWithText("Bookmark results").performClick()
        ui.awaitText("Save bookmarks")
        createInvestigation("DNS review")
        ui.preview("bulk-bookmark", dialogWithText("Save bookmarks"))
        ui.onNodeWithText("Save bookmarks").assertIsEnabled().performClick()
        ui.awaitDialogsClosed()
        assertEquals(setOf("dns"), library.value.bookmarks.keys)
        ui.onNodeWithContentDescription("Bookmarks").performClick()
        ui.awaitText("All bookmarks")
        ui.onNodeWithText("Investigations").performClick()
        ui.preview("manage-investigations", dialogWithText("Bookmarks"))
        ui.onNodeWithContentDescription("Delete investigation DNS review").performClick()
        ui.onNodeWithText("Delete “DNS review”?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals("DNS review", library.value.cases.single().name)
        ui.onNodeWithContentDescription("Delete investigation DNS review").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { library.value.cases.isEmpty() }
        assertTrue(library.value.bookmarks.getValue("dns").caseIds.isEmpty())
        ui.onNodeWithText("Investigations").performClick()
        ui.awaitText("Unfiled")
    }
}
