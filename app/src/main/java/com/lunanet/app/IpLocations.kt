package com.lunanet.app

import android.content.Context
import android.net.InetAddresses
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val countryCodes = Locale.getISOCountries().toSet() + "XK"
internal const val UNKNOWN_COUNTRY = "?"
internal const val NON_PUBLIC = "local"
internal const val DNS_ONLY = "dns"

internal fun countryName(code: String): String = when (code) {
    NON_PUBLIC -> "Private or reserved"
    DNS_ONLY -> "DNS lookups"
    UNKNOWN_COUNTRY -> "Unknown country"
    "XK" -> "Kosovo"
    in countryCodes -> Locale.Builder().setRegion(code).build().displayCountry
    else -> "No address"
}

internal fun countryFlag(code: String): String = if (code in countryCodes)
    String(IntArray(2) { 0x1f1e6 + (code[it] - 'A') }, 0, 2) else ""

internal fun countryLabel(code: String): String =
    if (code in countryCodes) countryFlag(code) + " " + countryName(code) else countryName(code)

// Reject non-routable space even if an imported database covers it with a broad
// prefix. Keep in step with publicAddress in the engine.
internal fun ByteArray.publicIP(): Boolean {
    fun octet(i: Int) = this[i].toInt() and 255
    if (size != 4 && size != 16) return false
    val a = octet(0)
    val b = octet(1)
    val c = octet(2)
    if (size == 16) return a in 32..63 && !(a == 32 && (b == 2 ||
        b == 1 && (c <= 1 || c == 13 && octet(3) == 184))) && !(a == 63 && b == 255 && c < 16)
    return when (a) {
        0, 10, 127, in 224..255 -> false
        100 -> b !in 64..127
        169 -> b != 254
        172 -> b !in 16..31
        192 -> !(b == 168 || b == 0 && (c == 0 || c == 2) || b == 88 && c == 99)
        198 -> !(b == 18 || b == 19 || b == 51 && c == 100)
        203 -> b != 0 || c != 113
        else -> true
    }
}

// An endpoint can be a literal address, host:port, [IPv6]:port or a TLS
// resolver with an explicit server name. Hostnames never trigger resolution.
internal fun numericIP(value: String): String? {
    val host = value.substringBefore('#').trim()
    val candidate = when {
        host.startsWith('[') -> host.substringAfter('[').substringBefore(']')
        host.count { it == ':' } == 1 -> host.substringBefore(':')
        else -> host
    }
    return candidate.takeIf { it.isNotEmpty() && '%' !in it && InetAddresses.isNumericAddress(it) }
}

private fun NetworkDatabase.open(context: Context): Mmdb? {
    val custom = file(context.noBackupFilesDir)
    if (custom.isFile) return Mmdb(custom, this)
    if (this == NetworkDatabase.CITY) return null
    val edition = "2026-12"
    val cache = File(context.cacheDir, "dbip-$edition")
    synchronized(this) {
        if (!file(cache).isFile) {
            check(cache.isDirectory || cache.mkdirs())
            // The Android asset merger expands .gz sources and removes the suffix.
            install(cache, context.assets.open("ip/${name.lowercase()}-$edition.mmdb"))
        }
        return Mmdb(file(cache), this, bundled = true)
    }
}

internal class IpDatabases(context: Context) {
    private val files = NetworkDatabase.entries.associateWith { kind ->
        lazy { try { kind.open(context) } catch (_: Exception) { null } }
    }

    fun database(kind: NetworkDatabase): Mmdb? = files.getValue(kind).value

    // A missing record is distinct from a failed database. The native policy
    // callback must propagate failures so affected connections stay blocked.
    fun policyCountry(ip: String): String =
        checkNotNull(database(NetworkDatabase.COUNTRY)).country(InetAddresses.parseNumericAddress(ip).address)

    fun policyNetworkOwner(ip: String): NetworkOwnerRecord {
        val address = InetAddresses.parseNumericAddress(ip).address
        require(address.publicIP())
        return checkNotNull(database(NetworkDatabase.ASN)).networkOwner(address)
    }

    fun country(ip: String): String {
        if (ip.isBlank()) return ""
        val address = try { InetAddresses.parseNumericAddress(ip).address }
        catch (_: IllegalArgumentException) { return "" }
        if (!address.publicIP()) return NON_PUBLIC
        return try { database(NetworkDatabase.COUNTRY)?.country(address).orEmpty().ifEmpty { UNKNOWN_COUNTRY } }
        catch (_: Exception) { UNKNOWN_COUNTRY }
    }
}

@Composable
internal fun ipDatabases(): IpDatabases {
    val app = LocalContext.current.applicationContext as NetApplication
    return app.ipDatabases.collectAsStateWithLifecycle().value
}

@Composable
internal fun rememberCountry(ip: String): String {
    val databases = ipDatabases()
    return key(ip, databases) {
        produceState("") {
            value = withContext(Dispatchers.IO) { databases.country(ip) }
        }.value
    }
}

@Composable
internal fun rememberNetworkOwner(ip: String): NetworkOwnerRecord? {
    val databases = ipDatabases()
    return key(ip, databases) {
        produceState<NetworkOwnerRecord?>(null) {
            value = withContext(Dispatchers.IO) {
                try { databases.policyNetworkOwner(ip) } catch (_: Exception) { null }
            }
        }.value
    }
}
