package com.lunanet.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

// ZipFile can allocate the complete central directory before returning to us.
// Bound it first, including standard ZIP64 archives with over 65,535 entries.
internal fun <T> withTrackerZip(archive: File, read: (ZipFile) -> T): T {
    val count = RandomAccessFile(archive, "r").use { file ->
        val length = file.length()
        require(length in 22..(256L shl 20))
        val tail = ByteArray(minOf(length.toInt(), 22 + 65535 + 76))
        val offset = length - tail.size
        file.seek(offset)
        file.readFully(tail)
        val data = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        fun unsigned(at: Int) = data.getShort(at).toInt() and 0xffff
        var end = (tail.size - 22 downTo 0).first {
            data.getInt(it) == 0x06054b50 && it + 22 + unsigned(it + 20) == tail.size
        }
        var entries = unsigned(end + 10).toLong()
        var bytes = data.getInt(end + 12).toLong()
        var start = data.getInt(end + 16).toLong()
        if (end >= 20 && data.getInt(end - 20) == 0x07064b50) {
            require(end >= 76 && data.getLong(end - 12) == offset + end - 76)
            end -= 76
            require(data.getInt(end) == 0x06064b50 && data.getLong(end + 4) == 44L)
            entries = data.getLong(end + 32).also { require(entries == 0xffffL || entries == it) }
            bytes = data.getLong(end + 40).also { require(bytes == -1L || bytes == it) }
            start = data.getLong(end + 48).also { require(start == -1L || start == it) }
        }
        require(entries in 1..150_000 && bytes in entries * 46..(16L shl 20))
        require(start > 0 && start == offset + end - bytes)
        entries.toInt()
    }
    return ZipFile(archive).use {
        require(it.size() == count)
        read(it)
    }
}
