package com.lunanet.app

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class HistoryRestoreTest {
    @get:Rule val files = HistoryFiles()
    private val now = System.currentTimeMillis()
    private val options = HistoryOptions(persistent = true)
    private val old = HistoryEntry("old", now - 60_000, status = "closed", app = "example.reader", up = 20)

    private fun seed(count: Int = 1, app: (Int) -> String = { old.app }) {
        val store = files.store()
        store.open()
        store.saveOptions(options)
        val book = HistoryBook(HistoryState(options), store)
        store.transaction {
            book.accept((1..count).asSequence().map { old.copy(id = "event-$it", time = old.time + it, app = app(it)) },
                now, 10, ZoneId.systemDefault())
        }
        store.close()
    }

    // Hold the storage reader at page boundaries while the normal writer
    // handles a complete start, poll and stop.
    private class Reader : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        private var released = false
        @Synchronized override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (released) Dispatchers.IO.dispatch(context, block) else queue.put(block)
        }
        fun advance() = requireNotNull(queue.poll(5, TimeUnit.SECONDS)).run()
        @Synchronized fun release() {
            released = true
            while (queue.isNotEmpty()) queue.remove().run()
        }
    }

    @Test fun liveCaptureAndUsageProceedWhileOlderHistoryIsStillEncrypted() = runBlocking {
        withTimeout(20_000) {
            seed(410)
            val reader = Reader()
            val store = files.store()
            val history = History(store, reader = reader)
            history.beginSession()
            assertTrue(history.state.value.restoring)
            val data = ByteArray(STREAM_CHUNK_BYTES) { 23 }
            history.appendChunk("live", "sent", 0, data)
            val flow = old.copy(id = "live", up = 99, time = now, storedPayload = true,
                details = """{"sentChunks":1}""")
            history.drain(doc("events" to JSONArray().put(flow.metadata())))
            assertEquals(99L, history.totals.value.up)
            reader.advance()
            val usage = history.state.first { it.daily.singleOrNull()?.count == 411 }
            assertEquals(99L + 410 * 20, usage.daily.single().up)
            assertEquals("live", usage.events.single().id)
            reader.advance()
            val recent = history.state.first { it.events.size > 1 }
            assertTrue(recent.restoring)
            assertTrue(recent.events.any { it.id == "event-410" })
            assertFalse(recent.events.any { it.id == "event-1" })
            reader.advance()
            val progress = history.state.first { it.progress.total != null }.progress
            assertEquals(411L, progress.total)
            val saved = recent.events.count { it.id != "live" } + recent.daily.size
            assertEquals(saved.toLong(), progress.read)
            history.endSession()
            assertEquals(0L, history.state.value.sessionStart)
            reader.release()
            val complete = history.state.first { it.ready }
            assertEquals(411, complete.events.size)
            assertEquals("event-1", complete.events.first().id)
            assertEquals("live", complete.events.last().id)
            assertArrayEquals(data, history.captureParts(flow)?.read("sent", 0))
            store.close()
            val next = files.store().open()
            assertEquals(complete.daily, next.daily)
            assertEquals(complete.storageBytes, next.storageBytes)
            assertEquals(complete.events, next.events)
        }
    }

    @Test fun bothTabsShowRecentRowsBeforeEitherArchiveFinishes() = runBlocking {
        withTimeout(15_000) {
            seed(90) { "example.reader$it" }
            // One total will be discovered by the events cursor before the
            // second page of the usage index. Count it exactly once.
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("DELETE FROM usage_rows WHERE n=(SELECT min(n) FROM usage_rows)")
            }
            val reader = Reader()
            val history = History(files.store(), reader = reader)
            reader.advance()
            reader.advance()
            val partial = history.state.first { it.events.isNotEmpty() && it.daily.isNotEmpty() }
            assertTrue(partial.restoring)
            assertTrue(partial.daily.size < 90 && partial.events.size < 90)
            assertTrue(partial.events.any { it.id == "event-90" })
            reader.advance()
            assertEquals(180L, history.state.first { it.progress.total != null }.progress.total)
            reader.release()
            val full = history.state.first { it.ready }
            assertEquals(90, full.events.size)
            assertEquals(90, full.daily.size)
            assertEquals(90 * old.up, full.daily.sumOf { it.up })
        }
    }

    @Test fun failedLiveWriteDuringRestoreNeverExposesRolledBackRowsOrLeavesStagedChunks() = runBlocking {
        withTimeout(15_000) {
            seed()
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("""CREATE TRIGGER stop_total BEFORE INSERT ON usage_rows
                    BEGIN SELECT RAISE(ABORT,'Simulated failure'); END""")
            }
            val reader = Reader()
            val store = files.store()
            val history = History(store, reader = reader)
            history.beginSession()
            history.appendChunk("live", "sent", 0, ByteArray(STREAM_CHUNK_BYTES))
            history.drain(eventPage(old.copy(id = "live", time = now).metadata()))
            val failed = history.state.first { it.error != null }
            assertTrue(failed.events.isEmpty() && failed.daily.isEmpty())
            reader.release()
            history.endSession()
            assertEquals(0L, store.pendingBytes)
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                assertEquals(0L, android.database.DatabaseUtils.queryNumEntries(db, "chunks"))
            }
            assertEquals(listOf("event-1"), files.store().open().events.map { it.id })
        }
    }

    @Test fun failedPageCannotKeepTemporaryActivityAccessibleAfterStop() = runBlocking {
        withTimeout(15_000) {
            seed()
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("UPDATE activity SET info=zeroblob(48) WHERE n=1")
            }
            val reader = Reader()
            val store = files.store()
            val history = History(store, reader = reader)
            history.beginSession()
            history.configure { it.copy(persistent = false) }
            history.state.first { it.restoring && !it.options.persistent }
            history.appendChunk("temporary", "sent", 0, ByteArray(STREAM_CHUNK_BYTES))
            history.drain(eventPage(old.copy(id = "temporary", time = now, storedPayload = true,
                details = """{"sentChunks":1}""").metadata()))
            val row = history.state.value.events.single()
            val capture = requireNotNull(history.captureParts(row))
            assertTrue(row.sessionOnly)
            reader.release()
            history.state.first { it.error != null }
            history.endSession()
            assertEquals(0L, history.state.value.sessionStart)
            assertTrue(history.state.value.events.isEmpty())
            assertTrue(history.state.value.daily.isEmpty())
            assertNull(capture.read("sent", 0))
            assertNull(store.chunk(row.diskId, "sent", 0))
        }
    }

    @Test fun existingRowsGainAUsageIndexAndExpiredCapturesStayOutOfPartialResults() = runBlocking {
        withTimeout(15_000) {
            seed(7)
            val store = files.store()
            store.open()
            store.saveOptions(options.copy(captureDays = 1, maxEvents = 8))
            store.transaction {
                store.save(old.copy(id = "expired", time = now - 10 * 86_400_000L))
                store.save(old.copy(id = "kept", time = now - 2 * 86_400_000L,
                    payload = CapturedBytes.read(doc("sentPreview" to "AQID"))))
            }
            store.close()
            SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("DROP TRIGGER drop_usage")
                it.execSQL("DROP TABLE usage_rows")
            }
            val history = History(files.store())
            val first = history.state.first { it.ready }
            assertEquals(7, first.daily.single().count)
            assertTrue(first.events.first().captureRemoved)
            assertEquals("kept", first.events.first().id)
            assertEquals(8, first.events.size)
            val reopened = files.store()
            val start = reopened.prepare()
            assertEquals(first.daily, reopened.page(start.through, usage = true, limit = 10))
            assertEquals(8, reopened.page(start.through, usage = false, limit = 10).size)
        }
    }
}
