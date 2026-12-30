package com.lunanet.app

import android.net.InetAddresses
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneId

internal enum class HistoryField(val title: String, val detailed: Boolean = false, val source: DatabaseSource? = null) {
    ROW("Records"), APP("App"), DESTINATION("Destination", true), IP("IP", true), DOMAIN("Domain", true),
    DEVICE("Saved device", true), DEVICE_SERVICE("Saved service", true),
    DEVICE_PATH("Device path", true), DEVICE_IP("Device IP", true), VIRTUAL_IP("Virtual IP", true),
    DEVICE_RESULT("Device response", true),
    COUNTRY("Country", true), CATEGORY("Category", true), COMPANY("Company", true), SERVICE("Service", true),
    TUNNEL("Route"), PROVIDER("Provider"), NETWORK("Network"), SSID("Wi-Fi name", true),
    PHASE("App activity"), DAY("Day"), RULE("Rule", true), PROTECTION("Global protection", true), LIST("Blocklist", true),
    PORT("Port", true), PROTOCOL("Transport", true), APPLICATION_PROTOCOL("Application protocol", true),
    NAME_SOURCE("Name source", true), STATUS("Status", true), TYPE("Type", true), DNS_RESPONSE("DNS response", true),
    PROFILE("Profile", true), DIRECT_STATE("Outside the VPN", true), DIRECT_REASON("Route selection", true),
    DIRECT_IP("IP outside the VPN", true),
    DNS_PATH("DNS route", true), DNS_RESOLVER("DNS server", true), DNS_TRANSPORT("DNS transport", true),
    DNS_SOURCE("DNS choice", true), DNS_RULE("DNS rule", true), DNS_ATTEMPT("DNS retry or backup", true),
    OPERATOR("Network operator", true, DatabaseSource.ASN), ASN("AS number", true, DatabaseSource.ASN),
    CITY("City", true, DatabaseSource.CITY), REGION("Region", true, DatabaseSource.CITY),
    GHOSTERY_SERVICE("Ghostery service", true, DatabaseSource.GHOSTERY),
    GHOSTERY_OWNER("Ghostery company", true, DatabaseSource.GHOSTERY),
    GHOSTERY_CATEGORY("Ghostery category", true, DatabaseSource.GHOSTERY),
    RADAR_SAMPLE("Tracker Radar sample", true, DatabaseSource.RADAR),
    RADAR_OWNER("Tracker Radar company", true, DatabaseSource.RADAR),
    RADAR_CATEGORY("Tracker Radar category", true, DatabaseSource.RADAR),
    RADAR_FINGERPRINT("Tracker Radar fingerprinting", true, DatabaseSource.RADAR),
    RADAR_COOKIES("Tracker Radar cookies", true, DatabaseSource.RADAR);

    val usesCatalog get() = this == CATEGORY || this == COMPANY || this == SERVICE

    fun value(entry: HistoryEntry, zone: ZoneId, match: DomainMatch? = null, country: String = "",
        data: ActivityValues? = null, scan: HistoryScan? = null): String = with(entry) {
        when (this@HistoryField) {
            ROW -> id
            APP -> app
            DESTINATION -> destination
            IP -> ip
            DOMAIN -> domain
            DEVICE -> device?.id.orEmpty()
            DEVICE_SERVICE -> device?.serviceKey.orEmpty()
            DEVICE_PATH -> device?.pathKey.orEmpty()
            DEVICE_IP -> device?.ip.orEmpty()
            VIRTUAL_IP -> device?.virtual.orEmpty()
            DEVICE_RESULT -> deviceObservation?.name.orEmpty()
            COUNTRY -> country
            CATEGORY -> match?.category?.title ?: unmatchedName
            COMPANY -> match?.company ?: unmatchedName
            SERVICE -> match?.service ?: unmatchedName
            TUNNEL -> connection
            PROVIDER -> provider
            NETWORK -> network
            SSID -> ssid
            PHASE -> when (background) {
                true -> "Background"
                false -> "Foreground"
                null -> ""
            }
            DAY -> Instant.ofEpochMilli(time).atZone(zone).toLocalDate().toString()
            RULE -> rule
            LIST -> list
            PORT -> if (destPort == 0) "" else destPort.toString()
            PROTOCOL -> protocol
            APPLICATION_PROTOCOL -> applicationProtocol
            NAME_SOURCE -> nameSource
            STATUS -> status
            TYPE -> if (dns) HistoryFilter.DNS.title else HistoryFilter.CONNECTIONS.title
            DNS_RESPONSE -> dnsResponse?.name.orEmpty()
            PROFILE, PROTECTION, DIRECT_STATE, DIRECT_REASON, DIRECT_IP, DNS_PATH, DNS_RESOLVER, DNS_TRANSPORT, DNS_SOURCE, DNS_RULE,
            DNS_ATTEMPT -> (scan?.routes ?: RouteEvidence()).value(entry, this@HistoryField)
            else -> data?.value(this@HistoryField, entry).orEmpty()
        }
    }
}

