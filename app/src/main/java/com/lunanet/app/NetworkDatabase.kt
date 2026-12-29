package com.lunanet.app

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.BitSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

private const val MAX_DATABASE_MIB = 256
private const val MAX_DATABASE_BYTES = MAX_DATABASE_MIB * 1024 * 1024

// Reference data only. No looked-up IPs or results are written here.
internal enum class NetworkDatabase(val title: String, private val filename: String) {
    COUNTRY("Country", "country.mmdb"),
    ASN("Network operator (ASN)", "asn.mmdb"),
    CITY("City and region", "city.mmdb");

    fun file(directory: File) = File(directory, filename)

    fun install(directory: File, source: InputStream, beforeCommit: (Mmdb) -> Unit = {}) {
        val temp = File(directory, "$filename.part")
        try {
            source.buffered().use { input ->
                input.mark(2)
                val compressed = input.read() == 0x1f && input.read() == 0x8b
                input.reset()
                val bytes = if (compressed) GZIPInputStream(input) else input
                bytes.use {
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var left = MAX_DATABASE_BYTES
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val n = bytes.read(buffer)
                            if (n < 0) break
                            left -= n
                            require(left >= 0)
                            output.write(buffer, 0, n)
                        }
                        output.fd.sync()
                    }
                }
            }
            val parsed = Mmdb(temp, this)
            require(parsed.find(null) != null)
            beforeCommit(parsed)
            check(temp.renameTo(file(directory)))
        } finally {
            temp.delete()
        }
    }
}

internal data class NetworkRecord(
    val provider: String, val epoch: Long, val size: Long,
    val country: String?, val asn: Long?, val organization: String, val bundled: Boolean = false,
    val region: String = "", val city: String = "", val latitude: Double? = null,
    val longitude: Double? = null, val radiusKm: Long? = null, val registeredCountry: String? = null,
    val timeZone: String = "", val cityData: Boolean = false,
)

private fun Any?.clean() = (this as? String)?.take(256)?.filterNot {
    it.isISOControl() || it.category == CharCategory.FORMAT
}?.trim().orEmpty()

private fun Any?.areaName(): String {
    val names = (this as? Map<*, *>)?.get("names") as? Map<*, *> ?: return ""
    return (names[Locale.getDefault().language] ?: names["en"] ?: names.values.firstOrNull()).clean()
}

private fun Any?.code(): String? =
    ((this as? Map<*, *>)?.get("iso_code") as? String)?.takeIf { it in countryCodes }

internal data class NetworkOwnerRecord(val name: String, val number: String)

// Lookups read just one branch. Only an explicit operator or ASN search walks the tree.
// File format v2, https://maxmind.github.io/MaxMind-DB/
internal class Mmdb(source: File, expected: NetworkDatabase, private val bundled: Boolean = false) {
    private val data = source.inputStream().channel.use { channel ->
        val size = channel.size()
        require(size in 1..MAX_DATABASE_BYTES.toLong())
        channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
    }
    // Maps are read-only and replaced atomically. Cache shared records by
    // database offset, never by looked-up addresses.
    private val codes = ConcurrentHashMap<Long, String>()
    private val owners = ConcurrentHashMap<Long, NetworkOwnerRecord>()
    val cityData: Boolean
    private val marker = byteArrayOf(0xab.toByte(), 0xcd.toByte(), 0xef.toByte()) + "MaxMind.com".encodeToByteArray()
    private val end: Long
    private val nodes: Long
    private val bits: Int
    private val width: Int
    private val treeBytes: Long
    val provider: String
    val epoch: Long

