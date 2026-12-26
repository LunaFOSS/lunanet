package com.lunanet.app

import android.net.InetAddresses
import java.io.File
import java.io.IOException

internal interface ActivityValues {
    // An unavailable file must not match the "Unknown" bucket of an installed database.
    fun value(field: HistoryField, entry: HistoryEntry): String?
    fun radar(domain: String): Map<String, TrackerInfo>?
    fun listed(source: DatabaseSource, domain: String): Boolean
}

// One reader per source per query. A live refresh retains hits and misses only
// for addresses and names that were used again during the latest scan.
private class ActivityIndex<T : Any>(open: () -> ((String) -> T?)?) {
    private val lookup by lazy(open)
    private var last: Map<String, T?> = emptyMap()

    inner class Snapshot {
        private val previous = last
        private val current = HashMap<String, T?>(previous.size * 4 / 3 + 1).also { last = it }
        val available get() = lookup != null

        operator fun get(key: String): T? {
            if (key.isBlank()) return null
            current[key]?.let { return it }
            if (key in current) return null
            val result = previous[key] ?: if (key in previous) null else lookup?.invoke(key)
            if (current.size < 32_768) current[key] = result
            return result
        }
    }
}

private class AddressValues(record: NetworkRecord) {
    val asn = record.asn?.let { "AS$it" }.orEmpty()
    val operator = record.organization
    val city = record.city
    val region = record.region
}

private fun IpDatabases.addressIndex(kind: NetworkDatabase) = ActivityIndex<AddressValues> {
    val file = database(kind) ?: return@ActivityIndex null
    { ip ->
        try {
            val address = InetAddresses.parseNumericAddress(ip).address
            if (address.publicIP()) AddressValues(file.read(address)) else null
        } catch (_: RuntimeException) {
            // Invalid address or malformed data for this prefix.
            null
        }
    }
}

// Share publisher data between the list, draft count and value picker.
// The readers contain no activity and are discarded when the files change.
internal class ActivityTrackers(directory: () -> File) {
    private fun <T> reader(open: () -> T) = lazy {
        try { open() }
        catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
    }

    val ghostery by reader { DatabaseSource.GHOSTERY.trackerIndex(directory()).forFiltering() }
    val radar by reader { DatabaseSource.RADAR.trackerIndex(directory()).radarForFiltering() }
}

internal class ActivityLookups(databases: IpDatabases, sources: ActivityTrackers) {
    private val operators = databases.addressIndex(NetworkDatabase.ASN)
    private val cities = databases.addressIndex(NetworkDatabase.CITY)
    private val ghostery = ActivityIndex { sources.ghostery }
    private val radarIndex = ActivityIndex { sources.radar }

    fun snapshot(): ActivityValues = object : ActivityValues {
        private val operator = operators.Snapshot()
        private val location = cities.Snapshot()
        private val ghosteryReports = ghostery.Snapshot()
        private val radarReports = radarIndex.Snapshot()

        override fun radar(domain: String) = if (radarReports.available) radarReports[domain].orEmpty() else null

        override fun listed(source: DatabaseSource, domain: String) = when (source) {
            DatabaseSource.GHOSTERY -> ghosteryReports[domain] != null
            DatabaseSource.RADAR -> !radarReports[domain].isNullOrEmpty()
            else -> false
        }

        override fun value(field: HistoryField, entry: HistoryEntry): String? {
            val source = field.source ?: return null
            if (source == DatabaseSource.ASN || source == DatabaseSource.CITY) {
                val addresses = if (source == DatabaseSource.ASN) operator else location
                if (!addresses.available) return null
                if (entry.dns) return ""
                val address = addresses[entry.ip] ?: return ""
                return when (field) {
                    HistoryField.ASN -> address.asn
                    HistoryField.OPERATOR -> address.operator
                    HistoryField.CITY -> address.city
                    HistoryField.REGION -> address.region
                    else -> null
                }
            }
            if (source == DatabaseSource.RADAR) return radar(entry.domain)?.valuesFor(field, emptyMap())?.joinToString()
            if (!ghosteryReports.available) return null
            val report = ghosteryReports[entry.domain] ?: return ""
            return when (field) {
                HistoryField.GHOSTERY_SERVICE -> report.service
                HistoryField.GHOSTERY_OWNER -> report.owner
                HistoryField.GHOSTERY_CATEGORY -> report.category
                else -> null
            }
        }
    }
}

// Match every Radar condition in one sample. An event may belong to several
// groups, but identical values from different samples count only once.
private fun Map<String, TrackerInfo>.valuesFor(
    field: HistoryField, criteria: Map<HistoryField, String>,
): Set<String> {
    if (isEmpty()) return if (criteria.values.all { it.isEmpty() }) setOf("") else emptySet()
    val result = linkedSetOf<String>()
    for ((code, report) in this) {
        if (criteria.any { (key, expected) ->
            val actual = report.radarValue(key, code)
            actual != expected && !(key == HistoryField.RADAR_CATEGORY && expected in actual.split(", "))
        }) continue
        if (field.source != DatabaseSource.RADAR) return setOf("") // Filter only
        criteria[field]?.let { return setOf(it) }
        val value = report.radarValue(field, code)
        if (field == HistoryField.RADAR_CATEGORY) result.addAll(value.split(", ")) else result.add(value)
    }
    return result
}

private fun TrackerInfo.radarValue(field: HistoryField, code: String) = when (field) {
    HistoryField.RADAR_SAMPLE -> code
    HistoryField.RADAR_OWNER -> owner
    HistoryField.RADAR_CATEGORY -> category
    HistoryField.RADAR_FINGERPRINT -> fingerprinting?.let(::fingerprintingLabel).orEmpty()
    HistoryField.RADAR_COOKIES -> cookies?.let { if (it > 0.0) "Cookies observed" else "None observed" }.orEmpty()
    else -> error("Expected a Tracker Radar field")
}

internal class RadarValues(
    private val data: ActivityValues?, private val field: HistoryField, exact: Map<HistoryField, String>,
) {
    private val criteria = exact.filterKeys { it.source == DatabaseSource.RADAR }
    private val cache = HashMap<String, Set<String>>()

    operator fun get(domain: String) = cache[domain] ?: data?.radar(domain)?.valuesFor(field, criteria).orEmpty()
        .also { if (cache.size < 32_768) cache[domain] = it }
}
