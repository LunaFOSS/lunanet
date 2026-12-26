package com.lunanet.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

// Only keep the display fields, never the source archive or the domains a
// user looked up. Sorted offsets allow a cold lookup without loading the index.
private const val MAX_DOMAINS = 100_000
private const val MAX_INDEX_SIZE = 64 * 1024 * 1024
private const val MAX_FILTER_CHARS = 12 * 1024 * 1024
private const val REGIONAL_FORMAT = "luna-radar-2"

internal data class TrackerEdition(val version: String, val count: Int, val sizes: Map<String, Int>)

internal class TrackerIndex(private val file: File, private val key: String) {
    private val format = "luna-$key-1"
    private val single = if (key == "radar") "US" else ""

    fun install(records: Map<String, TrackerInfo>, version: String = "", beforeCommit: () -> Unit) =
        write(mapOf(single to records), version, beforeCommit)

    fun installRadar(samples: Map<String, Map<String, TrackerInfo>>, version: String = "", beforeCommit: () -> Unit) {
        require(key == "radar" && radarRegions.containsAll(samples.keys))
        write(radarRegions.filter { it in samples }.associateWith(samples::getValue), version, beforeCommit)
    }

    // A single atomic rename publishes the whole selection. Each regional
    // range is independently sorted, so more specific subdomains in one
    // sample don't hide a parent domain in another.
    private fun write(samples: Map<String, Map<String, TrackerInfo>>, version: String, beforeCommit: () -> Unit) {
        val count = samples.values.sumOf { it.size }
        require(count in 1..MAX_DOMAINS && samples.values.none { it.isEmpty() })
        val temp = File(file.parentFile, file.name + ".part")
        try {
            val offsets = IntArray(count)
            var table: Int
            temp.outputStream().use { raw ->
                val out = DataOutputStream(raw.buffered())
                val regional = samples.size > 1 || single !in samples
                out.writeUTF(if (regional) REGIONAL_FORMAT else format)
                out.writeUTF(version)
                if (regional) {
                    out.writeInt(samples.values.flatMapTo(HashSet()) { it.keys }.size)
                    out.writeInt(samples.size)
                    for ((region, records) in samples) {
                        out.writeUTF(region)
                        out.writeInt(records.size)
                    }
                } else out.writeInt(count)
                table = out.size()
                repeat(count) { out.writeInt(0) }
                var index = 0
                for (records in samples.values) for (host in records.keys.sorted()) {
                    if (index % 128 == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
                    require(trackerHost(host) == host)
                    offsets[index++] = out.size()
                    out.writeUTF(host)
                    val record = records.getValue(host)
                    out.writeUTF(record.service)
                    out.writeUTF(record.owner)
                    out.writeUTF(record.category)
                    out.writeUTF(record.description)
                    out.writeDouble(record.prevalence ?: -1.0)
                    out.writeInt(record.fingerprinting ?: -1)
                    out.writeDouble(record.cookies ?: -1.0)
                    out.writeUTF(record.privacyPolicy)
                    require(out.size() <= MAX_INDEX_SIZE)
                }
                out.flush()
                raw.channel.position(table.toLong())
                offsets.forEach(out::writeInt)
                out.flush()
                raw.fd.sync()
            }
            beforeCommit()
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
    }

    private fun RandomAccessFile.header(): TrackerEdition {
        require(length() <= MAX_INDEX_SIZE)
        val tag = readUTF()
        require(tag == format || (key == "radar" && tag == REGIONAL_FORMAT))
        val version = readUTF()
        val count = readInt()
        require(count in 1..MAX_DOMAINS)
        val sizes = if (tag == format) mapOf(single to count) else buildMap {
            val n = readInt()
            require(n in 1..radarRegions.size)
            repeat(n) {
                val code = readUTF()
                val rows = readInt()
                require(code in radarRegions && rows in 1..count && put(code, rows) == null)
            }
        }
        val rows = sizes.values.sum()
        require(rows in count..MAX_DOMAINS && filePointer + 4L * rows < length())
        return TrackerEdition(version, count, sizes)
    }

    fun edition() = RandomAccessFile(file, "r").use { it.header() }

    fun retainRadar(regions: Set<String>, beforeCommit: () -> Unit) {
        require(key == "radar" && regions.isNotEmpty())
        val (version, samples) = RandomAccessFile(file, "r").use { input ->
            val edition = input.header()
            require(edition.sizes.keys.containsAll(regions))
            edition.version to input.readSamples(edition, filtering = false).filterKeys { it in regions }
        }
        installRadar(samples, version, beforeCommit)
    }

    // A live Activity query can check thousands of names on each refresh.
    // Read one consistent edition, keeping only searchable publisher fields.
    // Never cache the user's queries or keep the index descriptor open.
    fun forFiltering(): (String) -> TrackerInfo? {
        val entries = RandomAccessFile(file, "r").use { it.readSamples(it.header(), filtering = true) }.values.single()
        return { name -> trackerHost(name)?.let { entries.match(it) } }
    }

    fun radarForFiltering(): (String) -> Map<String, TrackerInfo>? {
        require(key == "radar")
        val samples = RandomAccessFile(file, "r").use { it.readSamples(it.header(), filtering = true) }
        return find@{ name ->
            val host = trackerHost(name) ?: return@find null
            val hits = buildMap {
                for ((region, entries) in samples) entries.match(host)?.let { put(region, it) }
            }
            hits.ifEmpty { null }
        }
    }

    private fun Map<String, TrackerInfo>.match(name: String): TrackerInfo? {
        var host = name
        while ('.' in host) {
            this[host]?.let { return it }
            host = host.substringAfter('.')
        }
        return null
    }

    private fun RandomAccessFile.readSamples(
        edition: TrackerEdition, filtering: Boolean,
    ): Map<String, Map<String, TrackerInfo>> {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val start = filePointer
        val data = channel.map(FileChannel.MapMode.READ_ONLY, start, length() - start)
        // The index uses DataOutputStream's modified UTF-8. Use the matching
        // reader and skip descriptions and URLs for the in-memory filter.
        val fields = DataInputStream(object : InputStream() {
            override fun read() = if (data.hasRemaining()) data.get().toInt() and 255 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(data.remaining(), length)
                if (n == 0 && length > 0) return -1
                data.get(buffer, offset, n)
                return n
            }
        })
        val labels = HashMap<String, String>()
        var remaining = MAX_FILTER_CHARS
        fun label(): String = fields.readUTF().let { text ->
            labels.getOrPut(text) {
                remaining -= text.length
                require(remaining >= 0)
                text
            }
        }
        fun detail(): String {
            if (!filtering) return fields.readUTF()
            val length = fields.readUnsignedShort()
            require(length <= data.remaining())
            data.position(data.position() + length)
            return ""
        }
        data.position(edition.sizes.values.sum() * 4)
        var offset = 0
        val samples = edition.sizes.mapValues { (_, count) ->
            val rows = HashMap<String, TrackerInfo>(count * 4 / 3 + 1)
            var previous = ""
            repeat(count) { i ->
                if (i % 128 == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
                require(data.getInt(offset).toLong() == start + data.position())
                offset += 4
                val host = fields.readUTF()
                require(host > previous && trackerHost(host) == host)
                remaining -= host.length
                require(remaining >= 0)
                previous = host
                val service = label()
                val owner = label()
                val category = label()
                val description = detail()
                val prevalence = fields.readDouble()
                val score = fields.readInt()
                val cookies = fields.readDouble()
                require(prevalence == -1.0 || prevalence in 0.0..1.0)
                require(score in -1..3 && (cookies == -1.0 || cookies in 0.0..1.0))
                rows[host] = TrackerInfo(service, owner, category, description,
                    prevalence.takeIf { !filtering && it >= 0 }, score.takeIf { it >= 0 },
                    cookies.takeIf { it >= 0 }, detail())
            }
            rows
        }
        require(!data.hasRemaining())
        return samples
    }

    fun lookup(name: String): Pair<String, TrackerInfo>? {
        val host = trackerHost(name) ?: return null
        if (!file.isFile) return null
        return RandomAccessFile(file, "r").use { input ->
            val count = input.header().sizes.values.single()
            input.find(host, input.filePointer, count)
        }
    }

    fun radarMatches(name: String): Map<String, Pair<String, TrackerInfo>> {
        require(key == "radar")
        val host = trackerHost(name) ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        return RandomAccessFile(file, "r").use { input ->
            val edition = input.header()
            var table = input.filePointer
            buildMap {
                for ((region, count) in edition.sizes) {
                    input.find(host, table, count)?.let { put(region, it) }
                    table += count * 4L
                }
            }
        }
    }

    private fun RandomAccessFile.find(name: String, table: Long, count: Int): Pair<String, TrackerInfo>? {
        var target = name
        while ('.' in target) {
            var low = 0
            var high = count
            while (low < high) {
                val middle = (low + high) ushr 1
                seek(table + 4L * middle)
                seek(readInt().toLong())
                val order = readUTF().compareTo(target)
                when {
                    order < 0 -> low = middle + 1
                    order > 0 -> high = middle
                    else -> return target to TrackerInfo(readUTF(), readUTF(), readUTF(),
                        readUTF(), readDouble().takeIf { it in 0.0..1.0 },
                        readInt().takeIf { it in 0..3 }, readDouble().takeIf { it in 0.0..1.0 },
                        trackerPolicy(readUTF()))
                }
            }
            target = target.substringAfter('.')
        }
        return null
    }
}
