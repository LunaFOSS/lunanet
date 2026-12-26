package com.lunanet.app

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

internal class HttpTransactionsTest {
    private fun parse(sent: String, received: String = "") = readHttp(sent.encodeToByteArray(), received.encodeToByteArray())

    @Test fun pairsRepliesAcrossHeadContinueAndNoBodyResponses() {
        val sent = "HEAD /x HTTP/1.1\r\nHost: example.org\r\n\r\n" +
            "POST /café HTTP/1.1\r\nContent-Length: 3\r\n\r\naµGET /next HTTP/1.1\r\n\r\n"
        val received = "HTTP/1.1 200 OK\r\nContent-Length: 888\r\n\r\n" +
            "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok" +
            "HTTP/1.1 204 No Content\r\n\r\n"
        val log = parse(sent, received)
        assertTrue(log.notes.isEmpty())
        assertEquals(3, log.exchanges.size)
        val (one, two, three) = log.exchanges
        assertTrue(one.matches("eXaMple"))
        assertTrue(one.response!!.body.isEmpty())
        assertEquals("/café", two.request.target)
        assertEquals("aµ", two.request.body.httpText())
        assertEquals(100, two.interim.single().status)
        assertEquals("ok", two.response!!.body.httpText())
        assertTrue(two.matches("Created"))
        assertFalse(one.matches("Created"))
        assertEquals(204, three.response!!.status)
    }

    @Test fun dechunkBeforeReadingTextAndPreserveTrailersAndNextReply() {
        val sent = "GET / HTTP/1.1\r\n\r\n".repeat(2).encodeToByteArray()
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".encodeToByteArray() +
            "1;x=y\r\n".encodeToByteArray() + 0xc2.toByte() + "\r\n1\r\n".encodeToByteArray() + 0xb5.toByte() +
            "\r\n0\r\nResult: success\r\n\r\nHTTP/1.1 304 Not Modified\r\n\r\n".encodeToByteArray()
        val (first, second) = readHttp(sent, response).exchanges
        assertEquals("µ", first.response!!.body.httpText())
        assertEquals("Result" to "success", first.response!!.trailers.single())
        assertTrue(first.response!!.bodyBytesOnWire > 2)
        assertEquals(304, second.response!!.status)
    }

    @Test fun preservesCapturedPrefixesWithoutAcceptingAmbiguousLengths() {
        val start = "POST /x HTTP/1.1\r\n"
        val truncated = parse(start + "Content-Length: 9223372036854775807\r\n\r\nabc").exchanges.single()
        assertEquals("abc", truncated.request.body.httpText())
        assertTrue(truncated.request.incomplete.contains("Only 3"))
        assertNull(truncated.response)
        val chunk = parse(start + "Transfer-Encoding: chunked\r\n\r\n7FFFFFFFFFFFFFFF\r\nabc").exchanges.single()
        assertTrue(chunk.request.incomplete.isNotEmpty())
        assertEquals("abc", chunk.request.body.httpText())
        for (headers in listOf("Content-Length: 1\r\nContent-Length: 3", "Content-Length: -1",
            "Transfer-Encoding: chunked\r\nContent-Length: 0", "Content-Length: 18446744073709551615", "bad header")) {
            val log = parse(start + headers + "\r\n\r\nGET /fake HTTP/1.1\r\n\r\n")
            assertEquals(1, log.exchanges.size)
            assertTrue(log.notes.isNotEmpty())
            assertTrue(log.exchanges.single().request.body.isEmpty())
        }
    }

    @Test fun connectionCloseAndTunnelsDoNotGenerateAnotherHttpReply() {
        val get = "GET / HTTP/1.0\r\n\r\n"
        val reply = "HTTP/1.0 200 OK\r\n\r\nhello"
        assertEquals("hello", parse(get, reply).exchanges.single().response!!.body.httpText())
        assertTrue(readHttp(get.encodeToByteArray(), reply.encodeToByteArray(), active = true).notes.isNotEmpty())
        val connect = "CONNECT example.org:443 HTTP/1.1\r\n\r\n"
        val tunnel = parse(connect + get, "HTTP/1.1 200 OK\r\n\r\n" + reply)
        assertTrue(tunnel.exchanges.single().response!!.body.isEmpty())
        assertTrue(tunnel.notes.isNotEmpty())
    }

    @Test fun gzipPreviewCanBeBoundedAndBinaryIsPreserved() {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write("hello".repeat(512).encodeToByteArray()) }
        val header = "POST / HTTP/1.1\r\nContent-Encoding: gzip\r\nContent-Length: ${out.size()}\r\n\r\n"
        val message = readHttp(header.encodeToByteArray() + out.toByteArray(), byteArrayOf()).exchanges.single().request
        assertNull(message.decodeBody(256))
        assertEquals("hello".repeat(512), message.decodeBody()!!.httpText())
        assertArrayEquals(out.toByteArray(), message.body)
        assertNull(byteArrayOf(0xff.toByte()).httpText())
    }

    @Test fun webSocketUnmasksClientFramesSeparatelyAndKeepsPartialServerPayload() {
        val upgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
        val sent = ("GET /chat HTTP/1.1\r\n" + upgrade).encodeToByteArray() +
            byteArrayOf(0x81.toByte(), 0x82.toByte(), 1, 2, 3, 4, 105, 107)
        val original = sent.copyOf()
        val received = ("HTTP/1.1 101 Switching Protocols\r\n" + upgrade).encodeToByteArray() +
            byteArrayOf(0x89.toByte(), 0, 0x82.toByte(), 126, 0, 127, 1, 2)
        val frames = readHttp(sent, received).frames
        assertEquals(3, frames.size)
        assertEquals("hi", frames.first().payload.httpText())
        assertTrue(frames.first().sent)
        assertEquals("Ping", frames[1].type)
        assertTrue(frames.last().partial)
        assertEquals(127L, frames.last().declaredSize)
        assertArrayEquals(byteArrayOf(1, 2), frames.last().payload)
        assertArrayEquals(original, sent)
    }

    @Test fun partialHeadersAndWebSocketBoundariesRemainSafe() {
        val upgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
        val sent = ("GET / HTTP/1.1\r\n" + upgrade).encodeToByteArray() +
            byteArrayOf(0x81.toByte(), 0x82.toByte(), 1, 2, 3, 4, 105, 107)
        val received = ("HTTP/1.1 101 Switching Protocols\r\n" + upgrade).encodeToByteArray() +
            byteArrayOf(0x88.toByte(), 2, 3, 0xe8.toByte())
        for (i in sent.indices) readHttp(sent.copyOf(i), received)
        for (i in received.indices) readHttp(sent, received.copyOf(i))
        assertEquals(1000, readHttp(sent, received).frames.last().closeCode)
    }
}
