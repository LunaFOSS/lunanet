package com.lunanet.app

import android.app.Application
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class HistoryClearTest {
    @get:Rule val files = HistoryFiles()

    @Test fun filteredDeletionSpansBatchesAndKeepsOtherCapturesAndDailyTotals() = runBlocking {
        withTimeout(20_000) {
            val store = files.store()
            val history = History(store)
            history.configure { it.copy(persistent = true) }
            history.state.first { it.options.persistent }
            val bytes = ByteArray(STREAM_CHUNK_BYTES) { 5 }
            history.appendChunk("keep", "sent", 0, bytes)
            history.appendChunk("drop-1000", "sent", 0, bytes)
            val now = System.currentTimeMillis()
            fun event(id: String) = doc("id" to id, "time" to now, "status" to "closed")
            val events = JSONArray().put(event("keep"))
            val ids = (0..1000).mapTo(linkedSetOf()) { "drop-$it" }
            for (id in ids) events.put(event(id))
            history.drain(doc("events" to events))
            val totals = history.state.value.daily
            assertEquals(1002, totals.single().count)

            history.delete(ids)
            history.deletion.first { it?.stage == HistoryDeletion.Stage.SUCCEEDED }
            val after = history.state.value
            val kept = after.events.single()
            assertEquals("keep", kept.id)
            assertEquals(totals, after.daily)
            assertEquals(kept.diskSize + totals.single().diskSize, after.storageBytes)
            history.delete(setOf(totals.single().id))
            history.state.first { it.daily.isEmpty() }
            store.close()

            val reopened = files.store()
            val result = reopened.open()
            assertEquals(kept.diskSize, result.storageBytes)
            assertEquals("keep", result.events.single().id)
            assertTrue(result.daily.isEmpty())
            assertArrayEquals(bytes, reopened.chunk(kept.diskId, "sent", 0))
            reopened.close()
        }
    }

    @Test fun oneClearRemovesBothArchivesAndKeepsRecordingOpenFlows() = runBlocking {
        withTimeout(20_000) {
            val store = files.store()
            val history = History(store)
            val page = ByteArray(STREAM_CHUNK_BYTES) { 42 }
            fun flow(id: String, status: String = "closed", pages: Int = 1) =
                doc("id" to id, "time" to System.currentTimeMillis(), "status" to status,
                    "up" to page.size * pages, "hasPayload" to true,
                    "details" to doc("limitKiB" to UNLIMITED_CAPTURE, "sentChunks" to pages))
            suspend fun recordBatch(id: String, events: JSONArray = JSONArray()) {
                history.appendChunk(id, "sent", 0, page)
                events.put(flow(id))
                val now = System.currentTimeMillis()
                repeat(550) {
                    events.put(doc("id" to "$id-$it", "time" to now, "status" to "closed", "sentPreview" to "AQID"))
                }
                history.drain(doc("events" to events))
            }

            history.beginSession()
            recordBatch("temporary")
            history.configure { it.copy(persistent = true, captureKiB = UNLIMITED_CAPTURE) }
            history.state.first { it.options.persistent }
            history.appendChunk("live", "sent", 0, page)
            recordBatch("saved", JSONArray().put(flow("live", "active")))
            val before = history.state.value
            assertEquals(1_103, before.events.size)
            assertTrue(before.events.single { it.id == "temporary" }.sessionOnly)
            assertTrue(before.events.single { it.id == "saved" }.diskId > 0)
            val active = before.events.single { it.status == "active" }
            val pending = store.pendingBytes
            assertTrue(pending > page.size)

            history.delete()
            val cleared = history.state.first { it.daily.isEmpty() && it.events.size <= 1 }
            assertNull(cleared.error)
            assertEquals(before.options, cleared.options)
            assertEquals(before.sessionStart, cleared.sessionStart)
            assertEquals(listOf(active), cleared.events)
            assertEquals(pending, cleared.storageBytes)
            assertEquals(0, cleared.completedCount)
            assertEquals(0L, cleared.completedBytes)
            // Reopening would purge orphaned chunks and mask incomplete deletion.
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READONLY).use {
                assertEquals(0L, DatabaseUtils.queryNumEntries(it, "activity"))
                assertEquals(1L, DatabaseUtils.queryNumEntries(it, "chunks"))
            }

            val next = ByteArray(STREAM_CHUNK_BYTES) { 7 }
            history.appendChunk("live", "sent", 1, next)
            history.drain(eventPage(flow("live", pages = 2)))
            history.endSession()
            store.close()
            val reopened = files.store()
            val after = reopened.open()
            assertEquals(before.options, after.options)
            assertEquals(next.size.toLong(), after.daily.sumOf { it.up })
            val completed = after.events.single()
            assertEquals("live", completed.id)
            assertArrayEquals(page, reopened.chunk(completed.diskId, "sent", 0))
            assertArrayEquals(next, reopened.chunk(completed.diskId, "sent", 1))
            reopened.close()
        }
    }

    @Test fun interruptedCaptureClearKeepsCompletedBatchesAndCanRetryTheRest() = runBlocking {
        withTimeout(20_000) {
            val store = files.store()
            val history = History(store)
            history.configure { it.copy(persistent = true) }
            history.state.first { it.options.persistent }
            val now = System.currentTimeMillis()
            val events = JSONArray()
            repeat(530) { i ->
                events.put(doc("id" to "row-$i", "time" to now, "status" to "closed", "sentPreview" to "AQID"))
            }
            events.put(doc("id" to "ongoing", "time" to now, "status" to "active", "up" to 700))
            history.drain(doc("events" to events))
            val before = history.state.value
            val failed = before.events.single { it.id == "row-525" }
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("""CREATE TRIGGER stop_cleanup BEFORE UPDATE ON activity WHEN OLD.n=${failed.diskId}
                    BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END""")
                history.clearCaptures()
                val result = requireNotNull(history.deletion.first { it?.stage == HistoryDeletion.Stage.FAILED })
                assertTrue(result.freed > 0)
                val partial = history.state.value
                assertEquals(before.completedBytes - result.freed, partial.completedBytes)
                assertEquals(before.completedCount, partial.completedCount)
                assertEquals(before.daily, partial.daily)
                assertEquals("ongoing", partial.events.single { it.status == "active" }.id)
                assertTrue(partial.events.first { it.id == "row-0" }.captureRemoved)
                assertEquals("AQID", history.loadPayload(failed.id)?.sent)
                db.execSQL("DROP TRIGGER stop_cleanup")
            }
            history.clearCaptures()
            history.deletion.first { it?.stage == HistoryDeletion.Stage.SUCCEEDED }
            val after = history.state.value
            assertEquals(0L, after.completedCaptureBytes)
            assertEquals(before.completedCount, after.events.count { it.captureRemoved })
            history.endSession()
            store.close()
            val reopened = files.store()
            val restored = reopened.open()
            assertEquals(after.completedBytes, restored.storageBytes)
            assertTrue(restored.events.all { it.captureRemoved })
            reopened.close()
        }
    }
}
