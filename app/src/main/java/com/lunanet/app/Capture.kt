package com.lunanet.app

import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val DEFAULT_CAPTURE_KIB = 4
// The inline format is also used for the final, partial chunk of a larger capture.
internal const val MAX_INLINE_CAPTURE_KIB = 512
internal const val UNLIMITED_CAPTURE = -1
internal const val STREAM_CHUNK_BYTES = 128 * 1024
internal const val PACKET_CHUNK_BYTES = 256 * 1024
internal const val HTTP_PREVIEW_BYTES = 2 * 1024 * 1024
internal val captureSizes = listOf(DEFAULT_CAPTURE_KIB, 16, 64, 256, MAX_INLINE_CAPTURE_KIB, 1024, 4096, 16384, UNLIMITED_CAPTURE)
// The index of each part is also its slot within a stored chunk.
internal val captureStreams = listOf("sent", "received")
internal val capturePartNames = captureStreams + "pcap"

internal fun captureAmount(kib: Long): String = when {
    kib >= 1_048_576 && kib % 1_048_576 == 0L -> "${kib / 1_048_576} GiB"
    kib >= 1024 && kib % 1024 == 0L -> "${kib / 1024} MiB"
    else -> "$kib KiB"
}

internal fun captureLabel(kib: Int, first: Boolean = false): String {
    if (kib == UNLIMITED_CAPTURE) return "No limit"
    return (if (first) "First " else "") + "${captureAmount(kib.toLong())} each way"
}

// Keep the JNI representation and never include its contents in log messages.
@ConsistentCopyVisibility
internal data class CapturedBytes private constructor(val sent: String, val received: String, val pcap: String,
    val inspectionClipped: Boolean = false) {
    override fun toString() = "[captured bytes]"
    private fun decodedSize(text: String) = text.length / 4 * 3 -
        if (text.endsWith("==")) 2 else if (text.endsWith('=')) 1 else 0
    val size = decodedSize(sent) + decodedSize(received) + decodedSize(pcap)
    val hasStream get() = sent.isNotEmpty() || received.isNotEmpty()
    fun encoded(part: String) = when (part) {
        "sent" -> sent
        "received" -> received
        "pcap" -> pcap
        else -> error("Unknown capture part")
    }
    fun size(part: String) = decodedSize(encoded(part))

    fun storageBytes(): ByteArray {
        val decoder = Base64.getDecoder()
        val outgoing = decoder.decode(sent)
        val incoming = decoder.decode(received)
        return ByteBuffer.allocate(HEADER_SIZE + size)
            .putInt(HEADER).putInt(outgoing.size).putInt(incoming.size)
            .put(outgoing).put(incoming).put(decoder.decode(pcap)).array()
    }

    companion object {
        private const val HEADER = -1
        private const val HEADER_SIZE = 3 * Int.SIZE_BYTES

        fun fromStorage(bytes: ByteArray): CapturedBytes? {
            val buffer = ByteBuffer.wrap(bytes)
            if (bytes.size <= HEADER_SIZE || buffer.int != HEADER) return null
            val sent = buffer.int
            val received = buffer.int
            val limit = MAX_INLINE_CAPTURE_KIB * 1024
            if (sent !in 0..limit || received !in 0..limit) return null
            val packets = buffer.remaining() - sent - received
            if (packets !in 0..(limit * 2 + 24)) return null
            fun extract(size: Int) = Base64.getEncoder().encodeToString(ByteArray(size).also { buffer.get(it) })
            return CapturedBytes(extract(sent), extract(received), extract(packets))
        }

        internal fun preview(sent: ByteArray, received: ByteArray, clipped: Boolean): CapturedBytes {
            require(sent.size <= HTTP_PREVIEW_BYTES && received.size <= HTTP_PREVIEW_BYTES)
            return CapturedBytes(Base64.getEncoder().encodeToString(sent),
                Base64.getEncoder().encodeToString(received), "", clipped)
        }

        fun read(row: Doc, limitKiB: Int = DEFAULT_CAPTURE_KIB): CapturedBytes? {
            val sent = row.text("sentPreview")
            val received = row.text("receivedPreview")
            val pcap = row.text("pcap")
            if (sent.isEmpty() && received.isEmpty() && pcap.isEmpty()) return null
            val limit = when (limitKiB) {
                UNLIMITED_CAPTURE -> MAX_INLINE_CAPTURE_KIB
                else -> limitKiB.coerceIn(1, MAX_INLINE_CAPTURE_KIB)
            } * 1024
            for ((text, maxBytes) in listOf(sent to limit, received to limit, pcap to (limit * 2 + 24))) {
                if (text.length > ((maxBytes + 2) / 3) * 4 || text.length % 4 != 0) return null
                try {
                    if (Base64.getDecoder().decode(text).size > maxBytes) return null
                } catch (_: IllegalArgumentException) { return null }
            }
            return CapturedBytes(sent, received, pcap)
        }
    }
}

