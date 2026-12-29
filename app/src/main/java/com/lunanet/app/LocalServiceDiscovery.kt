package com.lunanet.app

import android.content.Context
import android.net.*
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.InetAddress
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*

private val servicePattern = Regex("_[a-z0-9][a-z0-9-]{0,14}\\._(tcp|udp)")
internal fun serviceType(input: String): String? {
    val type = input.trim().lowercase().removeSuffix(".")
    if (!servicePattern.matches(type)) return null
    val name = type.substringBefore('.')
    return type.takeIf { name.any { it in 'a'..'z' } && "--" !in name && !name.endsWith('-') }
}

internal data class ServiceLan(
    val network: Network, val wifi: Boolean, val name: String, val addresses: List<InetAddress>, val routes: List<IpPrefix>,
) {
    val id get() = network.networkHandle.toString()
    val label get() = joinFields(if (wifi) "Wi-Fi" else "Ethernet", name, addresses.firstOrNull()?.hostAddress.orEmpty())

    fun canSave(ip: String): Boolean {
        val address = deviceAddress(ip) ?: return false
        if (!address.localAddress() || address in addresses || virtualAddress(ip) != null) return false
        val route = routes.filter { it.contains(address) }.maxByOrNull { it.prefixLength } ?: return false
        if (address.address.size != 4 || route.prefixLength >= 31) return true
        val subnet = Subnet.parse("$ip/${route.prefixLength}") ?: return false
        return subnet.ip != subnet.first && subnet.ip != subnet.last
    }
}

@RequiresApi(33)
private fun serviceLan(network: Network, caps: NetworkCapabilities, link: LinkProperties): ServiceLan? {
    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
    val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    if (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return null
    val addresses = link.linkAddresses.map { it.address }
    val routes = link.routes.filter { !it.hasGateway() && it.type == RouteInfo.RTN_UNICAST && it.destination.prefixLength > 1 }
    return ServiceLan(network, wifi, link.interfaceName.orEmpty(), addresses, routes.map { it.destination })
}

// Observe existing physical links without asking Android to bring up a connection.
@RequiresApi(33)
internal fun ConnectivityManager.serviceNetworks(): Flow<List<ServiceLan>> = callbackFlow {
    val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
    val caps = mutableMapOf<Network, NetworkCapabilities>()
    val links = mutableMapOf<Network, LinkProperties>()
    fun publish() {
        trySend(links.mapNotNull { (network, link) -> caps[network]?.let { serviceLan(network, it, link) } })
    }
    val observer = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            caps[network] = capabilities
            publish()
        }
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            links[network] = link
            publish()
        }
        override fun onLost(network: Network) {
            caps.remove(network)
            links.remove(network)
            publish()
        }
    }
    registerNetworkCallback(request, observer)
    awaitClose { runCatching { unregisterNetworkCallback(observer) } }
}.conflate().distinctUntilChanged()

internal data class ServiceListings(
    val services: Map<String, NsdServiceInfo> = emptyMap(), val limited: Boolean = false, val failed: Boolean = false,
)
internal data class ServiceEndpoint(val addresses: List<String>, val port: Int)

@RequiresApi(33)
internal fun NsdServiceInfo.onLan(lan: ServiceLan, type: String): Boolean {
    val advertised = serviceType.orEmpty().lowercase().removePrefix(".").removeSuffix(".").removeSuffix(".local")
    return network == lan.network && advertised == type &&
        !serviceName.isNullOrBlank() && serviceName.length <= 100 &&
        serviceName.none { it.isISOControl() || it.category == CharCategory.FORMAT }
}

@RequiresApi(33)
internal fun Context.serviceListings(lan: ServiceLan, type: String): Flow<ServiceListings> = callbackFlow {
    val nsd = checkNotNull(getSystemService(NsdManager::class.java))
    val listings = linkedMapOf<String, NsdServiceInfo>()
    var limited = false
    val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) { trySend(ServiceListings(listings.toMap(), limited)) }
        override fun onDiscoveryStopped(serviceType: String) { close() }
        override fun onStartDiscoveryFailed(serviceType: String, code: Int) { close() }
        override fun onStopDiscoveryFailed(serviceType: String, code: Int) { close() }
        override fun onServiceFound(info: NsdServiceInfo) {
            if (!info.onLan(lan, type) || info.serviceName in listings) return
            if (listings.size < 128) listings[info.serviceName] = info
            else {
                if (limited) return
                limited = true
            }
            trySend(ServiceListings(listings.toMap(), limited))
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            if (info.onLan(lan, type) && listings.remove(info.serviceName) != null)
                trySend(ServiceListings(listings.toMap(), limited))
        }
    }
    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, lan.network, mainExecutor, listener)
    awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
}.conflate()

// Android 13 has a one-shot resolver with no cancellation API. A closed channel
// drops its late result. Newer releases let us unsubscribe on the first answer.
@RequiresApi(33)
@Suppress("DEPRECATION")
internal suspend fun Context.resolveLocalService(lan: ServiceLan, type: String, item: NsdServiceInfo): ServiceEndpoint? =
    callbackFlow<ServiceEndpoint> {
        if (!item.onLan(lan, type)) {
            close()
            return@callbackFlow
        }
        val nsd = checkNotNull(getSystemService(NsdManager::class.java))
        fun publish(info: NsdServiceInfo) {
            if (!info.onLan(lan, type) || info.serviceName != item.serviceName || info.port !in 1..65535) return
            val ips = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
            val names = ips.mapNotNull { it.hostAddress }.distinct().take(16)
            if (names.isNotEmpty()) trySend(ServiceEndpoint(names, info.port))
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val updates = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(info: NsdServiceInfo) = publish(info)
                override fun onServiceLost() { close() }
                override fun onServiceInfoCallbackRegistrationFailed(code: Int) { close() }
                override fun onServiceInfoCallbackUnregistered() { close() }
            }
            nsd.registerServiceInfoCallback(item, mainExecutor, updates)
            awaitClose { runCatching { nsd.unregisterServiceInfoCallback(updates) } }
        } else {
            nsd.resolveService(item, mainExecutor, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) { close() }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    publish(info)
                    close()
                }
            })
            awaitClose {}
        }
    }.firstOrNull()
