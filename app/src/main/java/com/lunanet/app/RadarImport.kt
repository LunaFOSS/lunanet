package com.lunanet.app

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.FilterReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException

private const val MAX_RADAR_RECORD = 48 shl 20
private val radarPath = Regex("""([^/]+/)?domains/([A-Z]{2})/([^/]+)\.json""")

private class RadarSample {
    val domains = HashMap<String, TrackerInfo>()
    var expanded = 0L
    var characters = 0
}

internal class MissingRadarSamples(val codes: Set<String>) : IllegalArgumentException()

// Match names before opening entries. Regional samples can contain different
// observations for the same domain, even in a single edition.
internal fun readRadar(
    archive: File, regions: Set<String>, progress: (String) -> Unit = {},
): Map<String, Map<String, TrackerInfo>> = withTrackerZip(archive) { zip ->
    require(regions.isNotEmpty() && radarRegions.containsAll(regions))
    val samples = regions.associateWith { RadarSample() }
    var prefix: String? = null
    var count = 0
    var expanded = 0L
    var characters = 0
    for (entry in zip.entries()) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val (root, region, name) = radarPath.matchEntire(entry.name)?.destructured ?: continue
        val sample = samples[region] ?: continue
        require(root != "./" && root != "../" && '\\' !in root && (prefix == null || prefix == root))
        prefix = root
        // Tracker Radar also lists IP literals and malformed hostnames.
        val host = trackerHost(name) ?: continue
        require(host !in sample.domains && sample.domains.size < 40_000 && count < 100_000)
        require(entry.size in 1..MAX_RADAR_RECORD.toLong())
        sample.expanded += entry.size
        expanded += entry.size
        require(sample.expanded <= (768L shl 20) && expanded <= (1536L shl 20))
        if (sample.domains.isEmpty()) progress(region)
        val info = zip.readTrackerEntry(entry, MAX_RADAR_RECORD) { input ->
            JsonReader(RadarReader(input)).readDomain(host)
        }
        val length = host.length + info.owner.length + info.category.length + info.privacyPolicy.length
        sample.characters += length
        characters += length
        require(sample.characters <= (8 shl 20) && characters <= (12 shl 20))
        sample.domains[host] = info
        count++
    }
    val missing = samples.filterValues { it.domains.isEmpty() }.keys
    if (missing.isNotEmpty()) throw MissingRadarSamples(missing)
    samples.mapValues { it.value.domains }
}

// Some individual domains have tens of MiB of resource data. JsonReader can
// stream past these arrays, but has no nesting or token size limits of its own.
private class RadarReader(input: InputStream) : FilterReader(InputStreamReader(input, Charsets.UTF_8.newDecoder())) {
    private var depth = 0
    private var span = 0
    private var quoted = false
    private var escaped = false

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val n = super.read(buffer, offset, length)
        for (i in offset until offset + n) {
            val c = buffer[i]
            require(++span <= (1 shl 20))
            when {
                escaped -> escaped = false
                quoted && c == '\\' -> escaped = true
                c == '"' -> { quoted = !quoted; span = 0 }
                quoted -> Unit
                c == '[' || c == '{' -> require(++depth <= 64)
                c == ']' || c == '}' -> depth--
                c == ',' || c == ':' -> span = 0
            }
        }
        return n
    }
}

private fun JsonReader.label(): String {
    require(peek() == JsonToken.STRING)
    return nextString().also { require(it.length <= 256) }
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim()
}

private fun JsonReader.metric(): Double {
    require(peek() == JsonToken.NUMBER)
    return nextDouble().also { require(it in 0.0..1.0) }
}

private fun JsonReader.readDomain(host: String): TrackerInfo {
    var domain: String? = null
    var owner = ""
    var shortName = ""
    var policy = ""
    var prevalence: Double? = null
    var fingerprinting: Int? = null
    var cookies: Double? = null
    val categories = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    beginObject()
    while (hasNext()) {
        val key = nextName()
        require(key.length <= 128 && seen.size < 128 && seen.add(key))
        when (key) {
            "domain" -> {
                require(peek() == JsonToken.STRING)
                domain = trackerHost(nextString())
            }
            "owner" -> {
                beginObject()
                while (hasNext()) {
                    when (nextName()) {
                        "name" -> owner = label()
                        "displayName" -> shortName = label()
                        "privacyPolicy" -> if (peek() == JsonToken.STRING) policy = trackerPolicy(nextString()) else skipValue()
                        else -> skipValue()
                    }
                }
                endObject()
            }
            "categories" -> {
                beginArray()
                while (hasNext()) {
                    require(categories.size < 32)
                    categories += label()
                }
                endArray()
            }
            "prevalence" -> prevalence = metric()
            "cookies" -> cookies = metric()
            "fingerprinting" -> {
                require(peek() == JsonToken.NUMBER)
                fingerprinting = nextInt().also { require(it in 0..3) }
            }
            else -> skipValue()
        }
    }
    endObject()
    require(peek() == JsonToken.END_DOCUMENT && domain == host)
    require(prevalence != null && cookies != null && fingerprinting != null)
    return TrackerInfo(owner = owner.ifBlank { shortName }, category = categories.distinct().joinToString(),
        prevalence = prevalence, cookies = cookies, fingerprinting = fingerprinting, privacyPolicy = policy)
}