// Immutable snapshot. Full chunks are already encrypted in storage when the
// engine returns the matching tail. A live connection can keep appending.
internal class CaptureParts(
    private val counts: Map<String, Int>,
    val tail: CapturedBytes?,
    val packetCount: Long = 0,
    val filePeerPort: Int? = null,
    private val load: suspend (part: String, index: Int) -> ByteArray?,
) {
    companion object {
        fun inline(payload: CapturedBytes) = CaptureParts(emptyMap(), payload) { _, _ -> null }

        // Live snapshots, stored events and bookmarks use the same chunk metadata.
        // Only their owners know how to retrieve a page safely after deletion.
        fun fromRecord(
            info: Doc, tail: CapturedBytes?, load: suspend (String, Int) -> ByteArray?,
        ): CaptureParts? {
            val counts = buildMap {
                for (part in capturePartNames) {
                    val count = info.optInt(part + "Chunks")
                    if (count > 0) put(part, count)
                }
            }
            if (counts.isEmpty() && tail == null) return null
            return CaptureParts(counts, tail, info.optLong("packetsCaptured"), load = load)
        }
    }

    val hasStream get() = captureStreams.any { count(it) > 0 }
    val hasPackets get() = count("pcap") > 0

    fun tailSize(part: String) = tail?.size(part) ?: 0
    fun chunks(part: String) = counts[part] ?: 0
    fun count(part: String) = chunks(part) + if (tailSize(part) == 0) 0 else 1
    fun streamSize(part: String): Long {
        require(part in captureStreams)
        return chunks(part).toLong() * STREAM_CHUNK_BYTES + tailSize(part)
    }

    suspend fun read(part: String, index: Int): ByteArray? {
        if (index !in 0 until count(part)) return null
        if (index < chunks(part)) return load(part, index)
        return withContext(Dispatchers.Default) { Base64.getDecoder().decode(requireNotNull(tail).encoded(part)) }
    }

    // The protocol parser and the initial byte view start at the same offset.
    // Share those two disk reads only within the open record.
    fun forDetails(): CaptureParts {
        if (counts.isEmpty()) return this
        val first = mutableMapOf<String, ByteArray>()
        val lock = Mutex()
        return CaptureParts(counts, tail, packetCount, filePeerPort) { part, index ->
            if (index != 0 || part == "pcap") load(part, index)
            else lock.withLock {
                first[part] ?: load(part, index)?.also { first[part] = it }
            }
        }
    }

    suspend fun writeStream(part: String, out: OutputStream) {
        check(streamSize(part) > 0)
        for (i in 0 until count(part)) out.write(requireNotNull(read(part, i)))
    }

    // Protocol detection and HTTP parsing need a contiguous prefix. Raw data
    // browsing and BIN/PCAP exports read the individual chunks without this cap.
    suspend fun prefix(part: String, limit: Int): ByteArray? {
        require(limit in 1..HTTP_PREVIEW_BYTES)
        val size = minOf(streamSize(part), limit.toLong()).toInt()
        if (size == 0) return ByteArray(0)
        if (count(part) == 1) {
            val block = read(part, 0) ?: return null
            if (block.size < size) return null
            return if (size == block.size) block else block.copyOf(size)
        }
        val bytes = ByteArray(size)
        var used = 0
        for (i in 0 until count(part)) {
            if (used == bytes.size) break
            val block = read(part, i) ?: return null
            val n = minOf(bytes.size - used, block.size)
            block.copyInto(bytes, used, 0, n)
            used += n
        }
        return bytes.takeIf { used == it.size }
    }

    suspend fun inspection(limit: Int): CapturedBytes? {
        if (counts.isEmpty()) return tail
        return CapturedBytes.preview(prefix("sent", limit) ?: return null, prefix("received", limit) ?: return null,
            tail?.inspectionClipped == true || streamSize("sent") > limit || streamSize("received") > limit)
    }
}
