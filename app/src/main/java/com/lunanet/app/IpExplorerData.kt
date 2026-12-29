package com.lunanet.app

import android.net.InetAddresses
import java.math.BigInteger

internal fun explorerTarget(input: String): ReportSubject? {
    val text = input.trim()
    if (text.isEmpty() || text.length > 256) return null
    SubnetIp.parse(text)?.let { return ReportSubject(HistoryField.IP, it.address) }
    val digits = text.uppercase().removePrefix("AS").trim()
    if (digits.all { it in '0'..'9' }) {
        val number = digits.toLongOrNull()?.takeIf { it in 1..0xffffffffL } ?: return null
        return ReportSubject(HistoryField.ASN, "AS$number")
    }
    if (':' in text || text.length < 2 || text.none(Char::isLetter)) return null
    return ReportSubject(HistoryField.OPERATOR, text)
}

internal class ExplorerRanges {
    private val prefixes = mutableListOf<Subnet>()
    val sample: List<Subnet> get() = prefixes
    var count = 0
        private set

    fun add(bytes: ByteArray, prefix: Int) {
        count++
        if (prefixes.size < 50) prefixes += Subnet(SubnetIp(bytes.size * 8, BigInteger(1, bytes)), prefix)
    }
}

internal class ExplorerNetworks(val provider: String) {
    var publicAddress = true
    var prefix: Subnet? = null
    val related = linkedSetOf<ReportSubject>()
    val ipv4 = ExplorerRanges()
    val ipv6 = ExplorerRanges()

    fun include(owner: NetworkOwnerRecord, except: HistoryField?) {
        if (except != HistoryField.ASN && owner.number != "?") related += ReportSubject(HistoryField.ASN, "AS${owner.number}")
        if (except != HistoryField.OPERATOR && owner.name != "?") related += ReportSubject(HistoryField.OPERATOR, owner.name)
    }
}

// Operator searches initially return names. Once the user picks one, the same
// exact spelling is used for database ranges, Activity and the rule draft.
internal fun Mmdb.explore(target: ReportSubject, suggestions: Boolean, checkActive: () -> Unit): ExplorerNetworks {
    val result = ExplorerNetworks(provider)
    if (target.field == HistoryField.IP) {
        val bytes = InetAddresses.parseNumericAddress(target.value).address
        result.publicAddress = bytes.publicIP()
        if (result.publicAddress) prefixLength(bytes)?.let {
            result.prefix = Subnet(SubnetIp(bytes.size * 8, BigInteger(1, bytes)), it)
            result.include(networkOwner(bytes), null)
        }
        return result
    }
    val asn = target.value.removePrefix("AS")
    searchNetworks(checkActive, matches = { owner ->
        if (suggestions) {
            if (result.related.size < 101 && owner.name.contains(target.value, ignoreCase = true)) {
                result.include(owner, HistoryField.ASN)
            }
            false
        } else {
            val matched = if (target.field == HistoryField.ASN) owner.number == asn else owner.name == target.value
            if (matched && result.related.size < 101) result.include(owner, target.field)
            matched
        }
    }, found = { bytes, prefix ->
        (if (bytes.size == 4) result.ipv4 else result.ipv6).add(bytes, prefix)
    })
    return result
}

internal data class ExplorerGroup(
    val field: HistoryField, val count: Int, val top: List<HistoryGroup>,
)

internal data class ExplorerActivity(val query: HistoryQuery, val total: TrafficSummary, val groups: List<ExplorerGroup>)

internal fun ReportSubject.explorerActivity(
    rows: List<HistoryEntry>, inputs: HistoryScan, checkActive: () -> Unit,
): ExplorerActivity {
    val connections = query.withKind(HistoryFilter.CONNECTIONS)
    val total = TrafficSummary()
    val groups = linkedMapOf<HistoryField, MutableMap<String, TrafficSummary>>()
    val window = requireNotNull(connections.window(inputs.now, inputs.zone))
    connections.forEachMatch(rows, inputs, window, checkActive) { entry ->
        total.add(entry)
        fun index(field: HistoryField, value: String) {
            if (field in connections.exact || value.isBlank() && field != HistoryField.APP) return
            val group = groups.getOrPut(field) { mutableMapOf() }
            group.getOrPut(value) { TrafficSummary() }.add(entry)
        }
        index(HistoryField.IP, entry.ip)
        index(HistoryField.DOMAIN, entry.domain)
        index(HistoryField.APP, entry.app)
    }
    return ExplorerActivity(connections, total, groups.map { (field, counts) ->
        val items = counts.asSequence().map { HistoryGroup(it.key, it.value, null) }
        ExplorerGroup(field, counts.size, items.leaders(HistoryOrder.BYTES, checkActive))
    })
}
