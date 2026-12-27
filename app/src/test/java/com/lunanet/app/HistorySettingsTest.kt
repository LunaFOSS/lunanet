package com.lunanet.app

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HistorySettingsTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val files = HistoryFiles()
    @get:Rule val bookmarks = HistoryFiles()
    private val store by lazy { files.store() }

    private fun openHistory(): History {
        val history = History(store, archive = bookmarks::store)
        val navigation = HistoryNavigation()
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                HistoryScreen(history, true, navigation, {}) {}
            }
        }
        return history
    }

    private fun openSettings(theme: Map<String, String> = emptyMap()): History {
        val history = History(store)
        ui.setContent {
            LunaTheme(theme) {
                Sheet("Activity settings", {}) { HistorySettings(history) }
            }
        }
        return history
    }

    @Test fun unsupportedHistoryIsOnlyClearedAfterConfirmationAndRecordingCanResume() {
        val existing = files.store()
        existing.open()
        existing.saveOptions(HistoryOptions(persistent = true))
        existing.transaction { existing.save(HistoryEntry("saved", System.currentTimeMillis(), status = "closed")) }
        existing.close()
        val before = files.database.readBytes()
        val unsupported = Doc(requireNotNull(files.settings)).apply { put("version", getInt("version") + 1) }.toString()
        files.settings = unsupported

        val history = openSettings()
        ui.awaitText("Clear history")
        assertTrue(history.state.value.unsupportedVersion)
        ui.onNodeWithText("Save new activity").assertDoesNotExist()
        ui.onNodeWithText("Clear history").performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(unsupported, files.settings)
        assertArrayEquals(before, files.database.readBytes())

        ui.onNodeWithText("Clear history").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.awaitText("Save new activity")
        val state = history.state.value
        assertTrue(state.ready)
        assertFalse(state.unsupportedVersion)
        assertTrue(state.events.isEmpty())
        assertFalse(files.database.exists())
        assertEquals(HistoryOptions(), state.options)
        history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to "new", "status" to "closed"))
        assertEquals("new", history.state.value.events.single().id)
    }

    @Test fun captureChoiceAppliesToNewConnectionsAndKeepsCleanupSeparate() {
        val history = openSettings(mapOf("accent" to "TEAL"))
        ui.awaitText("First 4 KiB each way", substring = true)
        ui.onNodeWithText("How much to capture").performClick()
        val picker = isDialog() and hasAnyDescendant(hasText("Applies to new connections.", substring = true))
        ui.onNode(hasText("First 1 MiB each way") and hasAnyAncestor(picker)).assertIsDisplayed()
        ui.onNode(hasText("First 4 MiB each way") and hasAnyAncestor(picker)).assertIsDisplayed()
        ui.onNode(hasText("First 16 MiB each way") and hasAnyAncestor(picker)).assertIsDisplayed()
        val end = ui.onNode(hasText("No limit") and hasAnyAncestor(picker))
        end.performScrollTo().assertIsDisplayed()
        ui.preview("capture-choices", dialogWithText("First 16 MiB each way"))
        end.performClick()
        ui.awaitText("Capture storage is 128 MiB", substring = true)
        ui.preview("capture-unlimited", dialogWithText("Activity settings"))
        assertEquals(HistoryOptions(captureKiB = UNLIMITED_CAPTURE), history.state.value.options)
        assertEquals(UNLIMITED_CAPTURE, Doc(requireNotNull(files.settings)).getInt("captureKiB"))
        ui.onNodeWithText("How much to capture").performClick()
        ui.onNode(hasText("First 16 MiB each way") and hasAnyAncestor(picker)).performScrollTo().performClick()
        ui.awaitText("Up to 64 MiB per connection.", substring = true)
        assertEquals(16384, history.state.value.options.captureKiB)
    }

    private fun custom(title: String, field: String, input: String) {
        ui.onNodeWithText(title).performScrollTo().performClick()
        ui.onNodeWithText("Custom…").assertIsDisplayed().performClick()
        ui.onNodeWithText(field).performTextReplacement(input)
    }

    @Test fun customLimitsValidateUnitsAndSurviveReopening() {
        val history = openSettings()
        ui.awaitText("Save new activity")
        custom("How much to capture", "Per direction", "0")
        val save = ui.onNodeWithText("Save")
        save.assertIsNotEnabled()
        val field = ui.onNodeWithText("Per direction")
        field.performTextReplacement("2147483648")
        save.assertIsNotEnabled()
        field.performTextReplacement("2048")
        ui.onNodeWithText("GiB").performClick()
        save.assertIsNotEnabled()
        ui.onNodeWithText("KiB").performClick()
        field.performTextReplacement("1537")
        ui.preview("capture-custom", dialogWithText("Per direction"))
        save.assertIsEnabled().performClick()
        ui.awaitText("First 1537 KiB each way")
        ui.awaitText("Up to 6148 KiB per connection.")
        custom("How much to capture", "Per direction", "21")
        ui.onNodeWithText("MiB").performClick()
        save.performClick()
        ui.awaitText("First 21 MiB each way")
        custom("Keep history for", "Days", "11")
        save.performClick()
        ui.awaitText("11 days")
        custom("History size", "Size", "3")
        ui.onNodeWithText("GiB").performClick()
        ui.preview("cleanup-custom", dialogWithText("Size"))
        save.performClick()
        ui.awaitText("3 GiB")
        custom("Number of events", "Events", "42")
        save.performClick()
        ui.awaitText("42")
        val expected = HistoryOptions(captureKiB = 21 * 1024, days = 11, maxMiB = 3 * 1024, maxEvents = 42)
        assertEquals(expected, history.state.value.options)
        assertEquals(expected, files.store().open().options)
    }

    @Test fun reducingACustomCleanupLimitWaitsForConfirmation() {
        val history = openSettings(mapOf("theme" to "DARK"))
        ui.awaitText("Save new activity")
        for (id in listOf("old", "new")) {
            history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to id, "status" to "closed"))
        }
        ui.awaitText("Clear history")
        for (action in listOf("Cancel", "Apply")) {
            custom("Number of events", "Events", "1")
            ui.onNodeWithText("Save").performClick()
            ui.onNodeWithText("Apply this limit?").assertIsDisplayed()
            assertEquals(0, history.state.value.options.maxEvents)
            assertEquals(2, history.state.value.events.size)
            ui.onNodeWithText(action).performClick()
        }
        ui.waitUntil(10_000) { history.state.value.options.maxEvents == 1 }
        assertEquals("new", history.state.value.events.single().id)
        custom("How much to capture", "Per direction", "1")
        ui.onNodeWithText("Save").performClick()
        ui.awaitText("First 1 KiB each way")
        assertEquals("new", history.state.value.events.single().id)
    }

    @Test fun customCaptureLimitsStayWithinHistoryAndPersistSeparately() {
        val history = openSettings(mapOf("theme" to "DARK"))
        ui.awaitText("Same as history")
        custom("Keep captures for", "Days", "8")
        ui.onNodeWithText("Save").assertIsNotEnabled()
        ui.onNodeWithText("Days").performTextReplacement("2")
        ui.onNodeWithText("Save").performClick()
        ui.awaitText("2 days")
        custom("Capture storage", "Size", "5")
        ui.onNodeWithText("GiB").performClick()
        ui.onNodeWithText("Save").performClick()
        ui.awaitText("5 GiB")
        val expected = HistoryOptions(captureDays = 2, maxCaptureMiB = 5120)
        assertEquals(expected, history.state.value.options)
        assertEquals(expected, files.store().open().options)
        ui.onNodeWithText("Keep history for").performScrollTo().performClick()
        ui.onNodeWithText("Today only").performClick()
        ui.awaitText("Same as history")
        assertEquals(0, history.state.value.options.captureDays)
        assertEquals(5120, history.state.value.options.maxCaptureMiB)
    }

    @Test fun applyingCaptureLimitShowsSelectionWhileQueuedAndKeepsHistory() {
        val history = openHistory()
        ui.awaitText("Session only")
        val block = ByteArray(STREAM_CHUNK_BYTES) { 7 }
        for (id in listOf("first", "second")) {
            repeat(5) { history.appendChunk(id, "sent", it, block) }
            history.recordEvent(doc("id" to id, "time" to System.currentTimeMillis(), "status" to "closed",
                "hasPayload" to true, "details" to doc("sentChunks" to 5)))
        }
        val before = history.state.value
        ui.onNodeWithText("Session only").performClick()
        custom("Capture storage", "Size", "1")
        ui.onNodeWithText("Save").performClick()
        ui.awaitText("Remove 1 capture and free", substring = true)
        ui.preview("cleanup-preview", dialogWithText("Apply this limit?"))
        val release = CountDownLatch(1)
        history.configure {
            check(release.await(15, TimeUnit.SECONDS))
            it
        }
        try {
            ui.onNodeWithText("Apply").performClick()
            ui.onNodeWithText("Applying limit…").assertIsDisplayed()
            ui.onNodeWithText("1 MiB").assertIsDisplayed()
            ui.onNodeWithText("Capture storage").assertHasNoClickAction()
            ui.preview("cleanup-busy", dialogWithText("Activity settings"))
            val pending = history.deletion.value
            history.changeLimit(CleanupChange(RetentionLimit.CAPTURE_STORAGE, 1))
            history.clearCaptures()
            assertSame(pending, history.deletion.value)
            assertEquals(before, history.state.value)
            ui.onNodeWithContentDescription("Close").performClick()
            ui.awaitDialogsClosed()
            ui.onNodeWithText("Applying limit…").assertIsDisplayed()
            ui.onNodeWithText("Session only").performClick()
            ui.onNodeWithText("Applying limit…").performScrollTo().assertIsDisplayed()
        } finally {
            release.countDown()
        }
        ui.awaitText("Limit applied")
        val after = history.state.value
        assertEquals(1, after.options.maxCaptureMiB)
        assertEquals(before.daily, after.daily)
        assertEquals(2, after.completedCount)
        assertTrue(after.events.first().captureRemoved)
        assertEquals(before.events.last(), after.events.last())
        assertEquals(before.events.last().captureSize, after.completedCaptureBytes)
        assertEquals(before.completedBytes - after.completedBytes, history.deletion.value?.freed)
    }

    @Test fun manualCaptureClearRequiresConfirmationAndKeepsEventsAndDailyTotals() {
        val history = openSettings()
        ui.awaitText("Save new activity")
        history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to "first",
            "status" to "closed", "sentPreview" to "AQID", "pcap" to "AQID"))
        ui.awaitText("Clear captured data")
        val before = history.state.value
        ui.onNodeWithText("Clear captured data").performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(before, history.state.value)
        ui.onNodeWithText("Clear captured data").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.awaitText("Captured data cleared")
        ui.onNodeWithText("Clear captured data").assertDoesNotExist()
        ui.onNodeWithText("Clear history").assertIsDisplayed()
        val after = history.state.value
        assertTrue(after.events.single().captureRemoved)
        assertEquals(before.daily, after.daily)
        assertEquals(0L, after.captureBytes)
        assertEquals(before.options, after.options)
    }

    @Test fun clearShowsProgressWhileQueuedAndConfirmsCompletion() {
        val history = openHistory()
        history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to "saved", "status" to "closed"))
        ui.awaitText("Session only")
        ui.onNodeWithText("Session only").performClick()
        ui.awaitText("Clear history")
        val release = CountDownLatch(1)
        history.configure {
            check(release.await(15, TimeUnit.SECONDS))
            it
        }
        try {
            ui.onNodeWithText("Clear history").performClick()
            ui.onNodeWithText("Delete").performClick()
            ui.onNodeWithText("Clearing history…").assertIsDisplayed()
            ui.onNodeWithText("Clear history").assertDoesNotExist()
            ui.onNodeWithText("Delete").assertDoesNotExist()
            ui.onNodeWithText("History cleared").assertDoesNotExist()
            ui.preview("history-clearing", dialogWithText("Activity settings"))
            ui.onNodeWithContentDescription("Close").performClick()
            ui.awaitDialogsClosed()
            ui.onNodeWithText("Clearing history…").assertIsDisplayed()
            ui.onNodeWithText("Session only").performClick()
            ui.onNodeWithText("Clearing history…").assertIsDisplayed()
            ui.onNodeWithText("Clear history").assertDoesNotExist()
            val first = history.deletion.value
            history.delete()
            assertSame(first, history.deletion.value)
        } finally {
            release.countDown()
        }
        ui.awaitText("History cleared")
        ui.onNodeWithText("Active connections and new activity still appear.").assertIsDisplayed()
        assertTrue(history.state.value.events.isEmpty())
        assertTrue(history.state.value.daily.isEmpty())
        ui.preview("history-cleared", dialogWithText("Activity settings"))
    }

    @Test fun failedClearKeepsTheCaptureAndOffersAnotherTry() {
        val history = openSettings()
        ui.awaitText("Save new activity")
        val bytes = ByteArray(STREAM_CHUNK_BYTES) { 19 }
        history.appendChunk("saved", "sent", 0, bytes)
        history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to "saved", "status" to "closed"))
        ui.awaitText("Clear history")
        val before = history.state.value
        SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("""CREATE TRIGGER refuse_clear BEFORE DELETE ON activity
                BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END""")
            ui.onNodeWithText("Clear history").performClick()
            ui.onNodeWithText("Delete").performClick()
            ui.awaitText("Couldn’t clear history")
            ui.onNodeWithText("History cleared").assertDoesNotExist()
            assertEquals(before, history.state.value)
            assertArrayEquals(bytes, store.chunk(before.events.single().diskId, "sent", 0))
            db.execSQL("DROP TRIGGER refuse_clear")
        }
        ui.onNodeWithText("Clear history").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.awaitText("History cleared")
        ui.onNodeWithText("Couldn’t clear history").assertDoesNotExist()
        assertTrue(history.state.value.events.isEmpty())
    }

    @Test fun pausingDoesNotPromptOrDeleteAndClearRequiresConfirmation() {
        val history = openSettings(mapOf("theme" to "DARK"))
        ui.awaitText("Save new activity", substring = true)
        val save = ui.onNodeWithText("Save new activity")
        save.assertIsOff().performClick()
        ui.waitUntil(10_000) { history.state.value.options.persistent }
        history.recordEvent(doc("time" to System.currentTimeMillis(), "id" to "saved",
            "app" to "example.test", "status" to "closed", "receivedPreview" to "AQID"))
        ui.awaitText("Clear history", substring = true)
        save.assertIsOn().performClick()
        ui.waitUntil(10_000) { !history.state.value.options.persistent }
        save.assertIsOff()
        ui.onNodeWithText("Saved history stays.", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Delete").assertDoesNotExist()
        assertEquals("saved", history.state.value.events.single().id)
        ui.preview("activity-paused", isDialog())
        ui.onNodeWithText("Clear history").performClick()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals("saved", history.state.value.events.single().id)
        ui.onNodeWithText("Clear history").performClick()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { history.state.value.events.isEmpty() && history.state.value.daily.isEmpty() }
        save.assertIsOff()
        ui.onNodeWithText("Clear history").assertDoesNotExist()
    }
}
