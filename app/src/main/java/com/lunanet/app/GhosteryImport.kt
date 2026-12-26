package com.lunanet.app

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipEntry

private val ghosteryPath = Regex("""([^/]+/)?db/(categories|organizations|patterns)/([^/]+)\.eno""")

// TrackerDB's ENO files use simple fields, | continuations and paired
// --- blocks. Only the domains block describes a whole hostname. Filters
// can depend on a path, request type or exception that Luna cannot verify.
private class GhosterySpec(text: String) {
    private val fields = mutableMapOf<String, String>()
    val domains = mutableListOf<String>()
    val name: String

    init {
        var block = ""
        var last = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                block.isNotEmpty() -> {
                    if (line == block) block = ""
                    else if (block == "--- domains") trackerHost(line)?.let(domains::add)
                }
                line.startsWith("--- ") -> {
                    block = line
                    last = ""
                }
                line.startsWith('|') -> {
                    if (last == "description" && get(last).length < 2048) {
                        fields[last] = (get(last) + " " + line.drop(1).trim()).take(2048)
                    }
                }
                line == "archived" || line.startsWith('>') -> last = ""
                else -> {
                    last = line.substringBefore(':', "").trim()
                    require(last.isNotEmpty() && last !in fields && fields.size < 64)
                    fields[last] = line.substringAfter(':').trim().take(2048)
                }
            }
        }
        require(block.isEmpty())
        name = get("name")
        require(name.isNotBlank() && name.length <= 256)
    }

    operator fun get(field: String): String = fields[field].orEmpty()
}

internal fun readGhostery(archive: File): Map<String, TrackerInfo> = withTrackerZip(archive) { zip ->
    require(zip.size() in 1..24_000)
    val bySection = mutableMapOf<String, MutableMap<String, ZipEntry>>()
    var prefix: String? = null
    var remaining = 12L * 1024 * 1024
    for (entry in zip.entries()) {
        val (root, section, id) = ghosteryPath.matchEntire(entry.name)?.destructured ?: continue
        require(prefix == null || prefix == root)
        prefix = root
        require(entry.size in 1..remaining && id.length <= 256)
        remaining -= entry.size
        val files = bySection.getOrPut(section) { mutableMapOf() }
        require(files.put(id, entry) == null)
    }

    fun spec(file: ZipEntry) = zip.readTrackerEntry(file, 64 * 1024) {
        val bytes = ByteArray(file.size.toInt())
        DataInputStream(it).readFully(bytes)
        GhosterySpec(bytes.decodeToString(throwOnInvalidSequence = true))
    }
    val categories = requireNotNull(bySection["categories"]).mapValues { spec(it.value).name }
    val owners = bySection["organizations"].orEmpty().mapValues {
        val item = spec(it.value)
        TrackerInfo(owner = item.name, description = item["description"], privacyPolicy = trackerPolicy(item["privacy_policy_url"]))
    }
    val results = mutableMapOf<String, TrackerInfo>()
    for (file in requireNotNull(bySection["patterns"]).values) {
        val item = spec(file)
        if (item.domains.isEmpty()) continue
        val org = item["organization"]
        val owner = if (org.isEmpty()) TrackerInfo() else requireNotNull(owners[org])
        val info = owner.copy(service = item.name, category = requireNotNull(categories[item["category"]]))
        for (host in item.domains) {
            require(results.size < 40_000)
            require(results.put(host, info) == null)
        }
    }
    require(results.isNotEmpty())
    results
}
