package com.lunanet.app

import android.app.Application
import android.database.sqlite.SQLiteException
import java.time.ZoneOffset
import java.util.Base64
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
internal class HistoryCodecTest {
    @get:Rule val files = HistoryFiles()
    private val now = System.currentTimeMillis()
    private val wire = Base64.getEncoder().encodeToString("personal request body".encodeToByteArray())
    private val sample = HistoryEntry("first", now, status = "closed", app = "app.browser", background = false,
        details = doc("profile" to "Hidden route", "uid" to 10234, "dnsResolver" to "10.0.0.6",
            "dnsFlags" to JSONArray(listOf("RD", "RA"))).toString(),
        ssid = "Office", domain = "secret.example", ip = "192.0.2.1", visibility = "query",
        dns = true, dnsType = "A", dnsCode = "NOERROR", dnsResult = "NOERROR", dnsAnswers = listOf("192.0.2.3"), up = 21, down = 3,
        payload = CapturedBytes.read(doc("sentPreview" to wire, "receivedPreview" to "CQgH")))

    @Test fun diagnosticsRemainSearchableAndExportableAcrossPollsAndCaptureCleanup() {
        val book = HistoryBook()
        fun details(i: Int) = doc("profile" to "Café $i 🌙", "sentChunks" to 1,
            "matches" to JSONArray(listOf("rule-$i", "備份")), "note" to "x".repeat(i % 180)).toString()
        fun finish(range: IntRange) = book.accept(range.asSequence().map {
            sample.copy(id = "event$it", details = details(it))
        }, now, 1, ZoneOffset.UTC)
        finish(1..12)
        val early = book.snapshot().events
        finish(13..402)
        val report = book.snapshot().events
        book.applyBatch(report.filterIndexed { i, _ -> i % 2 == 0 }, capturesOnly = true)
        val cleaned = book.snapshot().events
        for ((index, row) in report.withIndex()) {
            assertEquals(details(index + 1), row.diagnostics)
            assertEquals("Café ${index + 1} 🌙", cleaned[index].metadata().getJSONObject("details").text("profile"))
            assertEquals(index % 2 != 0, cleaned[index].detailFields()!!.has("sentChunks"))
        }
        assertEquals(details(1), early.first().diagnostics)
        assertEquals(listOf("event227"), cleaned.filter { it.containsTerm("café 227 🌙") }.map { it.id })
    }

