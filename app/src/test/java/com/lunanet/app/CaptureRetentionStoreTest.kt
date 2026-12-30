package com.lunanet.app

import android.app.Application
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class CaptureRetentionStoreTest {
    @get:Rule val files = HistoryFiles()
    private val options = HistoryOptions(persistent = true, days = 30, maxMiB = 287, captureDays = 3, maxCaptureMiB = 4096)
    private val page = ByteArray(STREAM_CHUNK_BYTES) { 4 }
    private val event = HistoryEntry("saved", 1, status = "closed", protocol = "tcp", up = page.size + 3L,
        details = doc("sentChunks" to 1, "packetsCaptured" to 2, "packetsSent" to 6).toString(),
        payload = CapturedBytes.read(doc("sentPreview" to "AQID", "pcap" to "CQgH")))

    @Test fun clearingBodiesAndChunksPreservesMetadataAndLeavesPendingAndOtherCapturesAlone() {
        val store = files.store()
        store.open()
        store.saveOptions(options)
        val packet = event.copy(id = "packet", details = "", payload = CapturedBytes.read(doc("pcap" to "CQgH")))
        val keep = event.copy(id = "keep", details = "")
        store.appendChunk(event.id, "sent", 0, page)
        store.appendChunk("temporary", "sent", 0, page)
        store.transaction {
            store.save(event)
            store.save(packet)
            store.save(keep)
            store.save(event.copy(id = "temporary"), temporary = true)
            store.save(HistoryEntry("total", 1, status = "total", up = 900))
        }
        val before = store.readRows(options)
        assertEquals(before.events.sumOf { it.captureSize }, before.completedCaptureBytes)
        assertEquals(before.events.sumOf { it.diskSize } + before.daily.single().diskSize, before.storageBytes)
        val kept = before.events.single { it.id == keep.id }
        val removed = before.events - kept
        assertTrue(removed.single { it.id == event.id }.captureSize > page.size)
        store.appendChunk("active", "sent", 0, page)
        val pending = store.pendingBytes
        store.transaction {
            for (row in removed) {
                val cleared = store.removeCapture(row)
                assertTrue(cleared.diskSize <= row.diskSize - row.captureSize)
                assertEquals(0L, cleared.captureSize)
                assertTrue(cleared.captureRemoved)
                assertFalse(cleared.hasPackets || cleared.hasPayload)
                assertEquals(cleared, store.removeCapture(cleared))
            }
        }
        assertEquals(pending, store.pendingBytes)
        assertArrayEquals(page, store.chunk(store.captureId(event.copy(id = "active")), "sent", 0))
        for (row in removed) {
            assertNull(store.loadPayload(row))
            assertNull(store.chunk(row.diskId, "sent", 0))
        }
        val after = store.readRows(options)
        assertEquals(before.daily, after.daily)
        assertEquals(kept.captureSize, after.completedCaptureBytes)
        assertEquals(keep.payload, store.loadPayload(kept))
        assertTrue(after.events.filter { it.id != keep.id }.all { it.captureRemoved })
        val saved = after.events.single { it.id == event.id }
        val details = Doc(saved.diagnostics)
        assertEquals(2, details.getInt("packetsCaptured"))
        assertEquals(6, details.getInt("packetsSent"))
        assertFalse(details.has("sentChunks"))
        assertEquals(event.up, saved.up)
        assertEquals(event.protocol, saved.protocol)
        store.close()
        SQLiteDatabase.openDatabase(files.database.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(1L, DatabaseUtils.queryNumEntries(it, "chunks"))
            assertEquals(1L, DatabaseUtils.queryNumEntries(it, "activity", "body IS NOT NULL"))
        }
        val reopened = files.store()
        val durable = reopened.open()
        assertEquals(options, durable.options)
        assertEquals(after.events.filterNot { it.sessionOnly }, durable.events)
        assertEquals(durable.events.sumOf { it.diskSize } + durable.daily.single().diskSize, durable.storageBytes)
        assertEquals(kept.captureSize, durable.captureBytes)
        reopened.close()
    }

    @Test fun failedCleanupRestoresChunkKeysWhenReloadingCommittedRows() {
        val store = files.store()
        store.open()
        store.saveOptions(options)
        store.appendChunk(event.id, "sent", 0, page)
        store.transaction { store.save(event) }
        val before = store.readRows(options)
        val row = before.events.single()
        assertThrows(IllegalStateException::class.java) {
            store.transaction {
                store.removeCapture(row)
                error("Abort batch")
            }
        }
        assertEquals(before, store.readRows(options))
        assertEquals(event.payload, store.loadPayload(row))
        assertArrayEquals(page, store.chunk(row.diskId, "sent", 0))
        store.close()
    }
}
