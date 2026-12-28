package com.lunanet.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object StreamFixture {
    const val peer = "192.0.2.17"

    fun segment(seq: Int, text: String = "", incoming: Boolean = false, flags: Int = 16,
        bytes: ByteArray = text.encodeToByteArray(), ack: Int = 0, window: Int = 512): ByteArray {
        val local = 0x0a000001
        val remote = 0xc0000211.toInt()
        val size = 40 + bytes.size
        return ByteBuffer.allocate(size).putShort(0x4500).putShort(size.toShort()).putInt(0).putInt(0x40060000)
            .putInt(if (incoming) remote else local).putInt(if (incoming) local else remote)
            .putShort(if (incoming) 443 else 1234).putShort(if (incoming) 1234 else 443)
            .putInt(seq).putInt(ack).put(0x50).put(flags.toByte()).putShort(window.toShort()).putInt(0).put(bytes).array()
    }

    fun page(start: Int, vararg packets: ByteArray): ByteArray {
        val file = ByteBuffer.allocate(24 + packets.sumOf { it.size + 16 }).order(ByteOrder.LITTLE_ENDIAN)
        file.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(101)
        for ((index, frame) in packets.withIndex()) {
            file.putInt(1_700_000_000).putInt(start + index * 250).putInt(frame.size).putInt(frame.size).put(frame)
        }
        return file.array()
    }

    fun capture(vararg pages: ByteArray, sent: String = ""): CaptureParts {
        val tail = if (sent.isEmpty()) null else CapturedBytes.preview(sent.encodeToByteArray(), ByteArray(0), false)
        return CaptureParts(mapOf("pcap" to pages.size), tail) { _, page -> pages[page] }
    }
}