    init {
        val length = data.limit().toLong()
        val tail = ByteArray(minOf(length.toInt(), 128 * 1024))
        data.duplicate().apply { position(data.limit() - tail.size); get(tail) }
        val index = (tail.size - marker.size downTo 0).first {
            tail[it] == marker[0] && marker.indices.all { i -> tail[it + i] == marker[i] }
        }
        end = length - tail.size + index
        val metaStart = end + marker.size
        val metadata = Decoder(data.duplicate(), metaStart, length).record(metaStart)
        require(metadata["binary_format_major_version"] == 2L)
        nodes = metadata["node_count"] as Long
        bits = when (metadata["ip_version"]) { 4L -> 32; 6L -> 128; else -> error("Unknown IP version") }
        width = when (metadata["record_size"]) { 24L -> 6; 28L -> 7; 32L -> 8; else -> error("Unknown tree format") }
        require(nodes in 1..end / width)
        treeBytes = nodes * width
        require(treeBytes + 16 < end)
        require((0..15).all { data.get(treeBytes.toInt() + it) == 0.toByte() })
        val type = metadata["database_type"] as String
        cityData = type.contains("city", true)
        require(when (expected) {
            NetworkDatabase.COUNTRY -> type.contains("country", true) || type.contains("city", true)
            NetworkDatabase.ASN -> type.contains("asn", true)
            NetworkDatabase.CITY -> cityData
        })
        provider = when {
            type.startsWith("DBIP", true) || type.startsWith("DB-IP", true) -> "DB-IP.com"
            type.startsWith("GeoLite2") || type.startsWith("GeoIP2") -> "MaxMind"
            else -> "Imported MMDB"
        }
        epoch = (metadata["build_epoch"] as Long).also { require(it in 0..253402300799L) }
    }

    fun read(ip: ByteArray?): NetworkRecord {
        val row = ip?.let(::find)
        val location = row?.get("location") as? Map<*, *>
        val regions = row?.get("subdivisions") as? List<*>
        return NetworkRecord(provider, epoch, data.limit().toLong(), row?.get("country").code(),
            (row?.get("autonomous_system_number") as? Long)?.takeIf { it in 1..0xffffffffL },
            row?.get("autonomous_system_organization").clean(), bundled,
            regions?.map { it.areaName() }?.filter(String::isNotBlank)?.joinToString().orEmpty(),
            row?.get("city").areaName(), (location?.get("latitude") as? Double)?.takeIf { it in -90.0..90.0 },
            (location?.get("longitude") as? Double)?.takeIf { it in -180.0..180.0 },
            (location?.get("accuracy_radius") as? Long)?.takeIf { it > 0 },
            row?.get("registered_country").code(), location?.get("time_zone").clean(), cityData)
    }

    fun networkOwner(ip: ByteArray): NetworkOwnerRecord {
        val pos = position(ip) ?: return NetworkOwnerRecord("?", "?")
        owners[pos]?.let { return it }
        val owner = decodeOwner(pos)
        if (owners.size < 4096) owners.putIfAbsent(pos, owner)
        return owner
    }

    private fun decodeOwner(pos: Long): NetworkOwnerRecord {
        val row = decode(pos)
        val number = (row["autonomous_system_number"] as? Long)?.takeIf { it in 1..0xffffffffL }
        return NetworkOwnerRecord(row["autonomous_system_organization"].clean().ifEmpty { "?" },
            number?.toString() ?: "?")
    }

    fun country(ip: ByteArray): String {
        val pos = position(ip) ?: return ""
        codes[pos]?.let { return it }
        val code = decode(pos)["country"].code().orEmpty()
        if (codes.size < 4096) codes.putIfAbsent(pos, code)
        return code
    }

    fun find(ip: ByteArray?) = position(ip)?.let(::decode)

    fun prefixLength(ip: ByteArray): Int? {
        var prefix: Int? = null
        position(ip) { prefix = it }
        return prefix
    }

    private fun decode(position: Long) = Decoder(data.duplicate(), treeBytes + 16, end).record(position)

    // A null address follows the first nonempty branch for import validation.
    private inline fun position(ip: ByteArray?, prefix: (Int) -> Unit = {}): Long? {
        require(ip == null || ip.size == 4 || ip.size == 16)
        val padding = bits - (ip?.size ?: 0) * 8
        if (padding < 0) return null
        var offset = 0L
        repeat(bits) { i ->
            val node = (offset * width).toInt()
            val right = ip != null && i >= padding && (ip[(i - padding) / 8].toInt() and (128 shr (i % 8))) != 0
            offset = node.link(right)
            if (ip == null && offset == nodes) offset = node.link(true)
            if (offset == nodes) return null
            if (offset > nodes) {
                prefix(maxOf(0, i + 1 - padding))
                return treeBytes + offset - nodes
            }
        }
        error("Invalid network prefix")
    }

