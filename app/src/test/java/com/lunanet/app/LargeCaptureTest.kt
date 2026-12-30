package com.lunanet.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class LargeCaptureTest {
    @get:Rule val files = HistoryFiles()
    private val now = System.currentTimeMillis()
    private fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    @Test fun encryptedPagesSurviveRestartAndStreamToExportWithoutThePreviewLimit() = runBlocking {
        withTimeout(20_000) {
            val store = files.store()
            val history = History(store)
            history.beginSession()
            history.configure { it.copy(persistent = true, captureKiB = UNLIMITED_CAPTURE) }
            history.state.first { it.options.persistent }
            val marker = "private-capture-marker"
            val count = 20
            val upload = ByteArrayOutputStream()
            for (i in 0 until count) {
                val bytes = ByteArray(STREAM_CHUNK_BYTES) { (it + i).toByte() }
                marker.encodeToByteArray().copyInto(bytes)
                history.appendChunk("flow", "sent", i, bytes)
                upload.write(bytes)
            }
            val reply = ByteArray(STREAM_CHUNK_BYTES) { 31 }
            history.appendChunk("flow", "received", 0, reply)
            assertTrue(store.pendingBytes > upload.size())
            val tail = byteArrayOf(-1, 0, 42)
            upload.write(tail)
            val row = doc("id" to "flow", "time" to System.currentTimeMillis(), "status" to "closed",
                "up" to upload.size(), "down" to reply.size + 3, "hasPayload" to true,
                "sentPreview" to encoded(tail), "receivedPreview" to encoded(tail),
                "details" to doc("limitKiB" to UNLIMITED_CAPTURE, "sentChunks" to count, "receivedChunks" to 1))
            history.drain(eventPage(row))
            val before = history.state.first { it.events.isNotEmpty() }
            assertEquals(0L, store.pendingBytes)
            assertTrue(before.events.single().diskSize > upload.size() + reply.size)
            history.endSession()
            store.close()
            assertFalse(files.database.readBytes().decodeToString().contains(marker))
            val reopened = files.store()
            val restored = History(reopened)
            val after = restored.state.first { it.ready }
            assertEquals(before.storageBytes, after.storageBytes)
            assertEquals(UNLIMITED_CAPTURE, after.options.captureKiB)
            val record = after.events.single()
            val capture = requireNotNull(restored.captureParts(record))
            assertEquals(upload.size().toLong(), capture.streamSize("sent"))
            assertEquals(count + 1, capture.count("sent"))
            val bin = ByteArrayOutputStream()
            capture.writeStream("sent", bin)
            assertArrayEquals(upload.toByteArray(), bin.toByteArray())
            bin.reset()
            capture.writeStream("received", bin)
            assertArrayEquals(reply + tail, bin.toByteArray())
            val prefix = requireNotNull(restored.loadPayload(record.id))
            assertTrue(prefix.inspectionClipped)
            assertArrayEquals(upload.toByteArray().copyOf(HTTP_PREVIEW_BYTES), Base64.getDecoder().decode(prefix.sent))
            restored.delete(setOf(record.id))
            restored.state.first { it.events.isEmpty() }
            assertNull(reopened.chunk(record.diskId, "sent", 0))
            assertNull(capture.read("sent", 0))
            reopened.close()
        }
    }

    @Test fun rejectsGapsAndDropsAbandonedAndOversizedCapturesWithoutLosingHistory() {
        val store = files.store()
        store.open()
        val options = HistoryOptions(true, 1024, maxCaptureMiB = 1)
        store.saveOptions(options)
        val page = ByteArray(STREAM_CHUNK_BYTES)
        val entry = HistoryEntry("first", now, status = "closed")
        store.appendChunk(entry.id, "received", 0, page)
        assertThrows(IllegalArgumentException::class.java) { store.appendChunk(entry.id, "received", 2, page) }
        assertThrows(IllegalArgumentException::class.java) { store.appendChunk(entry.id, "received", 0, page) }
        val unused = store.captureId(entry)
        assertArrayEquals(page, store.chunk(unused, "received", 0))
        store.close()
        val restarted = files.store()
        val book = HistoryBook(restarted.open(), restarted)
        assertNull(restarted.chunk(unused, "received", 0))
        val older = entry.copy(id = "older", time = now - 500,
            payload = CapturedBytes.read(doc("receivedPreview" to "AQID")))
        restarted.transaction { book.accept(sequenceOf(older), now, 0, ZoneOffset.UTC) }
        val retainedBytes = book.snapshot().completedCaptureBytes
        assertTrue(retainedBytes > 0L)
        repeat(8) { restarted.appendChunk(entry.id, "received", it, page) }
        val allocated = restarted.captureId(entry)
        val large = entry.copy(down = 8L * page.size, storedPayload = true,
            details = doc("receivedChunks" to 8).toString())
        restarted.transaction { book.accept(sequenceOf(large), now, 0, ZoneOffset.UTC) }
        val state = book.snapshot()
        assertEquals(listOf(older.id, entry.id), state.events.map { it.id })
        assertEquals("AQID", restarted.loadPayload(state.events.first())?.received)
        assertEquals(retainedBytes, state.completedCaptureBytes)
        val trimmed = state.events.last()
        assertTrue(trimmed.captureRemoved)
        assertFalse(trimmed.hasPayload)
        assertEquals(large.down, trimmed.down)
        assertNull(restarted.chunk(allocated, "received", 7))
        restarted.close()
    }

    @Test fun temporarySessionDiscardsTheWholeCapture() {
        val store = files.store()
        val book = HistoryBook(store.open(), store)
        store.appendChunk("temporary", "pcap", 0, ByteArray(PACKET_CHUNK_BYTES))
        assertTrue(book.snapshot().storageBytes > PACKET_CHUNK_BYTES)
        book.reset()
        assertEquals(0L, book.snapshot().storageBytes)
        assertFalse(files.database.exists())
    }

    @Test fun completionOrderSurvivesRestartAndAPresetChange() {
        val store = files.store()
        store.open()
        val options = HistoryOptions(persistent = true, captureKiB = UNLIMITED_CAPTURE)
        store.saveOptions(options)
        store.appendChunk("long", "received", 0, ByteArray(STREAM_CHUNK_BYTES))
        val older = HistoryEntry("short", now - 500, status = "closed")
        val longer = HistoryEntry("long", now - 1000, duration = 1000, status = "closed",
            down = STREAM_CHUNK_BYTES + 1L, details = doc("limitKiB" to -1, "receivedChunks" to 1).toString(),
            payload = CapturedBytes.read(doc("receivedPreview" to "AA==")))
        store.saveOptions(options.copy(captureKiB = 4, maxEvents = 1))
        store.transaction { store.save(older); store.save(longer) }
        store.close()
        val restored = files.store()
        val book = HistoryBook(restored.open(), restored)
        restored.transaction { book.trim(now, ZoneOffset.UTC) }
        val event = book.snapshot().events.single()
        assertEquals("long", event.id)
        assertEquals(4, book.options.captureKiB)
        assertEquals("No limit", captureLabel(Doc(event.diagnostics).getInt("limitKiB")))
        assertEquals(STREAM_CHUNK_BYTES, restored.chunk(event.diskId, "received", 0)?.size)
        restored.close()
    }

    @Test fun readableHttpCanCrossChunksAndOnlyTheParserPreviewIsClipped() = runBlocking {
        val partCount = HTTP_PREVIEW_BYTES / STREAM_CHUNK_BYTES + 1
        val request = "POST /notes HTTP/1.1\r\nHost: notes.example\r\nContent-Length: 3000000\r\n\r\n"
        val parts = CaptureParts(mapOf("sent" to partCount), null) { _, i ->
            ByteArray(STREAM_CHUNK_BYTES) { 65 }.also { if (i == 0) request.encodeToByteArray().copyInto(it) }
        }
        val preview = requireNotNull(parts.inspection(HTTP_PREVIEW_BYTES))
        val log = readHttp(HistoryEntry("large", now, up = parts.streamSize("sent")), preview)
        assertEquals(HTTP_PREVIEW_BYTES - request.length, log.exchanges.single().request.body.size)
        assertTrue(log.notes.any { it.contains("HTTP preview") })
        assertFalse(log.notes.any { it.contains("Capture limit reached") })
        assertEquals(STREAM_CHUNK_BYTES, parts.read("sent", partCount - 1)?.size)
    }
}