internal const val UNCLASSIFIED = "Unclassified"
private val HistoryEntry.unmatchedName get() = if (domain.isBlank()) "" else UNCLASSIFIED

internal enum class HistoryOrder(val title: String) {
    RECENT("Newest first"), BYTES("Most data used"), SENT("Most uploaded"), RECEIVED("Most downloaded"),
    COUNT("Most events"), BLOCKED("Most blocked"), FAILED("Most failed"), DURATION("Longest duration")
}

internal enum class HistoryTab(val title: String) {
    APPS("Apps"), STATUS("Status"), NETWORK("Networks"), COUNTRY("Country"), TYPE("Type"), PERIOD("Time period"),
    CATEGORY("Category"), DNS_RESPONSE("DNS response"), DNS_PROTECTION("DNS protection"),
    GROUP("Group by"), SORT("Sort by"), PHASE("App activity"), ROUTE("Route"), CAPTURE("Capture"),
    TRANSPORT("Transport"), PACKETS("Packets"), NAME("Connection name"), IP_VERSION("IP version"), DATABASE("Domain databases"),
    ADDRESS("Destination address"), FAILOVER("Failover"), TRANSFER("Data transferred"),
}

internal enum class HistoryFilter(val title: String, val detailed: Boolean = false, val source: DatabaseSource? = null) {
    WIFI("Wi-Fi"), MOBILE("Mobile data"), ETHERNET("Ethernet"), BACKGROUND("Background"),
    FOREGROUND("Foreground"), DIRECT("No VPN"), DNS("DNS lookups", true), CONNECTIONS("Other connections", true),
    DNS_WARNING("Warnings", true), DNS_REFUSAL("Blocked answers", true), DNS_EXCEPTION("Exceptions used", true),
    CAPTURED("Captured data", true), ACTIVE("Active now", true), BLOCKED("Blocked", true),
    FAILED("Failed", true), ALLOWED("Allowed", true), TCP("TCP", true), UDP("UDP", true),
    PACKETS("Saved packets", true), OBSERVED("From connection", true), INFERRED("DNS match", true),
    IP_ONLY("IP only", true), IPV4("IPv4", true), IPV6("IPv6", true),
    ADGUARD("AdGuard CompaniesDB", true), GHOSTERY("Ghostery TrackerDB", true, DatabaseSource.GHOSTERY),
    RADAR("DuckDuckGo Tracker Radar", true, DatabaseSource.RADAR),
    DIRECT_PUBLIC("Public IPs without VPN", true), LAN("Local addresses", true), PUBLIC("Public addresses", true),
    BACKUP("Backup used", true), UPLOAD("Has uploads"), DOWNLOAD("Has downloads");

