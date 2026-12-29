package com.lunanet.app

import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private val serviceTypes = linkedMapOf(
    "_smb._tcp" to "SMB file sharing", "_nfs._tcp" to "NFS file sharing",
    "_http._tcp" to "Web (HTTP)", "_https._tcp" to "Secure web (HTTPS)",
    "_ssh._tcp" to "SSH", "_sftp-ssh._tcp" to "SFTP",
    "_ipp._tcp" to "Printers (IPP)", "_ipps._tcp" to "Secure printers (IPPS)",
    "_airplay._tcp" to "AirPlay", "_googlecast._tcp" to "Google Cast", "" to "Custom type",
)

internal data class LanEdit(val device: Doc?, val suggestion: Doc?)

@Composable
internal fun LocalServiceBrowser(app: NetApplication, cfg: Doc, profile: Doc, close: () -> Unit) {
    var edit by rememberMenuState<LanEdit?>(null, profile.id)
    var selected by rememberMenuState("", profile.id)
    Sheet("Local services", close) {
        if (Build.VERSION.SDK_INT < 33)
            return@Sheet Caption("Choosing a specific network for service discovery requires Android 13 or later.")
        val phase by app.phase.collectAsStateWithLifecycle()
        val policy by app.appliedPolicy.collectAsStateWithLifecycle()
        var resumed by remember { mutableStateOf(false) }
        LifecycleResumeEffect(Unit) {
            resumed = true
            onPauseOrDispose { resumed = false }
        }
        if (!resumed) return@Sheet
        if (profile.optBoolean("noDirect")) return@Sheet Caption("This profile blocks traffic outside the VPN.")
        if (app.localNetworkDenied()) {
            Caption("Local network access is required to find services advertised nearby.")
            LocalNetworkAccess(app)
            return@Sheet
        }
        key(profile, policy, phase, cfg.optJSONArray("protections")) {
            val allowed by produceState<Boolean?>(null) {
                value = withContext(Dispatchers.IO) {
                    val settings = profile.localToolSettings(cfg)
                    try { Native.request("discoveryAllowed", doc("settings" to settings)).optBoolean("allowed") }
                    catch (_: InvalidSettings) { false }
                }
            }
            when (allowed) {
                null -> DelayedProgress()
                false -> Caption("Local service discovery is unavailable under the current network protections.")
                true -> {
                    val links by produceState(emptyList<ServiceLan>()) {
                        app.connectivity.serviceNetworks().catch { emit(emptyList()) }.collect { value = it }
                    }
                    LocalServiceSearch(cfg, links, deviceEnvironment(app, cfg), app::serviceListings, app::resolveLocalService) {
                        if (it.suggestion == null) selected = it.device?.id.orEmpty() else edit = it
                    }
                }
            }
        }
    }
    edit?.let { action ->
        fun saved(id: String) {
            edit = null
            selected = id
        }
        if (action.device == null) {
            SavedDeviceEditor(app, cfg, profile, onSaved = ::saved, suggestion = action.suggestion) { edit = null }
        } else {
            DeviceServiceEditor(app, cfg, profile, action.device, suggestion = action.suggestion,
                onSaved = { saved(action.device.id) }) { edit = null }
        }
    }
    cfg.rows("devices").firstOrNull { it.id == selected }?.let {
        SavedDeviceDetails(app, cfg, profile, it) { selected = "" }
    }
}

@RequiresApi(33)
@Composable
internal fun LocalServiceSearch(
    cfg: Doc, links: List<ServiceLan>, env: Doc,
    discover: (ServiceLan, String) -> Flow<ServiceListings>,
    resolve: suspend (ServiceLan, String, NsdServiceInfo) -> ServiceEndpoint?,
    save: (LanEdit) -> Unit,
) {
    var preferred by remember { mutableStateOf("") }
    var choice by remember { mutableStateOf(serviceTypes.keys.first()) }
    var custom by remember { mutableStateOf("") }
    val type = if (choice.isNotEmpty()) choice else serviceType(custom)
    val lan = links.find { it.id == preferred } ?: links.singleOrNull()?.takeIf { preferred.isEmpty() }
    if (links.isEmpty()) return Caption("Connect to Wi-Fi or Ethernet to browse local services.")
    Panel {
        if (links.size == 1 && lan != null) Line("Local network", lan.label)
        else Pick("Local network", preferred, links.associate { it.id to it.label },
            placeholder = if (lan == null) "Choose a network" else null) { preferred = it }
        HorizontalDivider()
        Pick("Service type", choice, serviceTypes) { choice = it }
        if (choice.isEmpty()) Field("DNS-SD type", custom, placeholder = "e.g. _music._udp") { custom = it }
    }
    if (type == null) return Caption("Use a service name followed by ._tcp or ._udp, such as _music._udp.")
    if (lan == null) return
    key(lan, type) {
        BrowseServiceType(cfg, env, lan, type, discover, resolve, save)
    }
}