    @Test fun encryptedRowsAndPayloadsRoundTripAcrossSessionsWithoutSeparateLimits() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        book.options = HistoryOptions(persistent = true)
        db.saveOptions(book.options)
        db.transaction {
            book.accept((1..280).asSequence().map { sample.copy(id = it.toString()) }, now, 1000, ZoneOffset.UTC)
        }
        book.reset()
        assertEquals(280, book.snapshot().events.size)
        assertTrue(book.snapshot().events.all { it.hasPayload && it.payload == null })
        db.close()
        val bytes = files.database.readBytes().decodeToString()
        for (text in listOf("personal request body", wire, "secret.example", "192.0.2.3", "app.browser", "Hidden route", "10.0.0.6")) {
            assertFalse(bytes.contains(text))
            assertFalse(files.settings!!.contains(text))
        }
        val restored = files.store()
        val snapshot = restored.open()
        assertEquals(book.snapshot(), snapshot)
        assertTrue(snapshot.events.all { restored.loadPayload(it) == sample.payload })
        val second = HistoryBook(snapshot, restored)
        restored.transaction {
            second.accept(sequenceOf(sample.copy(id = "extra")), now, 2000, ZoneOffset.UTC)
        }
        second.deleteCompleted(setOf("1"))
        assertNull(restored.loadPayload(snapshot.events.first()))
        assertEquals(281, second.snapshot().daily.single().count)
        restored.close()
        val third = files.store()
        assertEquals(280, third.open().events.size)
        third.close()
    }

    @Test fun openingEvidenceSurvivesAPackageUpdateCaptureCleanupAndEncryptedHistory() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        book.options = HistoryOptions(persistent = true)
        db.saveOptions(book.options)
        val running = sample.copy(status = "active", screenOn = false)
        val page = JSONArray().put(running.metadata()).put(sample.copy(id = "other").metadata())
        var calls = 0
        val release = InstalledRelease("private.version", 4_300_000_000L, now - 2000, now - 1000)
        val versions = book.newReleases(page, 0) {
            calls++
            release
        }.versions
        assertEquals(1, calls)
        db.transaction { book.accept(page.entries(), now, 1000, ZoneOffset.UTC, releases = versions) }
        val active = book.find(sample.id)!!
        assertEquals(false, active.screenOn)
        assertEquals(release.build, active.appBuild)
        assertEquals(release.updated, active.appUpdated)
        assertTrue(book.newReleases(page, 0) { error("resampled a known event") }.versions.isEmpty())
        db.transaction {
            val replacement = release.copy(version = "different", build = 3, updated = now + 1)
            book.accept(sequenceOf(sample.copy(screenOn = true)), now + 10, 2000, ZoneOffset.UTC,
                releases = mapOf(sample.app to replacement))
            book.applyBatch(listOf(book.find(sample.id)!!), capturesOnly = true)
        }
        db.close()
        val raw = files.database.readBytes().decodeToString()
        assertFalse(raw.contains(release.version))
        assertFalse(raw.contains(active.recordingSegment))
        val restored = files.store()
        val state = restored.open()
        val saved = state.events.single { it.id == sample.id }
        val exported = saved.metadata().historyEntry()!!
        for (row in listOf(saved, exported)) {
            assertEquals(release.version, row.appVersion)
            assertEquals(release.build, row.appBuild)
            assertEquals(release.updated, row.appUpdated)
            assertEquals(false, row.screenOn)
            assertEquals(active.recordingSegment, row.recordingSegment)
            assertEquals(active.recordingIndex, row.recordingIndex)
            assertTrue(row.captureRemoved)
        }
        assertNull(state.daily.single().appBuild)
        assertNull(state.daily.single().screenOn)
        restored.close()
    }

    @Test fun oldOrAmbiguousRowsNeverBorrowTheCurrentVersionOrScreenState() {
        val release = InstalledRelease("new", 4, now, now)
        val before = sample.copy(time = now - 1)
        val original = before.metadata().historyEntry()!!
        assertNull(original.screenOn)
        assertNull(original.appBuild)
        assertTrue(original.recordingSegment.isEmpty())
        val book = HistoryBook()
        book.accept(sequenceOf(before, sample.copy(id = "fresh"), sample.copy(id = "unknown", app = "")),
            now, 1000, ZoneOffset.UTC, releases = mapOf(sample.app to release))
        assertNull(book.find("unknown")!!.appBuild)
        assertNull(book.find(before.id)!!.appBuild)
        assertEquals(4L, book.find("fresh")!!.appBuild)
        assertNull(book.find("fresh")!!.appUpdated)
    }

    @Test fun releaseLookupPagesDoNotOmitAppsOrLoseOpenFlows() {
        val book = HistoryBook()
        val events = JSONArray()
        for (i in 1..300) {
            events.put(doc("id" to "$i", "status" to "active", "app" to "example.app$i", "time" to now))
        }
        var start = 0
        while (start < events.length()) {
            val page = book.newReleases(events, start) { InstalledRelease(it, 1, now, now) }
            assertTrue(page.end > start && page.versions.size <= 256)
            book.accept(events.entries(start, page.end), now, 1000, ZoneOffset.UTC,
                moreEvents = page.end < events.length(), releases = page.versions)
            start = page.end
        }
        assertEquals(300, book.totals.active)
        assertTrue(book.snapshot().events.all { it.app == it.appVersion })
    }

    @Test fun largestPacketAndStreamCaptureRoundTripsBeyondACursorWindow() {
        fun bytes(n: Int) = Base64.getEncoder().encodeToString(ByteArray(n) { (it % 233).toByte() })
        val limit = MAX_INLINE_CAPTURE_KIB * 1024
        val body = bytes(limit)
        val trace = bytes(limit * 2 + 24)
        val rows = JSONArray().put(doc("id" to "flow", "time" to now, "status" to "closed",
            "domain" to "visible.example", "visibility" to "tls", "applicationProtocol" to "TLS",
            "protocol" to "tcp", "sentPreview" to body, "receivedPreview" to body, "pcap" to trace))
            .put(doc("id" to "deny", "time" to now, "status" to "blocked", "pcap" to "CQgH"))
        val db = files.store()
        db.open()
        db.saveOptions(HistoryOptions(persistent = true))
        db.transaction { rows.entries().forEach(db::save) }
        db.close()
        val reopened = files.store()
        val entries = reopened.open().events
        val first = entries.first()
        assertTrue(first.observed && !first.inferred)
        assertTrue(first.hasPayload && first.hasPackets)
        assertNull(first.payload)
        assertEquals("TLS", first.applicationProtocol)
        assertEquals("TLS server name", first.nameSource)
        assertEquals(first, HistoryQuery(search = "tls", filters = setOf(HistoryFilter.OBSERVED, HistoryFilter.PACKETS))
            .run(entries, now, ZoneOffset.UTC)!!.matching.single())
        val data = requireNotNull(reopened.loadPayload(first))
        assertTrue(trace == data.pcap && body == data.sent && body == data.received)
        val blocked = entries.last()
        assertTrue(blocked.hasPackets && !blocked.hasPayload)
        assertEquals("CQgH", reopened.loadPayload(blocked)?.pcap)
        reopened.transaction { entries.forEach(reopened::delete) }
        assertNull(reopened.loadPayload(first))
        reopened.close()
    }

    @Test fun failureDetailsSurviveRestartAndRemainSearchableSeparateFromPolicy() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        book.options = HistoryOptions(persistent = true)
        db.saveOptions(book.options)
        val message = "The connection timed out. Luna Net didn’t have the Nearby devices permission for local network access."
        val input = JSONArray().put(doc("id" to "local", "time" to now, "ip" to "192.168.1.40",
            "status" to "failed", "reason" to "Default", "route" to "direct", "failure" to message))
            .put(doc("id" to "blocked", "time" to now, "ip" to "192.168.1.41", "status" to "blocked",
                "reason" to "Rule", "rule" to "No cameras"))
        db.transaction { book.accept(input.entries(), now, 0, ZoneOffset.UTC) }
        db.close()
        assertFalse(files.database.readBytes().decodeToString().contains("Nearby devices"))
        val restored = files.store()
        val rows = restored.open().events
        val local = requireNotNull(HistoryQuery(search = "nearby devices").run(rows, now, ZoneOffset.UTC)).matching.single()
        assertEquals("Default", local.reason)
        assertEquals(message, local.outcomeExplanation())
        val denied = rows.single { it.id == "blocked" }
        assertEquals("", denied.failure)
        assertEquals("Blocked by the rule “No cameras”.", denied.outcomeExplanation())
        restored.close()
    }

    @Test fun protectionAndProfileBlocksKeepDistinctExplanationsInHistory() {
        val info = doc("requestedRoute" to "block")
        val blocked = HistoryEntry("blocked", now, route = "block", status = "blocked",
            reason = "Default", details = info.toString())
        fun explain(row: HistoryEntry): String {
            val saved = requireNotNull(row.metadata().historyEntry())
            return saved.outcomeExplanation(Doc(saved.diagnostics))
        }
        for ((protection, text) in listOf(ServiceProtection.STARTUP to "startup",
            ServiceProtection.RECOVERY to "restoring the VPN", ServiceProtection.ERROR to "service error")) {
            val reason = protection.policy().text("protection")
            val flow = blocked.copy(reason = reason)
            assertTrue(explain(flow).contains(text))
            assertEquals(explain(flow), explain(flow.copy(dns = true)))
        }
        assertEquals("Luna Net blocked all traffic while your profile was unavailable.", explain(blocked))
        val profile = blocked.copy(details = info.change("profile" to "Work").toString())
        assertEquals("Your profile blocks this traffic by default.", explain(profile))
        assertEquals(explain(profile), explain(blocked.copy(network = "offline")))
        assertEquals("Your profile blocks this DNS lookup by default.", explain(profile.copy(dns = true)))
    }

    @Test fun temporarySessionHasNoPersistedKeyAndStopsWithNoData() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        db.saveOptions(book.options)
        db.transaction { book.accept(sequenceOf(sample), now, 0, ZoneOffset.UTC) }
        assertTrue(files.database.exists())
        assertFalse(Doc(files.settings!!).has("key"))
        assertEquals(sample.payload, db.loadPayload(book.snapshot().events.single()))
        book.reset()
        assertFalse(files.database.exists())
        assertTrue(book.snapshot().events.isEmpty())
        assertTrue(book.snapshot().daily.isEmpty())
    }

    @Test fun killedTemporarySessionClearsLeftoverCiphertextAtNextOpen() {
        val db = files.store()
        db.open()
        db.transaction { db.save(sample) }
        db.close()
        assertTrue(files.database.exists())
        assertTrue(files.store().open().events.isEmpty())
        assertFalse(files.database.exists())
    }

    @Test fun missingSettingsCannotTurnAnUnreadableDatabaseIntoAnEmptyHistory() {
        val damaged = ByteArray(4096) { 42 }
        files.database.writeBytes(damaged)
        assertThrows(SQLiteException::class.java) { files.store().open() }
        assertArrayEquals(damaged, files.database.readBytes())
        assertNull(files.settings)
    }

    @Test fun incompleteOrUnsupportedSettingsNeverDiscardSavedActivity() {
        val db = files.store()
        db.open()
        db.saveOptions(HistoryOptions(persistent = true))
        db.transaction { db.save(sample) }
        db.close()

        val original = requireNotNull(files.settings)
        val database = files.database.readBytes()
        val unsupported = listOf(
            Doc(original).put("version", 4_294_967_296L + Doc(original).getInt("version")),
            Doc(original).apply { remove("captureDays") },
            Doc(original).apply { remove("maxCaptureMiB") },
            Doc(original).put("maxEvents", 4_294_967_296L),
            Doc(original).put("persistent", "false"),
            Doc(original).apply { remove("key") },
            Doc(original).put("persistent", false).apply { remove("key") },
            null,
        )
        for (document in unsupported) {
            files.settings = document?.toString()
            assertThrows(UnsupportedHistoryVersion::class.java) { files.store().open() }
            assertEquals(document?.toString(), files.settings)
            assertArrayEquals(database, files.database.readBytes())
        }

        files.settings = original
        val restored = files.store()
        assertEquals(sample.payload, restored.loadPayload(restored.open().events.single()))
        restored.close()
    }

    @Test fun pausingPreservesSavedRowsWhileNewActivityNeverBecomesDurableRetroactively() = runBlocking {
        withTimeout(10_000) {
            val db = files.store()
            val history = History(db)
            suspend fun saving(on: Boolean) {
                history.configure { it.copy(persistent = on) }
                history.state.first { it.options.persistent == on }
            }
            suspend fun event(id: String) {
                history.drain(eventPage(sample.copy(id = id, time = System.currentTimeMillis())
                    .metadata().put("sentPreview", wire)))
                history.state.first { state -> state.events.any { it.id == id } }
                assertEquals(wire, history.loadPayload(id)?.sent)
            }
            history.beginSession()
            event("initially-off")
            saving(true)
            event("before")
            saving(false)
            event("paused")
            assertEquals(wire, history.loadPayload("before")?.sent)
            saving(true)
            event("after")
            assertEquals(4, history.state.value.daily.sumOf { it.count })
            assertEquals(4, history.state.value.events.size)
            history.endSession()
            assertEquals(listOf("before", "after"), history.state.value.events.map { it.id })
            assertEquals(2, history.state.value.daily.single().count)
            assertNull(history.loadPayload("paused"))
            saving(false)
            assertEquals(wire, history.loadPayload("before")?.sent)
            db.close()
            val reopened = files.store()
            val rows = reopened.open()
            assertFalse(rows.options.persistent)
            assertEquals(listOf("before", "after"), rows.events.map { it.id })
            assertEquals(2, rows.daily.single().count)
            assertTrue(rows.events.all { reopened.loadPayload(it)?.sent == wire })
            reopened.close()
        }
    }

    @Test fun pausedDataAndUnfinishedFlowsAreDiscardedAfterProcessDeathEvenIfSavingResumed() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        fun saving(on: Boolean) {
            book.options = book.options.copy(persistent = on)
            db.saveOptions(book.options)
        }
        fun accept(vararg entries: HistoryEntry) = db.transaction {
            book.accept(entries.asSequence(), now, 1, ZoneOffset.UTC)
        }
        saving(true)
        val bytes = ByteArray(STREAM_CHUNK_BYTES) { it.toByte() }
        db.appendChunk("first", "sent", 0, bytes)
        val long = sample.copy(id = "long", status = "active", up = 8, down = 0)
        db.appendChunk(long.id, "sent", 0, bytes)
        accept(sample, long)
        val saved = book.snapshot()
        saving(false)
        db.appendChunk(long.id, "sent", 1, bytes)
        db.appendChunk("paused", "sent", 0, bytes)
        accept(sample.copy(id = "paused"), long.copy(up = 42))
        saving(true)
        db.appendChunk(long.id, "sent", 2, bytes)
        // The native queue can report a paused event for the first time after resume.
        accept(long.copy(status = "closed", up = 75), sample.copy(id = "delayed", time = now - 1000))
        val live = book.snapshot()
        assertEquals(4, live.events.size)
        assertEquals(75 + sample.up * 3, live.daily.sumOf { it.up })
        val span = live.events.single { it.id == "long" }
        repeat(3) { assertArrayEquals(bytes, db.chunk(span.diskId, "sent", it)) }
        db.close()

        val reopened = files.store()
        val rows = reopened.open()
        assertEquals(saved.events.filter { it.status != "active" }, rows.events)
        assertEquals(saved.daily, rows.daily)
        assertTrue(rows.options.persistent)
        assertArrayEquals(bytes, reopened.chunk(rows.events.single().diskId, "sent", 0))
        assertNull(reopened.chunk(span.diskId, "sent", 0))
        assertNull(reopened.loadPayload(span))
        reopened.close()
    }

    @Test fun pausedHistoryDoesNotEvictSavedRowsAndCanStillBeDeleted() {
        val db = files.store()
        val book = HistoryBook(db.open(), db)
        book.options = HistoryOptions(persistent = true, maxEvents = 1)
        db.saveOptions(book.options)
        db.transaction { book.accept(sequenceOf(sample), now, 1, ZoneOffset.UTC) }
        book.options = book.options.copy(persistent = false)
        db.saveOptions(book.options)
        db.transaction { book.accept(sequenceOf(sample.copy(id = "paused")), now, 2, ZoneOffset.UTC) }
        assertEquals(sample.id, book.snapshot().events.single().id)
        book.deleteCompleted(null)
        assertEquals(0L, book.snapshot().storageBytes)
        db.close()
        val reopened = files.store()
        val rows = reopened.open()
        assertFalse(rows.options.persistent)
        assertTrue(rows.events.isEmpty() && rows.daily.isEmpty())
        reopened.close()
    }

    @Test fun savedActivityStillExpiresAfterPausingAndRestarting() {
        val db = files.store()
        db.open()
        val options = HistoryOptions(persistent = true, days = 1)
        db.saveOptions(options)
        db.transaction { db.save(sample.copy(time = now - 3 * 86400000L)) }
        db.saveOptions(options.copy(persistent = false))
        db.close()
        val reopened = files.store()
        val book = HistoryBook(reopened.open(), reopened)
        assertFalse(book.options.persistent)
        assertEquals(wire, reopened.loadPayload(book.snapshot().events.single())?.sent)
        reopened.transaction { book.trim(now, ZoneOffset.UTC) }
        assertTrue(book.snapshot().events.isEmpty())
        reopened.close()
    }
}