    val category: HistoryTab get() = when (this) {
        WIFI, MOBILE, ETHERNET -> HistoryTab.NETWORK
        FOREGROUND, BACKGROUND -> HistoryTab.PHASE
        DIRECT, DIRECT_PUBLIC -> HistoryTab.ROUTE
        LAN, PUBLIC -> HistoryTab.ADDRESS
        BACKUP -> HistoryTab.FAILOVER
        UPLOAD, DOWNLOAD -> HistoryTab.TRANSFER
        DNS_WARNING, DNS_REFUSAL, DNS_EXCEPTION -> HistoryTab.DNS_PROTECTION
        DNS, CONNECTIONS -> HistoryTab.TYPE
        CAPTURED -> HistoryTab.CAPTURE
        ACTIVE, BLOCKED, FAILED, ALLOWED -> HistoryTab.STATUS
        TCP, UDP -> HistoryTab.TRANSPORT
        OBSERVED, INFERRED, IP_ONLY -> HistoryTab.NAME
        IPV4, IPV6 -> HistoryTab.IP_VERSION
        PACKETS -> HistoryTab.PACKETS
        ADGUARD, GHOSTERY, RADAR -> HistoryTab.DATABASE
    }

    fun matches(row: HistoryEntry, match: DomainMatch? = null, data: ActivityValues? = null) = when (this) {
        WIFI -> row.network == "wifi"
        MOBILE -> row.network == "mobile"
        ETHERNET -> row.network == "ethernet"
        BACKGROUND -> row.background == true
        FOREGROUND -> row.background == false
        DIRECT -> row.route == "direct" || row.route == "lan"
        DIRECT_PUBLIC -> row.route == "direct" && (row.status == "active" || row.status == "closed" ||
            row.stoppedByBudget || row.refusedAnswer || row.dns && row.detailFields("budgetQuerySent")?.optBoolean("budgetQuerySent") == true) &&
            row.destinationAddress()?.address?.publicIP() == true
        LAN -> row.destinationAddress()?.localAddress() == true
        PUBLIC -> row.destinationAddress()?.address?.publicIP() == true
        BACKUP -> row.detailFields("backupUsed")?.optBoolean("backupUsed") == true
        UPLOAD -> row.up > 0
        DOWNLOAD -> row.down > 0
        DNS_WARNING -> row.dnsChecks().any { it.text("action") == "warn" }
        DNS_REFUSAL -> row.refusedAnswer
        DNS_EXCEPTION -> row.dnsChecks().any { it.text("action") == "except" }
        DNS -> row.dns
        CONNECTIONS -> !row.dns
        CAPTURED -> row.hasPayload
        ACTIVE -> row.status == "active"
        BLOCKED -> row.status == "blocked"
        FAILED -> row.status == "failed"
        ALLOWED -> row.status == "active" || row.status == "closed"
        TCP -> row.protocol == "tcp"
        UDP -> row.protocol == "udp"
        PACKETS -> row.hasPackets
        OBSERVED -> row.observed
        INFERRED -> row.inferred
        IP_ONLY -> !row.dns && row.domain.isBlank() && row.ip.isNotBlank()
        IPV4 -> row.ip.isNotBlank() && ':' !in row.ip
        IPV6 -> ':' in row.ip
        ADGUARD -> match != null
        GHOSTERY, RADAR -> row.domain.isNotBlank() && data?.listed(requireNotNull(source), row.domain) == true
    }
}

internal fun HistoryEntry.detailFields(key: String = ""): Doc? {
    val text = diagnostics
    return if (text.isEmpty() || key !in text) null else try { Doc(text) } catch (_: org.json.JSONException) { null }
}

internal fun InetAddress.localAddress() = isSiteLocalAddress || isLinkLocalAddress || isMCLinkLocal ||
    (address.size == 16 && (address[0].toInt() and 0xfe) == 0xfc)

// System DNS reaches Luna at a synthetic IP. Only the recorded upstream
// resolver can establish whether the lookup went to a public or LAN address.
internal fun HistoryEntry.destinationAddress(address: String? = null) = numericIP(
    address ?: if (dns) detailFields("dnsResolver")?.text("dnsResolver").orEmpty() else device?.ip ?: ip
)?.let(InetAddresses::parseNumericAddress)
