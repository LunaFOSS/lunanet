package com.lunanet.app

import java.io.DataOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile

private const val MAC_FORMAT = "luna-mac-1"
private const val MAX_ASSIGNMENTS = 150_000
private val registryWidths = mapOf("MA-L" to 6, "MA-M" to 7, "MA-S" to 9, "IAB" to 9)
private val csvHeader = listOf("Registry", "Assignment", "Organization Name", "Organization Address")

internal data class MacVendor(val registry: String, val prefix: String, val organization: String)

internal fun macDigits(raw: String): String? {
    val value = raw.trim()
    if (value.length !in 6..17) return null
    val separator = value.firstOrNull { it in ":-." }
    val groups = if (separator == null) listOf(value) else value.split(separator)
    if (separator != null && groups.any { it.length != if (separator == '.') 4 else 2 }) return null
    val digits = groups.joinToString("")
    if (digits.length !in registryWidths.values && digits.length != 12) return null
    if (!digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return digits.uppercase()
}

internal fun macCaution(digits: String): String? {
    val octet = digits.take(2).toInt(16)
    return when {
        digits == "000000000000" -> "Unspecified address."
        digits == "FFFFFFFFFFFF" -> "Broadcast address."
        octet and 1 != 0 -> "Multicast addresses identify groups. No device vendor can be inferred."
        octet and 2 != 0 -> "Locally administered address. It may be randomized, so a vendor match would be unreliable."
        else -> null
    }
}

// IEEE publishes CSV with quoted commas and doubled quotes. Bound the current
// row even if an imported file ends midway through a quoted field.
private fun File.readRegistries(record: (List<String>) -> Unit) {
    InputStreamReader(inputStream(), Charsets.UTF_8.newDecoder()).use { reader ->
        val chunk = CharArray(16_384)
        val row = ArrayList<String>(4)
        val cell = StringBuilder()
        var quoted = false
        var quoteClosed = false
        fun finishField() {
            require(row.size < 4)
            row += cell.toString()
            cell.setLength(0)
            quoteClosed = false
        }
        fun finishRow() {
            if (row.isEmpty() && cell.isEmpty() && !quoteClosed) return
            finishField()
            require(row.size == 4)
            record(row)
            row.clear()
        }
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val n = reader.read(chunk)
            if (n < 0) break
            for (i in 0 until n) {
                val c = chunk[i]
                when {
                    quoted && c == '"' -> { quoted = false; quoteClosed = true }
                    quoted -> cell.append(c)
                    c == ',' -> finishField()
                    c == '\n' || c == '\r' -> finishRow()
                    c == '"' -> {
                        if (quoteClosed) cell.append(c) else require(cell.isEmpty())
                        quoted = true
                        quoteClosed = false
                    }
                    else -> { require(!quoteClosed); cell.append(c) }
                }
                require(cell.length <= 4096)
            }
        }
        require(!quoted)
        finishRow()
    }
}

private fun readAssignments(source: File, download: Boolean): Map<String, MacVendor> {
    val registries = mutableSetOf<String>()
    val records = mutableMapOf<String, MacVendor>()
    var headers = 0
    var count = 0
    var hasRows = false
    source.readRegistries { row ->
        val registry = row[0].removePrefix("\uFEFF")
        if (registry == "Registry") {
            require(row.drop(1) == csvHeader.drop(1) && (headers == 0 || hasRows))
            headers++
            hasRows = false
        } else {
            count++
            require(headers > 0 && count <= MAX_ASSIGNMENTS)
            val prefix = requireNotNull(macDigits(row[1]))
            require(prefix.length == registryWidths[registry])
            val name = row[2].filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim()
            require(name.length in 1..512)
            registries += registry
            hasRows = true
            // A few legacy assignments have multiple registered owners.
            val old = records[prefix]
            val names = if (old == null) name else {
                require(old.registry == registry && old.organization.length < 2048)
                old.organization + "\n" + name
            }
            records[prefix] = MacVendor(registry, prefix, names)
        }
    }
    require(hasRows && (!download || headers == 4 && registries == registryWidths.keys))
    return records
}

// Read one prefix with a bounded binary search. Never load the full vendor
// table into memory on startup or retain a history of searched addresses.
internal class MacVendorIndex(private val file: File) {
    fun install(source: File, download: Boolean, beforeCommit: () -> Unit) {
        val records = readAssignments(source, download)
        val temp = File(file.parentFile, file.name + ".part")
        try {
            temp.outputStream().use { raw ->
                val out = DataOutputStream(raw.buffered())
                out.writeUTF(MAC_FORMAT)
                out.writeInt(records.size)
                val table = out.size()
                val offsets = IntArray(records.size)
                repeat(records.size) { out.writeInt(0) }
                for ((i, prefix) in records.keys.sorted().withIndex()) {
                    if (i % 128 == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
                    offsets[i] = out.size()
                    val entry = records.getValue(prefix)
                    out.writeUTF(prefix)
                    out.writeUTF(entry.registry)
                    out.writeUTF(entry.organization)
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

    private fun RandomAccessFile.header(): Int {
        require(readUTF() == MAC_FORMAT)
        val count = readInt()
        require(count in 1..MAX_ASSIGNMENTS && filePointer + count * 4 < length())
        return count
    }

    fun count() = RandomAccessFile(file, "r").use { it.header() }

    fun lookup(address: String): MacVendor? {
        val digits = macDigits(address) ?: return null
        if (macCaution(digits) != null) return null
        RandomAccessFile(file, "r").use { input ->
            val count = input.header()
            val table = input.filePointer
            for (width in intArrayOf(9, 7, 6)) {
                if (digits.length < width) continue
                val target = digits.take(width)
                var start = 0
                var end = count
                while (start < end) {
                    val mid = (start + end) / 2
                    input.seek(table + mid * 4)
                    input.seek(input.readInt().toLong())
                    val prefix = input.readUTF()
                    when {
                        prefix < target -> start = mid + 1
                        prefix > target -> end = mid
                        else -> return MacVendor(input.readUTF(), prefix, input.readUTF())
                    }
                }
            }
        }
        return null
    }
}
