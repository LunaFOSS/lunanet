package com.lunanet.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.ZipInputStream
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
internal class InvestigationStoreTest {
    @get:Rule val activity = HistoryFiles()
    @get:Rule val archive = HistoryFiles()
    private val work = Investigation("office", "Sync failures", "Case notes")
    private val home = Investigation("home", "Private devices", "Other case")
    private val marker = "bookmark-private-payload".encodeToByteArray()
    private val page = ByteArray(STREAM_CHUNK_BYTES).also { marker.copyInto(it) }
    private val packet = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        .putInt(10).putInt(2000).putInt(20).putInt(20).put(0x45).array()

    private suspend fun example(history: History): HistoryEntry {
        history.beginSession()
        history.appendChunk("flow", "sent", 0, page)
        history.appendChunk("flow", "pcap", 0, packet)
        val event = doc("id" to "flow", "status" to "closed", "time" to System.currentTimeMillis(),
            "domain" to "sync.example", "app" to "test.reader", "up" to page.size + marker.size, "down" to marker.size,
            "hasPayload" to true, "hasPackets" to true,
            "sentPreview" to Base64.getEncoder().encodeToString(marker),
            "receivedPreview" to Base64.getEncoder().encodeToString(marker),
            "details" to doc("sentChunks" to 1, "pcapChunks" to 1, "packetsCaptured" to 1))
        history.drain(eventPage(event))
        return history.state.value.events.single()
    }

    @Test fun sessionCopySurvivesStopAndRestartWithOneCaptureAndScopedExport() = runBlocking {
        withTimeout(20_000) {
            val history = History(activity.store(), archive = archive::store)
            val live = example(history)
            assertTrue(live.sessionOnly)
            val library = history.investigations
            assertNull(library.saveCase(work))
            assertNull(library.saveCase(home))
            assertNull(library.save(live, "Check tomorrow", listOf("work", "Work"), setOf(work.id)))
            val once = library.library.value
            assertNull(library.saveAll(listOf(live), setOf(home.id)))
            assertTrue(library.library.value.bytes - once.bytes < 100)
            history.endSession()
            assertTrue(history.state.value.events.isEmpty())
            val reopened = Investigations(history, archive::store)
            val restored = reopened.library.first { it.ready || it.error.isNotEmpty() }
            assertEquals("", restored.error)
            assertEquals(library.library.value.bytes, restored.bytes)
            val mark = restored.bookmarks.values.single()
            assertEquals(setOf(work.id, home.id), mark.caseIds)
            assertEquals(listOf("work"), mark.tags)
            assertEquals("Check tomorrow", mark.note)
            val raw = archive.database.readBytes().decodeToString()
            for (secret in listOf(marker.decodeToString(), mark.entry.domain, work.name, mark.note)) {
                assertFalse(raw.contains(secret))
            }
            val buffer = ByteArrayOutputStream()
            writeInvestigation(buffer, listOf(mark), listOf(work), reopened)
            val data = mutableMapOf<String, ByteArray>()
            ZipInputStream(buffer.toByteArray().inputStream()).use { zip ->
                while (true) {
                    val item = zip.nextEntry ?: break
                    data[item.name] = zip.readBytes()
                }
            }
            val index = Doc(data.getValue("bookmarks.json").decodeToString())
            assertEquals(work.name, index.rows("investigations").single().name)
            assertEquals(listOf(work.id), index.rows("bookmarks").single().values("caseIds"))
            assertEquals(mark.note, index.rows("bookmarks").single().text("note"))
            assertArrayEquals(page + marker, data["1/sent.bin"])
            assertArrayEquals(marker, data["1/received.bin"])
            assertArrayEquals(packet, data["1/packets.pcap"])
            val capture = requireNotNull(reopened.captureParts(mark.entry))
            assertNull(reopened.deleteCase(home.id))
            assertArrayEquals(page, capture.read("sent", 0))
            assertNull(reopened.remove(mark.entry.id))
            assertNull(capture.read("sent", 0))
            assertNull(reopened.loadPayload(mark.entry.id))
            assertTrue(reopened.library.value.bytes in 1..1024)
            assertNull(reopened.clear())
            assertEquals(0L, reopened.library.value.bytes)
            assertTrue(Investigations(history, archive::store).library.first { it.ready }.bookmarks.isEmpty())
        }
    }

