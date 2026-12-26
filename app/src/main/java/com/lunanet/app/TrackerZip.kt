package com.lunanet.app

import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

// ZipFile reads individual members without extracting paths. Verify the
// declared size against the stream itself before trusting the budget.
internal fun <T> ZipFile.readTrackerEntry(entry: ZipEntry, maxBytes: Int, read: (InputStream) -> T): T {
    require(entry.size in 1..maxBytes.toLong())
    return CheckedInputStream(getInputStream(entry), CRC32()).use { input ->
        var left = entry.size.toInt()
        val bounded = object : InputStream() {
            override fun read(): Int {
                if (left == 0) return -1
                left--
                return input.read().also { require(it >= 0) }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (left == 0) return -1
                val count = input.read(buffer, offset, minOf(left, length))
                require(count > 0)
                left -= count
                return count
            }
        }
        val result = read(bounded)
        require(left == 0 && input.read() == -1 && input.checksum.value == entry.crc)
        result
    }
}
