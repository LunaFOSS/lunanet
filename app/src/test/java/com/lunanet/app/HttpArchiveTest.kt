package com.lunanet.app

import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class HttpArchiveTest {
    private fun capture(sent: String, received: String): CapturedBytes = requireNotNull(CapturedBytes.read(doc(
        "sentPreview" to Base64.getEncoder().encodeToString(sent.encodeToByteArray()),
        "receivedPreview" to Base64.getEncoder().encodeToString(received.encodeToByteArray()),
    )))

    @Test fun selectionExportsExchangesInOrderAndCountsUnavailableRows() = kotlinx.coroutines.runBlocking {
        val bytes = capture("GET /one HTTP/1.1\r\nHost: site.example\r\n\r\nGET /two HTTP/1.1\r\n\r\n", "")
        val first = HistoryEntry("a", 1000, ip = "192.0.2.1", applicationProtocol = "HTTP", payload = bytes)
        val second = first.copy(id = "b", payload = null, storedPayload = true)
        val output = ByteArrayOutputStream()
        val skipped = writeHarSelection(output, listOf(first, second, first.copy(id = "c"),
            first.copy(applicationProtocol = "TLS")), "0.9") { null }
        assertEquals(1, skipped)
        val log = Doc(output.toByteArray().decodeToString()).getJSONObject("log")
        assertEquals(listOf("a", "a", "c", "c"), log.rows("entries").map { it.text("connection") })
    }

    @Test fun archivePreservesDuplicateFieldsBinaryTextAndMissingReplies() {
        val payload = capture(
            "POST /a?q=x&q=y+z HTTP/1.1\r\nHost: example.org\r\nCookie: a=1; b=2\r\nContent-Length: 3\r\n\r\nabc" +
                "GET /b HTTP/1.1\r\n\r\n",
            "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nSet-Cookie: a=3\r\nSet-Cookie: b=4\r\nContent-Length: 2\r\n\r\na\u0000",
        )
        val entry = HistoryEntry("abc", 1_000, ip = "2001:db8::1", destPort = 8080, status = "closed")
        val output = ByteArrayOutputStream()
        writeHar(output, entry, payload)
        val log = Doc(output.toByteArray().decodeToString()).getJSONObject("log")
        assertEquals("1.2", log.getString("version"))
        val (first, second) = log.rows("entries")
        assertEquals("1970-01-01T00:00:01Z", first.getString("startedDateTime"))
        assertEquals(0, first.getInt("time"))
        val request = first.getJSONObject("request")
        assertEquals("http://example.org/a?q=x&q=y+z", request.text("url"))
        assertEquals(listOf("x", "y z"), request.rows("queryString").map { it.text("value") })
        assertEquals(2, request.rows("cookies").size)
        assertEquals("abc", request.getJSONObject("postData").text("text"))
        assertEquals(100, first.rows("_informationalResponses").single().getInt("status"))
        val reply = first.getJSONObject("response")
        assertEquals(200, reply.getInt("status"))
        assertEquals(2, reply.rows("cookies").size)
        val body = reply.getJSONObject("content")
        assertEquals("base64", body.text("encoding"))
        assertArrayEquals(byteArrayOf(97, 0), Base64.getDecoder().decode(body.text("text")))
        assertEquals("http://[2001:db8::1]:8080/b", second.getJSONObject("request").text("url"))
        assertEquals(0, second.getJSONObject("response").getInt("status"))
    }

    @Test fun unreadableRequestFailsBeforeWritingAnything() {
        val out = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            writeHar(out, HistoryEntry("x", 0), capture("nothing", ""))
        }
        assertEquals(0, out.size())
    }

    @Test fun archiveIncludesUnmaskedFramesWithoutInventingTimes() {
        val upgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
        val sent = "GET /chat HTTP/1.1\r\n$upgrade".encodeToByteArray() +
            byteArrayOf(0x81.toByte(), 0x82.toByte(), 1, 2, 3, 4, 105, 107)
        val received = "HTTP/1.1 101 Switching Protocols\r\n$upgrade".encodeToByteArray()
        val data = requireNotNull(CapturedBytes.read(doc(
            "sentPreview" to Base64.getEncoder().encodeToString(sent),
            "receivedPreview" to Base64.getEncoder().encodeToString(received),
        )))
        val out = ByteArrayOutputStream()
        writeHar(out, HistoryEntry("chat", 0), data)
        val frame = Doc(out.toByteArray().decodeToString()).getJSONObject("log").rows("_webSocketFrames").single()
        assertEquals("sent", frame.text("direction"))
        assertEquals("hi", Base64.getDecoder().decode(frame.text("payload")).decodeToString())
    }
}
