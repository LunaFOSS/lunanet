package com.lunanet.app

import android.app.Application
import java.time.ZoneOffset
import java.util.Base64
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class CaptureTest {
    private val now = 1_700_000_000_000L
    private val wire = Base64.getEncoder().encodeToString("Hello from request".encodeToByteArray())
    private fun samples() = JSONArray().put(doc("id" to "flow", "status" to "closed", "time" to now,
        "sentPreview" to wire, "receivedPreview" to "CQgH", "app" to "example.notes",
        "network" to "wifi", "ssid" to "Home", "up" to 18, "down" to 3))

    @Test fun capturesAreAutomaticAndDoNotEscapeToLogStringsOrTotals() {
        val row = samples().entries().single()
        assertTrue(row.hasPayload)
        assertFalse(row.toString().contains(wire))
        val book = HistoryBook()
        book.accept(sequenceOf(row), now, 1000, ZoneOffset.UTC)
        val state = book.snapshot()
        assertEquals(wire, state.events.single().payload?.sent)
        assertFalse(state.daily.single().hasPayload)
        assertFalse(state.daily.single().metadata().toString().contains(wire))
        assertFalse(state.options.persistent)
    }

    @Test fun dnsQuestionsNamesAnswersAndMessagesAreAllRecorded() {
        val data = samples()
        data.getJSONObject(0).apply {
            put("dns", true)
            put("visibility", "query")
            put("domain", "reader.example")
            put("dnsType", "A")
            put("dnsCode", "NOERROR")
            put("dnsAnswers", JSONArray(listOf("192.0.2.11")))
        }
        val book = HistoryBook()
        book.accept(data.entries(), now, 1000, ZoneOffset.UTC)
        val row = book.snapshot().events.single()
        assertEquals("reader.example", row.domain)
        assertEquals("NOERROR", row.dnsCode)
        assertEquals(listOf("192.0.2.11"), row.dnsAnswers)
        assertEquals("A", row.dnsType)
        assertTrue(row.hasPayload)
    }

    @Test fun captureSizePressureKeepsAllEventsAndOnlyTheNewestBytes() {
        val data = samples()
        val large = Base64.getEncoder().encodeToString(ByteArray(64 * 1024))
        data.getJSONObject(0).put("sentPreview", large).put("receivedPreview", large)
        val entry = data.entries().single()
        val book = HistoryBook()
        book.options = HistoryOptions(maxCaptureMiB = 1)
        book.accept((1..12).asSequence().map { entry.copy(id = it.toString()) }, now, 10, ZoneOffset.UTC)
        val state = book.snapshot()
        assertEquals(12, state.events.size)
        assertEquals("5", state.events.first { it.hasPayload }.id)
        assertTrue(state.events.take(4).all { it.captureRemoved })
        assertEquals(8, state.events.count { it.hasPayload })
        assertEquals(12, state.daily.single().count)
        book.deleteCompleted(setOf("9"))
        assertEquals(7 * 128 * 1024L, book.snapshot().storageBytes)
        book.reset()
        assertEquals(0L, book.snapshot().storageBytes)
    }

    @Test fun smallerSettingsDoNotRejectACompletedCaptureFromEarlier() {
        val data = samples()
        val large = Base64.getEncoder().encodeToString(ByteArray(64 * 1024))
        data.getJSONObject(0).put("sentPreview", large)
        val book = HistoryBook()
        book.options = HistoryOptions(captureKiB = 4)
        book.accept(data.entries(), now, 10, ZoneOffset.UTC)
        assertEquals(large, book.snapshot().events.single().payload?.sent)
    }

    @Test fun rejectsInvalidOrOverlongBase64() {
        assertNull(CapturedBytes.read(doc("sentPreview" to "??!!")))
        fun fake(n: Int) = doc("sentPreview" to Base64.getEncoder().encodeToString(ByteArray(n)))
        assertNotNull(CapturedBytes.read(fake(65536), MAX_INLINE_CAPTURE_KIB))
        assertNull(CapturedBytes.read(fake(65537), 64))
        assertNotNull(CapturedBytes.read(fake(524288), MAX_INLINE_CAPTURE_KIB))
        assertNull(CapturedBytes.read(fake(524289), MAX_INLINE_CAPTURE_KIB))
    }
}