    // A record can serve thousands of prefixes. Decode it once per search
    // without filling the live policy cache or collecting a reverse index.
    fun searchNetworks(
        checkActive: () -> Unit, matches: (NetworkOwnerRecord) -> Boolean,
        found: (ByteArray, Int) -> Unit,
    ) {
        val rejected = BitSet((end - treeBytes).toInt())
        val accepted = mutableSetOf<Int>()
        var visited = 0L
        val limit = nodes * 6 + 1
        fun visit(link: Long, bytes: ByteArray, depth: Int) {
            require(++visited <= limit) // Reject pathological trees with repeated subtrees.
            if (visited % 1024 == 0L) checkActive()
            if (link == nodes) return
            if (bytes.size == 16 && depth >= 32 && !bytes.publicIP()) return
            if (link > nodes) {
                val index = (link - nodes).toInt()
                require(index in 16 until (end - treeBytes).toInt())
                if (rejected[index]) return
                if (index !in accepted) {
                    if (!matches(decodeOwner(treeBytes + index))) {
                        rejected.set(index)
                        return
                    }
                    if (accepted.size < 4096) accepted += index
                }
                found(bytes, depth)
                return
            }
            require(depth < bytes.size * 8)
            val node = (link * width).toInt()
            visit(node.link(false), bytes, depth + 1)
            val i = depth / 8
            val saved = bytes[i]
            bytes[i] = (saved.toInt() or (128 shr (depth % 8))).toByte()
            visit(node.link(true), bytes, depth + 1)
            bytes[i] = saved
        }
        // IPv6 files store IPv4 below ::/96. Walk that branch once as IPv4
        // and limit the IPv6 pass to the global unicast space used in Activity.
        var root = 0L
        if (bits == 128) repeat(96) { if (root < nodes) root = (root * width).toInt().link(false) }
        visit(root, ByteArray(4), 0)
        if (bits == 128) visit(0, ByteArray(16), 0)
    }

    private fun Int.link(right: Boolean): Long {
        val bytes = width / 2
        val first = this + if (right) width - bytes else 0
        // For 28-bit records the high nibbles share the middle byte.
        val middle = data.get(this + 3).toInt() and 255
        var value = when {
            width != 7 -> 0L
            right -> (middle and 15).toLong()
            else -> (middle shr 4).toLong()
        }
        repeat(bytes) { value = (value shl 8) or (data.get(first + it).toLong() and 255L) }
        return value
    }
}

// Bound work across the whole record including repeated pointers and cycles.
private class Decoder(private val file: ByteBuffer, private val start: Long, private val end: Long) {
    private var values = 4096
    private var payload = 256 * 1024

    fun record(at: Long): Map<*, *> {
        require(at in start until end)
        file.position(at.toInt())
        return value(0) as Map<*, *>
    }

    private fun number(bytes: Int): Long {
        require(bytes <= 8 && file.position() + bytes <= end)
        var value = 0L
        repeat(bytes) { value = (value shl 8) or (file.get().toLong() and 255) }
        return value
    }

    private fun value(depth: Int): Any? {
        require(depth < 32 && --values >= 0)
        val control = number(1).toInt()
        val type = if (control < 32) 7 + number(1).toInt() else control shr 5
        val field = control and 31
        if (type == 1) {
            val bytes = 1 + (field shr 3)
            val high = if (bytes == 4) 0L else (field and 7).toLong() shl (8 * bytes)
            val bias = when (bytes) { 2 -> 2048; 3 -> 526336; else -> 0 }
            val target = start + bias + high + number(bytes)
            require(target in start until end)
            val resume = file.position()
            file.position(target.toInt())
            return value(depth + 1).also { file.position(resume) }
        }
        val size = when (field) {
            29 -> 29 + number(1).toInt()
            30 -> 285 + number(2).toInt()
            31 -> 65821 + number(3).toInt()
            else -> field
        }
        when (type) {
            7 -> return buildMap<String, Any?> {
                repeat(size) {
                    val key = value(depth + 1) as String
                    put(key, value(depth + 1))
                }
            }
            11 -> { require(size <= values); return List(size) { value(depth + 1) } }
            14 -> { require(size <= 1); return null }
            5, 6, 9 -> return number(size)
        }
        payload -= size
        require(payload >= 0 && file.position() + size <= end)
        if (type == 2) return ByteArray(size).also { file.get(it) }.decodeToString(throwOnInvalidSequence = true)
        if (type == 3) { require(size == 8); return file.double }
        if (type == 15) { require(size == 4); return file.float.toDouble() }
        require(type == 4 || type == 8 || type == 10)
        file.position(file.position() + size)
        return null
    }
}