@RequiresApi(33)
@Composable
private fun BrowseServiceType(
    cfg: Doc, env: Doc, lan: ServiceLan, type: String,
    discover: (ServiceLan, String) -> Flow<ServiceListings>,
    resolve: suspend (ServiceLan, String, NsdServiceInfo) -> ServiceEndpoint?,
    save: (LanEdit) -> Unit,
) {
    val owner = LocalActivity.current as? LifecycleOwner ?: LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var listings by remember { mutableStateOf<ServiceListings?>(null) }
    fun stop() {
        job?.cancel()
        job = null
        listings = null
    }
    LifecycleResumeEffect(lan, type, lifecycleOwner = owner) {
        onPauseOrDispose { stop() }
    }
    if (job == null) {
        Caption("Ask for $type over the selected local network, outside the VPN. Only services that advertise themselves can appear.")
        MainButton("Browse services", icon = Icons.Outlined.Search) {
            if (job != null || owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@MainButton
            job = scope.launch {
                try {
                    discover(lan, type).collect { listings = it }
                } catch (_: RuntimeException) {
                    ensureActive()
                }
                if (isActive) listings = ServiceListings(failed = true)
            }
        }
        return
    }
    val current = listings
    MainButton(if (current?.failed == true) "Back to setup" else "Stop browsing", onClick = ::stop)
    if (current == null) return DelayedProgress()
    if (current.failed) return RuleWarning("Android couldn’t browse services on this network. Check local access and try again.")
    if (current.services.isEmpty()) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return Caption("Waiting for $type advertisements…")
    }
    Caption("Tap a service to ask for its IP addresses and port. Check the device before saving. Advertised names can be misleading.")
    if (current.limited) Caption("Showing up to 128 services.")
    var selected by rememberTransientMenuState<NsdServiceInfo?>(null, lan)
    Panel {
        CaptureList {
            items(current.services.keys.sortedWith(String.CASE_INSENSITIVE_ORDER), key = { it }) { name ->
                Line(name, onClick = { selected = current.services[name] })
            }
        }
    }
    selected?.let { item ->
        val name = item.serviceName
        Sheet("Advertised service", { selected = null }) {
            DetailField("Service", name)
            DetailField("Network", lan.label)
            DetailField("Type", type)
            if (current.services[name] !== item) return@Sheet Caption("This service is no longer advertised.")
            key(item) {
                var waiting by remember { mutableStateOf(true) }
                var endpoint by remember { mutableStateOf<ServiceEndpoint?>(null) }
                LifecycleResumeEffect(item, lifecycleOwner = owner) {
                    val lookup = scope.launch {
                        if (job?.isActive != true) return@launch
                        endpoint = try { withTimeoutOrNull(10_000) { resolve(lan, type, item) } }
                            catch (_: RuntimeException) { ensureActive(); null }
                        waiting = false
                    }
                    onPauseOrDispose { lookup.cancel() }
                }
                val answer = endpoint
                when {
                    waiting -> DelayedProgress()
                    answer == null -> Caption("No address or port available. Close this page and try again.")
                    else -> AdvertisedEndpoint(cfg, env, lan, name, type, answer) {
                        stop()
                        save(it)
                    }
                }
            }
        }
    }
}

@Composable
private fun AdvertisedEndpoint(
    cfg: Doc, env: Doc, lan: ServiceLan, name: String, type: String, endpoint: ServiceEndpoint, save: (LanEdit) -> Unit,
) {
    val protocol = type.substringAfter("._")
    val port = endpoint.port
    Panel {
        DetailField("Port", "${protocol.uppercase()} $port")
        for (ip in endpoint.addresses) CopyAddress("IP address", ip)
    }
    val addresses = endpoint.addresses.filter(lan::canSave)
    if (addresses.isEmpty()) return Caption("Only private addresses on this network can be saved. Link-local addresses can change between connections.")
    var address by remember(addresses) { mutableStateOf(addresses.first()) }
    if (addresses.size > 1) Panel { Pick("Address to save", address, addresses.associateWith { it }) { address = it } }
    val existing = remember(cfg, address) { SavedPeers(cfg).find("lan", listOf(address)) }
    val saved = existing?.rows("services")?.find { it.optInt("port") == port && it.text("protocol") == protocol }
    val label = type.substringBefore('.').removePrefix("_").uppercase()
    val service = if (port == 53) null else doc("id" to newId(), "name" to label, "port" to port, "protocol" to protocol)
    when {
        existing == null -> {
            Caption("Use $address as the local path. Review its network restriction before saving. The IP can change.")
            if (service == null) Caption("Port 53 is reserved for DNS. Only the device can be saved.")
            MainButton("Save device") {
                var draft = doc("id" to newId(), "name" to name.trim(), "route" to "lan", "ip" to address)
                if (lan.wifi) {
                    val wifi = env.text("ssid").takeIf { env.text("handle") == lan.id && it != UNKNOWN_WIFI_NAME }.orEmpty()
                    draft = draft.withDeviceWifiNames(listOf(wifi))
                }
                if (service != null) draft = draft.replace("services", service)
                save(LanEdit(null, draft))
            }
        }
        saved != null || service == null -> {
            Caption(if (saved == null) "Port 53 is reserved for DNS." else "${existing.name} already has this service saved as ${saved.name}.")
            MainButton("View saved device") { save(LanEdit(existing, null)) }
        }
        else -> {
            val path = existing.devicePaths().first { it.text("route") == "lan" }
            Caption("${existing.name} uses $address on ${path.deviceWifiLabel(cfg)}. Add this service only if this is the same device.")
            MainButton("Add service to ${existing.name}") { save(LanEdit(existing, service)) }
        }
    }
}
