package com.lunanet.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class ByteViewTest {
    private fun tcp(stream: String) = previewBytes(stream.encodeToByteArray(), "tcp")

    @Test fun requestUsesByteLengthAndStopsBeforeAnotherRequest() {
        val result = tcp("POST /café HTTP/1.1\r\nHost: example.org\r\ncontent-Length: 3\r\n\r\naµGET / HTTP/1.1\r\n\r\n")
        assertEquals("HTTP request", result.title)
        assertEquals("POST /café HTTP/1.1", result.startLine)
        assertEquals("Host: example.org\r\ncontent-Length: 3", result.headers)
        assertEquals("aµ", result.text)
    }

    @Test fun headerAndBodyTruncationAreExplicit() {
        val request = "POST / HTTP/1.1\r\nContent-Length: 100"
        val partial = tcp(request)
        assertNull(partial.text)
        assertTrue(partial.note.contains("headers"))
        val body = tcp("$request\r\n\r\nabc")
        assertEquals("abc", body.text)
        assertTrue(body.note.contains("3 of 100"))
    }

    @Test fun replyCanHaveBodyWithOrWithoutLength() {
        assertEquals("hello", tcp("HTTP/1.0 200 OK\r\n\r\nhello").text)
        val reply = tcp("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhelloHTTP/1.1 200 OK")
        assertEquals("HTTP response", reply.title)
        assertEquals("hello", reply.text)
        assertNull(tcp("HTTP/1.1 304 Not Modified\r\nContent-Length: 8\r\n\r\nHTTP/1.1").text)
        assertNull(tcp("GET / HTTP/1.1\r\n\r\nGET /more HTTP/1.1\r\n\r\n").text)
    }

    @Test fun ambiguousOrEncodedBodyDataIsLeftForRawView() {
        for (header in listOf("Content-Length: 7\r\nContent-Length: 2", "Content-Length: -1",
            "Transfer-Encoding: chunked\r\nContent-Length: 5", "Content-Encoding: gzip", "Transfer-Encoding: gzip, chunked")) {
            val request = tcp("POST / HTTP/1.1\r\n$header\r\n\r\nabc")
            assertNull(request.text)
            assertEquals(header, request.headers)
        }
        val binary = tcp("POST / HTTP/1.1\r\nContent-Length: 3\r\n\r\na\u0000b")
        assertNull(binary.text)
        assertNotNull(binary.startLine)
    }

    @Test fun joinsChunkBytesBeforeDecodingAndOmitsFramingTrailersAndNextMessage() {
        val prefix = "HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\n\r\n"
        val bytes = (prefix + "2;x=y\r\na").encodeToByteArray() + 0xc2.toByte() +
            "\r\n2\r\n".encodeToByteArray() + 0xb5.toByte() +
            "b\r\n0\r\nTrailer: value\r\n\r\nHTTP/1.1 200 OK".encodeToByteArray()
        val original = bytes.copyOf()
        val body = previewBytes(bytes, "tcp")
        assertEquals("aµb", body.text)
        assertTrue(body.note.isEmpty())
        assertArrayEquals(original, bytes)
    }

    @Test fun malformedAndTruncatedChunksRemainBounded() {
        val prefix = "POST / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"
        val incomplete = previewBytes((prefix + "7fffffffffffffff\r\nabc").encodeToByteArray() + 0xc2.toByte(), "tcp")
        assertEquals("abc", incomplete.text)
        assertTrue(incomplete.note.isNotEmpty())
        for (wire in listOf("-1\r\nabc", "1\r\nabc", "ffffffffffffffff\r\nabc", "z\r\nabc", "0\r\n\r\nabc")) {
            assertNull(tcp(prefix + wire).text)
        }
    }

    @Test fun treatsTlsAsHeuristicSpecificToTcpAndRejectsUnreadableText() {
        val record = byteArrayOf(22, 3, 1, 0, 12, 1)
        assertEquals("Likely TLS", previewBytes(record, "TCP").title)
        assertNull(previewBytes(record, "TCP").text)
        assertEquals("Binary data", previewBytes(record, "udp").title)
        assertNull(previewBytes(byteArrayOf(0xc0.toByte(), 0x80.toByte()), "tcp").text)
        assertNull(tcp("abc\u202edef").text)
        assertEquals("hello", previewBytes("hello".encodeToByteArray(), "udp").text)
        assertNull(previewBytes(byteArrayOf(), "tcp").text)
    }

    @Test fun rawRowsPreserveHighBitsOffsetsAndPartialRows() {
        val bytes = byteArrayOf(-1, 0, 13, 10, 65, 66, 67, 68, 69)
        assertEquals("0000  ff 00 0d 0a 41 42 43 44  ....ABCD", hexRow(bytes, 0))
        assertTrue(hexRow(bytes, 8).startsWith("0008  45 "))
        assertTrue(hexRow(bytes, 8).endsWith(" E"))
    }

    @Test fun inlinePreviewIsBoundedAndHexCanReachLargerHttpBodies() {
        for (size in captureSizes.filter { it in 1..MAX_INLINE_CAPTURE_KIB }.map { it * 1024 }) {
            val sample = "a".repeat(size)
            assertEquals(sample, tcp(sample).text)
            assertTrue(hexRow(sample.encodeToByteArray(), size - 8).startsWith((size - 8).toString(16).padStart(4, '0') + "  "))
        }
        val limit = MAX_INLINE_CAPTURE_KIB * 1024
        val oversized = "a".repeat(limit) + "X"
        assertEquals(limit, tcp(oversized).text?.length)
        assertEquals("7ffff  61", hexRow(oversized.encodeToByteArray(), limit - 1).take(9))
        assertTrue(hexRow(oversized.encodeToByteArray(), limit).startsWith("80000  58"))
    }

    @Test fun largeOffsetPagesReadOnlyWhatIsRequested() = runBlocking {
        val reads = mutableListOf<Int>()
        val capture = CaptureParts(mapOf("sent" to 32769), null) { part, index ->
            assertEquals("sent", part)
            reads += index
            if (index == 23) null else ByteArray(STREAM_CHUNK_BYTES) { 65 }
        }
        val page = requireNotNull(capture.bytePage("sent", 32768, "tcp", partial = false))
        assertEquals(STREAM_CHUNK_BYTES, page.preview.text?.length)
        val base = 32768L * STREAM_CHUNK_BYTES
        assertTrue(hexRow(page.bytes, 8, base).startsWith("100000008  41"))
        assertNull(capture.bytePage("sent", 23, "tcp", partial = true))
        assertEquals(listOf(32768, 23), reads)
    }

    @Test fun splitUtf8BelongsToThePageWhereItEndsWithoutShiftingHex() = runBlocking {
        val emoji = "🌙".encodeToByteArray()
        for (split in 1..3) {
            val previous = ByteArray(STREAM_CHUNK_BYTES - split) { 65 } + emoji.copyOf(split)
            val current = emoji.copyOfRange(split, emoji.size) + " tail".encodeToByteArray()
            val capture = CaptureParts(mapOf("received" to 2), null) { _, i -> if (i == 0) previous else current }
            val start = requireNotNull(capture.bytePage("received", 0, "tcp", partial = true))
            val end = requireNotNull(capture.bytePage("received", 1, "tcp", partial = false))
            assertEquals(STREAM_CHUNK_BYTES - split, start.preview.text?.length)
            assertEquals("🌙 tail", end.preview.text)
            assertArrayEquals(current, end.bytes)
            assertTrue(hexRow(end.bytes, 0, STREAM_CHUNK_BYTES.toLong()).startsWith("20000  "))
        }
    }

    @Test fun longTextIsLaidOutInBoundedBlocksWithoutSplittingSurrogatesOrCrLf() {
        val text = "a".repeat(1023) + "🌙" + "b".repeat(1023) + "\r\n" + "c\r\n".repeat(16000)
        val blocks = byteTextBlocks(text)
        assertEquals(text, blocks.joinToString(""))
        assertTrue(blocks.all { it.length <= 1025 && it.count { c -> c == '\n' } <= 24 })
        assertTrue(blocks.none { it.endsWith("\r") || it.last().isHighSurrogate() })
        assertEquals(listOf("Host: example.org\r\nContent-Length: 5"), byteTextBlocks("Host: example.org\r\nContent-Length: 5"))
    }

    @Test fun incompleteUtf8AtACaptureBoundaryKeepsReadableText() {
        val bytes = "a".repeat(16383).encodeToByteArray() + 0xc2.toByte()
        assertNull(previewBytes(bytes, "tcp").text)
        assertEquals(16383, previewBytes(bytes, "tcp", partial = true).text?.length)
        val reply = "HTTP/1.1 200 OK\r\n\r\n".encodeToByteArray() + bytes
        assertEquals(16383, previewBytes(reply, "tcp", partial = true).text?.length)
    }
}
