package com.lunanet.app

import android.annotation.SuppressLint
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class CaptureOutcome(val title: String) {
    OBSERVED("Observed"), CLOSED("Closed"), RESET("TCP reset"), NO_REPLY("No reply seen"), DNS_ERROR("DNS error"),
}

internal data class OfflineFlow(
    val entry: HistoryEntry,
    val source: String,
    val interfaceId: Int,
    val packets: Int,
    val truncated: Int,
    val firstMicros: Long?,
    val lastMicros: Long?,
    val outcome: CaptureOutcome,
)

private const val MAX_IP_PACKETS = 1_000_000
private const val MAX_FLOWS = 25_000
private const val MAX_BYTES = 2L * 1024 * 1024 * 1024

// Each open document owns its file, key, packet pages and name index. It has
// no reference to the recorder, its settings or the bookmark database.
internal class OfflineCapture private constructor(
    val name: String,
    val stats: CaptureReadStats,
    val flows: List<OfflineFlow>,
    val untimed: Int,
    private val storage: OfflinePages,
) : Closeable {
    val entries = flows.map { it.entry }
    val links = ActivityLinks(offline = true)
    val bytes = entries.sumOf { it.bytes }

    fun parts(flow: OfflineFlow): CaptureParts {
        val index = flow.entry.id.toInt()
        require(flows[index] === flow)
        return CaptureParts(mapOf("pcap" to storage.count(index)), null, flow.packets.toLong(), flow.entry.destPort) { _, page ->
            withContext(Dispatchers.IO) { storage.read(index, page) }
        }
    }

    override fun close() = storage.close()

    companion object {
        fun checkSize(bytes: Long) {
            if (bytes > MAX_BYTES) throw CaptureReadException("Choose a capture up to 2 GiB.")
        }

        // The caller supplies an IO context and retains ownership of the source stream.
        suspend fun read(
            name: String, input: InputStream, directory: File, progress: (Long, Int) -> Unit = { _, _ -> },
        ): OfflineCapture {
            val pages = OfflinePages(directory)
            try {
                val sessions = OfflineFlows()
                var packets = 0
                var untimed = 0
                val stats = readCapture(input, progress = { bytes ->
                    checkSize(bytes)
                    progress(bytes, packets)
                }) { frame ->
                    if (++packets > MAX_IP_PACKETS) throw CaptureReadException("Choose a capture with at most 1,000,000 IP packets.")
                    val index = sessions.add(frame)
                    if (index >= MAX_FLOWS) throw CaptureReadException("Choose a capture with at most 25,000 flows.")
                    if (frame.micros == null) untimed++
                    pages.append(index, frame)
                }
                if (packets == 0) throw CaptureReadException(if (stats.frames == 0L) "This capture has no packets."
                    else "No supported IPv4 or IPv6 packets found in this capture.")
                pages.finish()
                val capture = OfflineCapture(name, stats, sessions.finish(), untimed, pages)
                currentCoroutineContext().ensureActive()
                return capture
            } catch (failure: Throwable) {
                pages.close()
                throw failure
            }
        }
    }
}

// Keep only file offsets in RAM. Unlink before writing so a crash or a killed
// process cannot strand imported bytes on disk. The last close frees the file.
private fun scratchFile(directory: File): RandomAccessFile {
    val path = File.createTempFile("packets-", ".tmp", directory)
    val file = RandomAccessFile(path, "rw")
    if (path.delete()) return file
    file.close()
    throw IOException()
}

private class PageIndex {
    private var offsets = LongArray(1)
    var count = 0
        private set
    fun add(offset: Long) {
        if (count == offsets.size) offsets = offsets.copyOf(count * 2)
        offsets[count++] = offset
    }
    operator fun get(index: Int) = offsets[index]
}

private class OfflinePages(private val directory: File) : Closeable {
    private val key = newCaptureKey()
    private val file = scratchFile(directory)
    private val pages = ArrayList<PageIndex>()
    private val pending = LinkedHashMap<Int, ByteBuffer>(16, 0.75f, true)
    private var nextSpaceCheck = 0L

    private fun binding(flow: Int, page: Int) = ByteBuffer.allocate(8).putInt(flow).putInt(page).array()

    fun count(flow: Int) = pages[flow].count

    // Enough room for any accepted IP datagram plus the PCAP headers. Reuse
    // at most 32 buffers even if thousands of conversations are interleaved.
    fun append(flow: Int, frame: CaptureFrame) {
        if (flow == pages.size) pages.add(PageIndex())
        val buffer = pending.getOrPut(flow) {
            val page = if (pending.size < 32) ByteBuffer.allocate(65535 + 40).order(ByteOrder.LITTLE_ENDIAN)
            else {
                val oldest = pending.keys.first()
                requireNotNull(pending.remove(oldest)).also { flush(oldest, it) }
            }
            page.clear()
            page.put(pcapHeader)
        }
        if (buffer.remaining() < frame.ip.size + 16) {
            flush(flow, buffer)
            buffer.clear()
            buffer.put(pcapHeader)
        }
        val time = frame.micros ?: 0L
        buffer.putInt((time / 1_000_000).toInt()).putInt((time % 1_000_000).toInt())
            .putInt(frame.ip.size).putInt(frame.ip.size).put(frame.ip)
    }

    // This is disposable working space. Count only space that's already free,
    // without asking Android to evict other apps' caches for a temporary import.
    @SuppressLint("UsableSpace")
    private fun flush(flow: Int, page: ByteBuffer) {
        val offset = file.filePointer
        if (offset >= nextSpaceCheck) {
            val interval = 4L * 1024 * 1024
            val reserve = 32L * 1024 * 1024
            if (directory.usableSpace < reserve + interval + page.capacity() + 32) {
                throw CaptureReadException("Free up space to open this capture.")
            }
            nextSpaceCheck = offset + interval
        }
        val index = pages[flow]
        val data = encryptCapture(key, binding(flow, index.count), page.array().copyOf(page.position()))
        index.add(offset)
        file.writeInt(data.size)
        file.write(data)
    }

    suspend fun finish() {
        for ((flow, buffer) in pending) {
            currentCoroutineContext().ensureActive()
            flush(flow, buffer)
        }
        pending.clear()
    }

    fun read(flow: Int, page: Int): ByteArray? = try {
        val data = synchronized(file) {
            file.seek(pages[flow][page])
            val size = file.readInt()
            if (size !in 28..(65535 + 40 + 28)) return null
            ByteArray(size).also(file::readFully)
        }
        decryptCapture(key, binding(flow, page), data)
    } catch (_: IOException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    }

    override fun close() = file.close()
}
