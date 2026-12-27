package com.lunanet.app

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CaptureSearchTest {
    private val row = HistoryEntry("one", 1L, storedPayload = true)

    private fun inline(sent: String = "", received: String = "") = CaptureParts.inline(
        CapturedBytes.preview(sent.encodeToByteArray(), received.encodeToByteArray(), false))

    @Test fun everyModeFindsTheSameUtf8BytesAcrossPagesAndOpensThemTogether() = runBlocking {
        val marker = "🍋43".encodeToByteArray()
        val block = ByteArray(STREAM_CHUNK_BYTES) { ' '.code.toByte() }
        val offset = block.size - 2
        marker.copyInto(block, offset, 0, 2)
        val tail = CapturedBytes.preview(byteArrayOf(), marker.copyOfRange(2, marker.size), false)
        val source = CaptureParts(mapOf("received" to 1), tail) { _, _ -> block }
        val expected = CaptureHit(0, "received", offset.toLong(), marker.size)
        for ((mode, query) in listOf(CaptureSearchMode.TEXT to "🍋43", CaptureSearchMode.HEX to "F0 9F8D 8B 34 33",
            CaptureSearchMode.REGEX to """🍋\d+$""")) {
            val page = searchCaptures(listOf(row), mode, query) { source }
            assertEquals(listOf(expected), page.hits)
            assertNull(page.next)
        }
        val context = requireNotNull(source.matchBytes(expected))
        assertEquals(expected.offset, context.base + context.range.first)
        assertArrayEquals(marker, context.bytes.sliceArray(context.range))
    }

    @Test fun recordsDirectionsAndMissingPagesStaySeparate() = runBlocking {
        val missing = CaptureParts(mapOf("sent" to 1), CapturedBytes.preview(
            byteArrayOf(), "AB".encodeToByteArray(), false)) { _, _ -> null }
        val entries = listOf(row.copy(up = 20L), row.copy(id = "two"), row.copy(id = "three"))
        val result = searchCaptures(entries, CaptureSearchMode.TEXT, "AB") {
            when (it.id) {
                "one" -> inline("A", "BA")
                "two" -> inline("B", "AB")
                else -> missing
            }
        }
        assertEquals(listOf(CaptureHit(1, "received", 0L, 2), CaptureHit(2, "received", 0L, 2)), result.hits)
        assertEquals(1, result.unavailable)
        assertEquals(1, result.partial)
        assertNull(missing.matchBytes(CaptureHit(2, "sent", 0L, 3)))
    }

    @Test fun aLostNextPageDoesNotHideOrPreventOpeningTheLastReadableBytes() = runBlocking {
        val block = ByteArray(STREAM_CHUNK_BYTES)
        val marker = "last".encodeToByteArray()
        marker.copyInto(block, block.size - marker.size)
        val source = CaptureParts(mapOf("received" to 2), null) { _, index -> block.takeIf { index == 0 } }
        val result = searchCaptures(listOf(row), CaptureSearchMode.TEXT, "last") { source }
        assertEquals(1, result.unavailable)
        val context = requireNotNull(source.matchBytes(result.hits.single()))
        assertArrayEquals(marker, context.bytes.sliceArray(context.range))
    }

    @Test fun pagingResumesInsideOneDirectionWithoutDuplicatingOrSkippingOccurrences() = runBlocking {
        for (mode in CaptureSearchMode.entries) {
            val regex = mode == CaptureSearchMode.REGEX
            val source = inline(received = "A".repeat(if (regex) 206 else 104))
            val query = if (mode == CaptureSearchMode.HEX) "4141" else "AA"
            val first = searchCaptures(listOf(row), mode, query) { source }
            val second = searchCaptures(listOf(row), mode, query, requireNotNull(first.next)) { source }
            assertEquals(100, first.hits.size)
            assertEquals((0L..102L).map { if (regex) it * 2 else it }, (first.hits + second.hits).map { it.offset })
            assertNull(second.next)
        }
    }

    @Test fun badPatternsAreRejectedBeforeAnyReadAndCannotExposeTheQuery() = runBlocking {
        for ((mode, query) in listOf(CaptureSearchMode.HEX to "01 0", CaptureSearchMode.REGEX to "private[")) {
            val result = searchCaptures(listOf(row), mode, query) { error("Unexpected capture read") }
            assertFalse(requireNotNull(result.error).contains(query))
        }
    }

    @Test fun cancellationStopsBeforeTheNextPageAndLongOffsetsDoNotWrap() = runBlocking {
        var reads = 0
        val source = CaptureParts(mapOf("sent" to 30_000), null) { _, _ ->
            reads++
            currentCoroutineContext().cancel()
            ByteArray(STREAM_CHUNK_BYTES)
        }
        val task = launch {
            searchCaptures(listOf(row), CaptureSearchMode.TEXT, "x") { source }
            fail("Cancelled search completed")
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(1, reads)

        val offset = 29_999L * STREAM_CHUNK_BYTES + 8192
        val later = CaptureParts(mapOf("received" to 30_000), null) { _, index ->
            assertEquals(29_999, index)
            ByteArray(STREAM_CHUNK_BYTES).apply { this[8192] = 19 }
        }
        val context = requireNotNull(later.matchBytes(CaptureHit(0, "received", offset, 1)))
        assertEquals(offset, context.base + context.range.first)
        assertEquals(19, context.bytes[context.range.first].toInt())
    }
}
