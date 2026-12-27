package com.lunanet.app

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class DetailCaptureTest {
    private val row = HistoryEntry("one", 1L, protocol = "tcp", storedPayload = true)

    @Test fun reopeningDuringALoadSharesTheReadAndOnlyInspectsThePrefix() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var requests = 0
        val reads = mutableListOf<Int>()
        val detail = DetailCapture(this, row, "") {
            requests++
            started.complete(Unit)
            resume.await()
            CaptureParts(mapOf("sent" to 30_000), null) { _, index ->
                reads.add(index)
                ByteArray(STREAM_CHUNK_BYTES).also {
                    if (index == 0) "GET / HTTP/1.1\r\nHost: sample.example\r\n\r\n".encodeToByteArray().copyInto(it)
                }
            }
        }
        assertEquals(0, requests)
        val first = async { detail.protocol.get() }
        started.await()
        first.cancelAndJoin()
        val raw = async { detail.parts.get() }
        resume.complete(Unit)
        val report = requireNotNull(detail.protocol.get())
        assertTrue("HTTP Host" to "sample.example" in report.fields)
        val source = requireNotNull(raw.await())
        assertEquals("GET / HTTP/1.1", source.bytePage("sent", 0, "tcp", partial = true)?.preview?.startLine)
        assertSame(report, detail.protocol.get())
        assertEquals(1, requests)
        assertEquals(listOf(0, 1, 2, 3), reads)
    }

    @Test fun retryAfterAnUnavailableCaptureAndStopPendingWorkWhenTheVisitEnds() = runBlocking {
        val payload = CapturedBytes.preview("retry".encodeToByteArray(), byteArrayOf(), false)
        var available = false
        val detail = DetailCapture(this, row, "") {
            if (available) CaptureParts.inline(payload) else null
        }
        assertNull(detail.protocol.get())
        available = true
        assertEquals("Unrecognized protocol", detail.protocol.get()?.title)

        val visit = CoroutineScope(coroutineContext + Job())
        val started = CompletableDeferred<Unit>()
        val pending = DetailCapture(visit, row, "") {
            started.complete(Unit)
            awaitCancellation()
        }
        val open = async { pending.parts.get() }
        started.await()
        visit.cancel()
        open.join()
        assertTrue(open.isCancelled)
    }
}
