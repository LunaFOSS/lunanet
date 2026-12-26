package com.lunanet.app

import android.net.Uri
import java.util.zip.ZipInputStream

private const val MAX_FILES = 500
private const val MAX_CONFIG_BYTES = 128 * 1024
private const val MAX_BATCH_BYTES = 8_000_000

internal class ConfigBatch {
    private var bytes = 0
    private var count = 0

    private fun countEntry(size: Int) {
        bytes += size
        if (++count > MAX_FILES || bytes > MAX_BATCH_BYTES) throw InvalidSettings("Batch too large")
    }

    fun read(name: String, raw: ByteArray, consume: (String, String) -> Unit) {
        fun add(filename: String, data: ByteArray) {
            val label = filename.substringBeforeLast(".").ifBlank { "WireGuard" }
            consume(label, data.decodeToString().removePrefix("\uFEFF"))
        }
        if (!name.endsWith(".zip", true)) {
            countEntry(raw.size)
            add(name, raw)
            return
        }
        ZipInputStream(raw.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                // Count skipped entries against the expanded limit too.
                val data = zip.bounded(MAX_CONFIG_BYTES)
                countEntry(data.size)
                val leaf = entry.name.substringAfterLast('/').substringAfterLast('\\')
                if (!entry.isDirectory && leaf.endsWith(".conf", true)) add(leaf, data)
            }
        }
    }
}

internal fun imported(name: String, config: String, info: Doc): Doc {
    val parts = name.split("-", "_", " ", ".")
    val location = parts.firstOrNull { it.length == 2 && it.all(Char::isLetter) && !it.equals("wg", true) }
    val provider = when {
        name.contains("proton", true) || config.contains("protonvpn", true) || config.contains("NetShield", true) -> "Proton VPN"
        name.contains("mullvad", true) || name.matches(Regex("(?i)[a-z]{2}-[a-z]{3}-wg-.*")) -> "Mullvad"
        else -> ""
    }
    val city = parts.getOrNull(1)?.takeIf { it.length == 3 && it.all(Char::isLetter) }.orEmpty()
    return info.change("kind" to "wg", "config" to config, "provider" to provider, "name" to name,
        "country" to location?.uppercase().orEmpty(), "city" to city, "id" to newId())
}

internal fun NetApplication.importServers(uris: List<Uri>, profile: String, onAdded: (List<Doc>) -> Unit) {
    if (!importing.compareAndSet(false, true)) return
    var rejected = 0
    var duplicates = 0
    val added = mutableListOf<Doc>()
    save(onSaved = {
        onAdded(added)
        error.value = buildList {
            add(if (added.size == 1) "Saved ${added.first().name}" else "Saved ${added.size} VPNs")
            if (duplicates > 0) add("$duplicates already saved")
            if (rejected > 0) add("$rejected unreadable or unsupported")
        }.joinToString(" · ")
    }) { cfg ->
        if (uris.size > MAX_FILES) throw InvalidSettings("Choose up to $MAX_FILES files at a time.")
        val seen = cfg.connections.map { it.text("config") }.toMutableSet()
        val batch = ConfigBatch()
        for (uri in uris) {
            try {
                val name = fileName(uri)
                val bytes = readDocument(uri, if (name.endsWith(".zip", true)) MAX_BATCH_BYTES else MAX_CONFIG_BYTES)
                batch.read(name, bytes) { label, data ->
                    if (!seen.add(data)) duplicates++
                    else try {
                        added += imported(label, data, Native.request("parse", doc("text" to data)))
                    } catch (_: InvalidSettings) { rejected++ }
                }
            } catch (e: InvalidSettings) { throw e }
            catch (_: Exception) { rejected++ }
        }
        if (added.isEmpty()) throw InvalidSettings(
            if (duplicates > 0 && rejected == 0) "Already saved. Open Network to choose this VPN."
            else "No usable WireGuard files. Choose a .conf file or a ZIP from your VPN provider."
        )
        cfg.afterImport(cfg.profiles.first { it.id == profile }, added, !serviceStarted)
    }.invokeOnCompletion { importing.value = false }
}
