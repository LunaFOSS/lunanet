package com.lunanet.app

import android.app.Application
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
internal class OfflineCaptureTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun open(bytes: ByteArray) = OfflineCapture.read("Trace.pcap", bytes.inputStream(), folder.root)

    private fun noFiles() = assertTrue(requireNotNull(folder.root.listFiles()).isEmpty())

    @Test fun interleavedAndMaximumSizePacketsRoundTripAcrossPages() = runBlocking {
        val syn = StreamFixture.segment(1, flags = 2)
        val others = Array(40) { n -> syn.copyOf().apply { this[19] = (n + 20).toByte() } }
        val full = StreamFixture.segment(2, bytes = ByteArray(65535 - 40) { it.toByte() })
        val reply = StreamFixture.segment(100, "reply", incoming = true)
        val original = StreamFixture.page(10, syn, *others, full, reply)
        val parts = open(original).use { capture ->
            noFiles()
            val first = capture.parts(capture.flows.first())
            assertTrue(first.count("pcap") > 1)
            assertEquals(3L, first.packetCount)
            val out = ByteArrayOutputStream()
            val skipped = mergePacketFile(out, capture.entries) { capture.parts(capture.flows[it.id.toInt()]) }
            assertEquals(0, skipped)
            assertArrayEquals(original, out.toByteArray())
            first
        }
        assertNull(parts.read("pcap", 0))
        noFiles()
    }

    @Test fun sameFilenameAndFlowNumberStayIndependentEvenAfterOneFileCloses() = runBlocking {
        val first = StreamFixture.page(0, StreamFixture.segment(1, "first"))
        val second = StreamFixture.page(0, StreamFixture.segment(1, "second"))
        open(first).use { left ->
            val parts = left.parts(left.flows.single())
            open(second).use { right ->
                val row = right.flows.single()
                assertThrows(IllegalArgumentException::class.java) { left.parts(row) }
                assertArrayEquals(second, right.parts(row).read("pcap", 0))
            }
            assertArrayEquals(first, parts.read("pcap", 0))
        }
        noFiles()
    }

    @Test fun emptyMalformedAndCancelledFilesNeverExposePartialResults() {
        val packet = StreamFixture.segment(10, bytes = ByteArray(40_000))
        val bytes = StreamFixture.page(0, packet, packet, packet)
        for (input in listOf(pcapHeader, bytes.copyOf(bytes.size - 1))) {
            assertThrows(CaptureReadException::class.java) { runBlocking { open(input).close() } }
            noFiles()
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                OfflineCapture.read("Trace.pcap", bytes.inputStream(), folder.root) { _, _ ->
                    throw CancellationException()
                }.close()
            }
        }
        noFiles()
    }
}
