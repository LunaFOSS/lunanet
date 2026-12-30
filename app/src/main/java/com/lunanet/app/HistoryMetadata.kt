package com.lunanet.app

import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

// One writer per archive. Saved and session-only events never share a dictionary or a text page.
internal class HistoryMetadata {
    private val labels = HashMap<String, String>()
    private val versions = HashMap<Long, Long>()
    private var page = DetailPage()

    private fun label(text: String) = if (text.isEmpty() || text.length > 512) text else labels.getOrPut(text) { text }
    private fun version(value: Long?) = if (value == null) null else versions.getOrPut(value) { value }

    fun retain(row: HistoryEntry): HistoryEntry = with(row) {
        // A capture cleanup can leave an already packed event's text intact.
        val text = plainDiagnostics ?: return row
        if (labels.size >= 4096) labels.clear()
        if (versions.size >= 1024) versions.clear()
        copy(
            app = label(app), network = label(network), ssid = label(ssid), ip = label(ip),
            domain = label(domain), visibility = label(visibility), protocol = label(protocol),
            route = label(route), tunnel = label(tunnel), provider = label(provider), rule = label(rule),
            list = label(list), reason = label(reason), failure = label(failure), status = label(status),
            applicationProtocol = label(applicationProtocol), recordingSegment = label(recordingSegment),
            appVersion = label(appVersion), appBuild = version(appBuild), appUpdated = version(appUpdated),
            dnsType = label(dnsType), dnsCode = label(dnsCode), dnsResult = label(dnsResult),
            dnsAnswers = if (dnsAnswers.isEmpty()) emptyList() else dnsAnswers.map(::label),
            details = if (text.length < 64) label(text) else page.add(text),
        ).also {
            if (page.full) {
                page.seal()
                page = DetailPage()
            }
        }
    }
}

// JSON field names and policy evidence repeat across nearby events. Compress
// them together in memory, independently of the encrypted on-disk format.
private class DetailPage {
    private val pending = ArrayList<DetailText>()
    private var chars = 0
    private var size = 0
    private lateinit var packed: ByteArray
    @Volatile private var recent: WeakReference<ByteArray>? = null
    val full get() = chars >= 32 * 1024 || pending.size >= 64

    fun add(text: String): CharSequence {
        val entry = DetailText(text, this)
        pending.add(entry)
        chars += text.length
        return entry
    }

    fun seal() {
        val buffer = ByteArrayOutputStream()
        val compressor = Deflater(Deflater.BEST_SPEED)
        try {
            DeflaterOutputStream(buffer, compressor).use { stream ->
                for (entry in pending) {
                    val bytes = entry.toString().encodeToByteArray()
                    stream.write(bytes)
                    entry.start = size
                    size += bytes.size
                    entry.end = size
                }
            }
        } finally {
            compressor.end()
        }
        packed = buffer.toByteArray()
        for (entry in pending) entry.seal()
        pending.clear()
        pending.trimToSize()
    }

    fun read(start: Int, end: Int): String {
        val data = recent?.get() ?: unpack().also { recent = WeakReference(it) }
        return data.decodeToString(start, end)
    }

    private fun unpack(): ByteArray {
        val data = ByteArray(size)
        val inflater = Inflater()
        try {
            inflater.setInput(packed)
            var used = 0
            while (used < data.size) {
                val count = inflater.inflate(data, used, data.size - used)
                check(count > 0)
                used += count
            }
        } finally {
            inflater.end()
        }
        return data
    }
}

private class DetailText(text: String, private val page: DetailPage) : CharSequence {
    @Volatile private var raw: String? = text
    var start = 0
    var end = 0
    override val length = text.length

    // An earlier snapshot can be in use on another thread during packing.
    // Publish the offsets and compressed bytes before dropping the string.
    fun seal() { raw = null }

    override fun toString() = raw ?: page.read(start, end)
    override fun get(index: Int) = toString()[index]
    override fun subSequence(startIndex: Int, endIndex: Int) = toString().subSequence(startIndex, endIndex)
    override fun hashCode() = toString().hashCode()
    override fun equals(other: Any?) = this === other ||
        other is DetailText && length == other.length && toString() == other.toString()
}
