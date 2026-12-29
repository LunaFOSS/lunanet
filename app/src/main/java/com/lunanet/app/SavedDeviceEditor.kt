package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal fun Doc.checkSavedDevice(id: String, original: Doc?) {
    if (rows("devices").firstOrNull { it.id == id } !== original)
        throw InvalidSettings("This device changed. Open it again to review the latest settings.")
}

@Composable
internal fun SavedDeviceEditor(
    app: NetApplication, cfg: Doc, p: Doc, existing: Doc? = null, peerRoute: String = "", peer: Doc? = null,
    onSaved: (String) -> Unit, onRemoved: () -> Unit = {}, suggestion: Doc? = null, close: () -> Unit,
) {
    val original = retain { existing }
    val env = deviceEnvironment(app, cfg)
    val links by app.links.collectAsStateWithLifecycle()
    var draft by retain {
        mutableStateOf(original ?: suggestion ?: doc(
            "id" to newId(),
            "name" to peer?.text("Name")?.substringBefore('.'),
            "ip" to peer?.values("IPs")?.firstOrNull(),
            "route" to peerRoute.ifBlank { if (cfg.connections.isEmpty()) "lan" else "" },
        ))
    }
    var activate by retain { mutableStateOf(emptyMap<String, Int>()) }
    val paths = remember(draft) { draft.devicePaths() }
    val routes = paths.map { it.text("route") }
    val ip = draft.text("ip")
    val validIP = deviceAddress(ip) != null
    val oldAlias = original?.text("virtual").orEmpty()
    val useOld = oldAlias.isNotBlank() && original != null && draft.sharesDeviceEndpoint(original)
    val ipv6 = ':' in ip
    var manual by retain { mutableStateOf(false) }
    var custom by retain { mutableStateOf("") }
    // Keep the suggestion stable through status polls. Validate against
    // live routes while editing and check again on the settings worker.
    val automatic by key(cfg, env, routes, useOld, validIP, ipv6) {
        produceState<String?>(null) {
            value = when {
                useOld -> oldAlias
                !validIP -> ""
                else -> withContext(Dispatchers.Default) { cfg.suggestVirtual(ip, env, links, routes) }
            }
        }
    }
    val address = if (manual) custom else automatic.orEmpty()
    val updated = remember(draft, address) {
        draft.change("virtual" to address, "name" to draft.name.trim(), "hostname" to draft.text("hostname").trim())
    }
    val validation by produceState<Pair<Doc, String?>?>(null, cfg, updated, env, links) {
        value = updated to withContext(Dispatchers.Default) { cfg.deviceProblem(updated, env, links) }
    }
    val checked = validation?.takeIf { it.first === updated }
    val issue = checked?.second
    val retire = original != null && validIP && address.isNotEmpty() &&
        virtualAddress(oldAlias) != virtualAddress(address)
    fun set(field: String, value: String) { draft = draft.change(field to value) }
    Sheet(if (original == null) "Add device" else "Edit device", close) {
        PageColumns(first = {
            Field("Device name", draft.name, placeholder = "e.g. Home NAS") { set("name", it) }
            suggestion?.rows("services")?.singleOrNull()?.let { item ->
                Toggle("Include ${item.name}", "${item.text("protocol").uppercase()} · Port ${item.optInt("port")}",
                    draft.has("services")) { include ->
                    draft = draft.change("services" to suggestion.optJSONArray("services").takeIf { include })
                }
            }
            Field("Hostname (optional)", draft.text("hostname"), placeholder = "e.g. nas or nas.home", trailingIcon = {
                HelpButton("Using a hostname") {
                    Line("On this phone", "Luna answers standard DNS lookups for this exact name with the virtual IP in all profiles.")
                    Line("Private DNS", "If an app uses its own encrypted DNS, use the virtual IP instead.")
                }
            }) { set("hostname", it.trim()) }
            DevicePathsEditor(app, cfg, p, paths, peerRoute, peer, env) { edited, label ->
                draft = draft.withDevicePaths(edited).change("name" to draft.name.ifBlank { label.substringBefore('.') })
            }
            InactiveConnections(cfg, p, routes, activate) { activate = it }
        }, second = {
            Disclosure("Virtual IP", when {
                address.isNotEmpty() -> address
                validIP && automatic == null -> "Choosing an address…"
                else -> "Automatic"
            }) {
                Caption("Use this IP in your apps while Luna is on. Luna only uses paths you’ve added for this device.")
                Toggle("Choose my own IP", "", manual) {
                    manual = it
                    if (it && custom.isEmpty()) custom = automatic.orEmpty()
                }
                if (manual) Field("Virtual IP address", custom,
                    placeholder = if (ipv6) "e.g. fd91:7573:2::1" else "e.g. 198.18.0.1") { custom = it.trim() }
                else if (address.isNotEmpty()) DetailField("Address", address)
            }
            if (retire) RuleWarning("Luna will block $oldAlias permanently. Update apps and rules that use it.")
            else if (original != null && useOld && checked != null && issue == null) {
                updated.accessChange(original, cfg)?.let { Caption(it) }
            }
            if (original?.has("wake") == true && validIP && !useOld)
                RuleWarning("All device addresses changed. Saving will clear Wake-on-LAN settings for the old device.")
            if (validIP && !manual && automatic == "") RuleWarning("No free virtual IP found. Choose an address under Virtual IP.")
            else if (issue != null && (paths.size > 1 || ip.isNotEmpty() && routes.first().isNotEmpty()) && draft.name.isNotBlank() &&
                (automatic != null || manual)) RuleWarning(issue)
            val requested = activate
            PolicySubmit(app, p, { onSaved(updated.id) }, checked != null && issue == null, "Save device", previewRulesIn = null) { current ->
                current.checkSavedDevice(updated.id, original)
                current.deviceProblem(updated, app.network(), app.links.value)?.let { throw InvalidSettings(it) }
                val next = current.saveDevice(updated)
                if (requested.keys.any { it in routes }) next.updateProfile(p.id) { it.connectChosen(requested, routes) } else next
            }
            if (original != null) RemoveDeviceItem(app, "device",
                "Remove ${original.name} and its saved services? Luna will keep $oldAlias blocked. Activity and rules stay in place.",
                onRemoved) { current ->
                current.checkSavedDevice(original.id, original)
                current.removeDevice(original.id)
            }
        })
    }
}