    @Test fun membershipEditsKeepExistingSnapshotsAndOtherInvestigations() = runBlocking {
        withTimeout(20_000) {
            val history = History(activity.store(), archive = archive::store)
            val library = history.investigations
            val live = example(history)
            val other = HistoryEntry("other", live.time, domain = "another.example")
            assertNull(library.saveCase(work))
            assertNull(library.saveCase(home))
            assertNull(library.save(live, "Saved", listOf("test"), setOf(work.id, home.id)))
            assertNull(library.save(other, "Later", emptyList(), setOf(home.id)))
            history.endSession()
            val saved = library.library.value.bookmarks.getValue(live.id)
            val parts = requireNotNull(library.captureParts(saved.entry))
            assertNull(library.updateMembership(work.id, add = setOf(other.id), remove = setOf(live.id)))
            assertEquals(saved.copy(caseIds = setOf(home.id)), library.library.value.bookmarks[live.id])
            assertArrayEquals(page, parts.read("sent", 0))
            assertNotNull(library.updateMembership("missing", add = setOf(live.id), remove = emptySet()))
            val restored = Investigations(history, archive::store).library.first { it.ready }
            assertEquals(setOf(home.id), restored.bookmarks.getValue(live.id).caseIds)
            assertEquals(setOf(work.id, home.id), restored.bookmarks.getValue(other.id).caseIds)
        }
    }

    @Test fun activeBookmarkKeepsTheOriginalReadingAndAgesOutOfRecentActivity() = runBlocking {
        withTimeout(20_000) {
            val history = History(activity.store(), archive = archive::store)
            val now = System.currentTimeMillis()
            val flow = HistoryEntry("open", now - 3_600_000, duration = 3_600_000, down = 512)
            val library = history.investigations
            assertNull(library.save(flow, "During transfer", emptyList(), emptySet()))
            assertNull(library.saveAll(listOf(flow.copy(status = "closed", down = 1024)), emptySet()))
            val snapshot = library.state.value.events.single()
            assertEquals("Active when saved", snapshot.statusLabel)
            assertEquals(512L, snapshot.down)
            val recent = HistoryQuery(period = HistoryPeriod.RECENT)
            val zone = java.time.ZoneOffset.UTC
            assertEquals(listOf(snapshot), recent.run(listOf(snapshot), now, zone)?.matching)
            assertEquals(listOf(flow), recent.run(listOf(snapshot, flow), now + 600_000, zone)?.matching)
        }
    }

    @Test fun bookmarksRejectMissingStreamButAllowPacketOnlyRecords() = runBlocking {
        withTimeout(20_000) {
            val library = History(activity.store(), archive = archive::store).investigations
            val trace = CapturedBytes.read(doc("pcap" to Base64.getEncoder().encodeToString(packet)))
            val event = HistoryEntry("flow", 1L, status = "closed", payload = requireNotNull(trace))
            assertNotNull(library.save(event.copy(storedPayload = true), "", emptyList(), emptySet()))
            assertTrue(library.library.value.bookmarks.isEmpty())

            assertNull(library.save(event, "", emptyList(), emptySet()))
            val saved = library.state.value.events.single()
            assertArrayEquals(packet, library.captureParts(saved)?.read("pcap", 0))
        }
    }

    @Test fun missingCaptureRollsBackBulkCopyAndAllowsRetryBeforeAutomaticCleanup() = runBlocking {
        withTimeout(20_000) {
            val history = History(activity.store(), archive = archive::store)
            history.configure { it.copy(persistent = true) }
            history.state.first { it.options.persistent }
            val live = example(history)
            val library = history.investigations
            val missing = live.copy(id = "removed")
            assertNotNull(library.saveAll(listOf(live, missing), emptySet()))
            assertTrue(library.library.value.bookmarks.isEmpty())
            assertEquals(0L, library.library.value.bytes)
            assertNull(library.save(live, "", emptyList(), emptySet()))
            history.configure { it.copy(maxEvents = 1) }
            history.state.first { it.options.maxEvents == 1 }
            history.drain(eventPage(doc("id" to "next", "time" to System.currentTimeMillis(), "status" to "closed")))
            assertNull(history.captureParts(live))
            val saved = library.state.value.events.single()
            assertArrayEquals(page, library.captureParts(saved)?.read("sent", 0))
            assertNull(library.clear())
            assertEquals("next", history.state.value.events.single().id)
        }
    }
}
