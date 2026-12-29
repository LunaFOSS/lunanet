package com.lunanet.app

import android.net.InetAddresses
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
private fun networkRecords(ip: String): Map<NetworkDatabase, NetworkRecord?> {
    val databases = ipDatabases()
    return key(ip, databases) {
        produceState<Map<NetworkDatabase, NetworkRecord?>>(emptyMap()) {
            value = withContext(Dispatchers.IO) {
                val address = run {
                    val numeric = numericIP(ip) ?: return@withContext emptyMap()
                    InetAddresses.parseNumericAddress(numeric).address.takeIf { it.publicIP() }
                        ?: return@withContext emptyMap()
                }
                NetworkDatabase.entries.associateWith { kind ->
                    try { databases.database(kind)?.read(address) } catch (_: Exception) { null }
                }
            }
        }.value
    }
}

@Composable
internal fun NetworkOwner(ip: String, label: String = "Country", showUnknown: Boolean = false,
    showOperator: Boolean = true) {
    if (ip.isBlank()) return
    val records = networkRecords(ip)
    if (records.isEmpty()) return
    val country = records[NetworkDatabase.COUNTRY]
    val network = records[NetworkDatabase.ASN]
    val name = country?.country?.let(::countryLabel).orEmpty()
    val number = network?.asn?.let { "AS$it" }.orEmpty()
    val operator = network?.organization.orEmpty()
    DetailField(label, name.ifEmpty { if (showUnknown) "Unknown" else "" })
    // The optional city file never supplies the country used by routing.
    val city = records[NetworkDatabase.CITY] ?: country?.takeIf { it.cityData }
    if (city != null) {
        val otherCountry = city.country?.takeIf { it != country?.country }?.let(::countryLabel).orEmpty()
        DetailField("City and region", joinFields(city.city, city.region, otherCountry))
        if (city.latitude != null && city.longitude != null) {
            val point = String.format(Locale.ROOT, "%.4f, %.4f", city.latitude, city.longitude)
            DetailField("Approx. location", joinFields(point, city.radiusKm?.let { "±$it km" }.orEmpty()))
        }
        DetailField("Time zone", city.timeZone)
    }
    (country?.registeredCountry ?: city?.registeredCountry)?.let { DetailField("Registered in", countryLabel(it)) }
    if (showOperator) DetailField("Operator", joinFields(operator, number))
    if (country == null || network == null) HistoryCaption("Offline IP database unavailable")
}

// DNS answers and previously contacted servers may span several countries.
// Decode full city/ASN records only for rows the user chooses to inspect.
@Composable
internal fun AddressLocations(title: String, inputs: List<String>) {
    if (inputs.isEmpty()) return
    val databases = ipDatabases()
    val addresses = key(databases, inputs) {
        produceState<Map<String, String>>(emptyMap()) {
            value = withContext(Dispatchers.IO) {
                inputs.mapNotNull(::numericIP).distinct().associateWith(databases::country)
                    .filterValues { it in countryCodes || it == UNKNOWN_COUNTRY }
            }
        }.value
    }
    if (addresses.isEmpty()) return
    val codes = addresses.values.distinct()
    val summary = codes.take(3).joinToString { countryLabel(it) } +
        if (codes.size > 3) " +${codes.size - 3}" else ""
    Disclosure(title, summary) {
        ScrollList(Modifier.fillMaxWidth().heightIn(max = 310.dp)) {
            items(addresses.keys.toList(), key = { it }) { ip ->
                DetailField("IP", ip)
                NetworkOwner(ip, showUnknown = true)
                HorizontalDivider()
            }
        }
    }
}