private fun Doc.accessChange(original: Doc, cfg: Doc): String? {
    val before = original.devicePaths()
    val added = devicePaths().filter { path -> before.none { it.sameDevicePath(path) } }
    if (added.isEmpty()) return null
    val local = added.firstOrNull { it.text("route") == "lan" }
    val address = text("hostname").ifEmpty { text("virtual") }
    if (local == null) return "Apps using $address can use the new paths in any profile that enables these networks."
    val wifi = local.deviceWifiLabel(cfg)
    return "Apps using $address can reach ${local.text("ip")} outside the VPN on $wifi. This change applies to all profiles."
}

@Composable
internal fun DeviceServiceEditor(
    app: NetApplication, cfg: Doc, p: Doc, device: Doc,
    service: Doc? = null, onSaved: (() -> Unit)? = null, suggestion: Doc? = null, close: () -> Unit,
) {
    val original = retain { device }
    val initial = service ?: suggestion
    var name by retain { mutableStateOf(initial?.name.orEmpty()) }
    var protocol by retain { mutableStateOf(initial?.text("protocol") ?: "tcp") }
    var port by retain { mutableStateOf(initial?.text("port").orEmpty()) }
    val id = retain { service?.id ?: newId() }
    val updated = original.replace("services", doc("id" to id, "name" to name.trim(),
        "protocol" to protocol, "port" to (port.toIntOrNull() ?: 0)))
    val problem = cfg.deviceProblem(updated)
    val finish = onSaved ?: close
    Sheet(if (service == null) "Add service" else "Edit service", close) {
        Caption(joinFields(original.name, original.text("hostname"), original.text("virtual")))
        Field("Service name", name, placeholder = "e.g. Jellyfin") { name = it }
        OutlinedTextField(port, { port = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Port") },
            placeholder = { Text("e.g. 8096") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Pick("Protocol", protocol, ruleProtocols - "") { protocol = it }
        if (problem != null && name.isNotBlank() && port.isNotEmpty()) RuleWarning(problem)
        PolicySubmit(app, p, finish, problem == null, "Save service", previewRulesIn = null) { current ->
            current.checkSavedDevice(original.id, original)
            current.saveDevice(updated)
        }
        if (service != null) RemoveDeviceItem(app, "service",
            "Remove ${service.name} from ${original.name}? Existing rules stay in place.", finish) { current ->
            current.checkSavedDevice(original.id, original)
            current.saveDevice(original.without("services", service.id))
        }
    }
}

@Composable
internal fun RemoveDeviceItem(app: NetApplication, kind: String, message: String, close: () -> Unit, edit: (Doc) -> Doc) {
    var confirm by rememberMenuState(false)
    var saving by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    if (issue.isNotEmpty()) RuleWarning(issue)
    TextButton(onClick = { confirm = true }, enabled = !saving) {
        Text("Remove $kind", color = MaterialTheme.colorScheme.error)
    }
    if (confirm) DecisionDialog("Remove $kind?", message, "Remove", { confirm = false }) {
        confirm = false
        saving = true
        app.save(onSaved = { if (scope.isActive) close() }, onError = {
            if (scope.isActive) {
                issue = it
                saving = false
            }
        }, edit = edit)
    }
}
