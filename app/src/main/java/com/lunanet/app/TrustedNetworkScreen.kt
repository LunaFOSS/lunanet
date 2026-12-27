package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray

@Composable
private fun currentWifi(app: NetApplication): Doc {
    val changes = remember(app) {
        flow {
            var previous = ""
            while (true) {
                val snapshot = try { app.network(inspectWifi = true) } catch (_: SecurityException) { doc("network" to "unavailable") }
                val key = snapshot.toString()
                if (key != previous) emit(snapshot)
                previous = key
                delay(2_000)
            }
        }.flowOn(Dispatchers.IO)
    }
    return changes.collectAsStateWithLifecycle(remember { Doc() }, minActiveState = Lifecycle.State.RESUMED).value
}

@Composable
internal fun TrustedNetworkPicker(app: NetApplication, cfg: Doc, value: String, required: Boolean = false, onChange: (String) -> Unit) {
    var manage by rememberMenuState(false)
    val options = remember(cfg, required) {
        (if (required) emptyMap() else mapOf("" to "None")) + cfg.rows(TRUSTED).associate { it.id to it.name } + ("add" to "Manage trusted networks…")
    }
    Pick(if (required) "Network" else "Trusted network", value, options,
        placeholder = "Choose a network".takeIf { required && value.isEmpty() }) { if (it == "add") manage = true else onChange(it) }
    if (value.isNotEmpty()) WifiNameAccess(app, cfg)
    if (manage) TrustedNetworksSheet(app, cfg, { manage = false }) {
        manage = false
        onChange(it)
    }
}

internal fun networkDraft(env: Doc): Doc {
    val draft = doc("id" to newId(), "name" to env.observedValues("ssids").singleOrNull().orEmpty())
    for (field in trustFields.keys) {
        val observed = env.observedValues(field).filter { it.isNotBlank() }
        val values = if (field == "subnets" || field == "gateways") {
            // Prefer one stable IPv4 reading over changing IPv6 prefixes on a dual-stack LAN.
            val usable = observed.filterNot { it.startsWith("fe80:", ignoreCase = true) && field == "subnets" }
            listOfNotNull(usable.firstOrNull { ':' !in it } ?: usable.firstOrNull())
        } else observed
        draft.put(field, JSONArray(values))
    }
    return draft
}

@Composable
internal fun TrustedNetworksSheet(app: NetApplication, cfg: Doc, close: () -> Unit,
    select: ((String) -> Unit)? = null) {
    val env = currentWifi(app)
    val networks = remember(cfg) { cfg.rows(TRUSTED) }
    val readings = remember(networks, env) { networks.associateWith { it.recognize(env) } }
    var editor by rememberMenuState<Doc?>(null)
    val canSave = env.text("network") == "wifi" && env.observedValues("ssids").isNotEmpty()
    Sheet("Trusted networks", close) {
        Panel {
            val matches = readings.filterValues { it.status == "match" }.keys
            val current = when (env.text("network")) {
                "" -> "Checking Wi-Fi…"
                "unavailable" -> "Wi-Fi unavailable"
                "wifi" -> env.text("ssid").ifBlank { "Wi-Fi name unavailable" }
                else -> "No Wi-Fi"
            }
            Line(current,
                if (matches.isNotEmpty()) "Matches " + matches.joinToString { it.name }
                else if (canSave) "Current Wi-Fi" else "", Icons.Outlined.Wifi)
            WifiNameAccess(app, cfg, env)
        }
        if (canSave) MainButton("Save current network", icon = Icons.Outlined.Add) { editor = networkDraft(env) }
        TextButton({ editor = networkDraft(Doc()) }) { Text("Add manually") }
        if (networks.isEmpty()) Caption("Check for your home or work Wi-Fi before using local devices, applying rules or switching profiles.")
        else {
            Section("Saved networks")
            Panel {
                for (entry in networks) {
                    val match = readings.getValue(entry)
                    Line(entry.name, match.reason, if (match.status == "match") Icons.Outlined.CheckCircle else Icons.Outlined.Wifi,
                        { if (select != null) select(entry.id) else editor = entry },
                        action = if (select == null) null else ({
                            CompactAction("Edit ${entry.name}", Icons.Outlined.Edit) { editor = entry }
                        }))
                }
            }
        }
    }
    editor?.let { original ->
        NetworkEditor(app, cfg, original, env, { editor = null }) { id ->
            if (editor === original) {
                editor = null
                if (id != null) select?.invoke(id)
            }
        }
    }
}

@Composable
private fun NetworkEditor(app: NetApplication, cfg: Doc, original: Doc, env: Doc, close: () -> Unit, done: (String?) -> Unit) {
    val saved = retain(original.id) { cfg.rows(TRUSTED).firstOrNull { it.id == original.id } }
    val uses = remember(cfg, original) { cfg.networkUses(original.id) }
    var draft by retain(original.id) { mutableStateOf(original) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var remove by rememberMenuState(false)
    var confirm by rememberMenuState<Doc?>(null)
    fun save(item: Doc?) {
        if (saving) return
        saving = true
        app.save(onSaved = { done(item?.id) }, onError = { error = it; saving = false }) { latest ->
            if (latest.rows(TRUSTED).find { it.id == original.id } !== saved)
                throw InvalidSettings("This network changed. Reopen the editor.")
            if (item == null) {
                if (latest.networkUses(original.id).isNotEmpty()) throw InvalidSettings("This network is still in use.")
                latest.without(TRUSTED, original.id)
            } else {
                if (latest.rows(TRUSTED).any { it.id != item.id && it.name.equals(item.name, true) })
                    throw InvalidSettings("Choose a different network name.")
                if (saved == null && latest.rows(TRUSTED).size >= 128) throw InvalidSettings("You can save up to 128 networks.")
                val next = latest.replace(TRUSTED, item)
                if (saved != null && item.name != saved.name) next.refreshTrustedRuleNames(saved, item) else next
            }
        }
    }
    fun edit(value: Doc) { draft = value; error = "" }
    // Empty editor rows are placeholders. Stored criteria still require valid entries.
    val entered = remember(draft) {
        draft.change().apply {
            for (field in trustFields.keys) {
                val items = values(field)
                if ("" in items) put(field, JSONArray(items.filter(String::isNotEmpty)))
            }
        }
    }
    val normalized = remember(entered) { try { entered.normalizedNetwork() } catch (_: InvalidSettings) { null } }
    Sheet(if (saved == null) "New trusted network" else "Edit trusted network", close) {
        Field("Network label", draft.name, placeholder = "e.g. Home") { edit(draft.change("name" to it)) }
        Panel {
            Line("Current Wi-Fi", normalized?.recognize(env)?.reason ?: "Complete the checks below", Icons.Outlined.Wifi)
            WifiNameAccess(app, cfg, env)
        }
        Caption("Any listed Wi-Fi name can match. Each extra check you add must also match one of its entries.")
        for ((field, label) in trustFields) key(field) {
            val items = draft.values(field)
            val expected = (normalized ?: entered).values(field)
            val current = env.observedValues(field)
            val required = field == "ssids"
            val detail = when {
                expected.isEmpty() -> if (required) "Required" else "Optional"
                current.isEmpty() -> "Unavailable"
                current.any { it in expected } -> "Matches"
                else -> "Different"
            }
            val alternatives = entered.values(field).joinToString(" or ", limit = 2)
            Disclosure(if (field == "bssids") "Access point ID (BSSID)" else label, joinFields(detail, alternatives),
                initiallyOpen = required) {
                fun change(values: List<String>) = edit(draft.change(field to JSONArray(values)))
                if (current.isNotEmpty() && current.none { it in expected }) Caption("Current · " + current.joinToString())
                val values = if (items.isEmpty()) listOf("") else items
                for ((index, value) in values.withIndex()) {
                    Field(label, value, trailingIcon = {
                        if (items.isNotEmpty()) CompactAction("Remove $label ${index + 1}", Icons.Outlined.Close) {
                            change(items.toMutableList().apply { removeAt(index) })
                        }
                    }) { change(values.toMutableList().apply { set(index, if (required) it else it.trim()) }) }
                }
                if (items.size < 32) {
                    for (reading in current - expected.toSet()) TextButton({ change(items.filter { it.isNotEmpty() } + reading) }) {
                        Text("Add current · $reading")
                    }
                    if (items.isNotEmpty() && items.none { it.isEmpty() })
                        TextButton({ change(items + "") }) { Text("Add another") }
                }
            }
        }
        if (entered.values("bssids").isEmpty())
            Caption("Another network can share these details. Add access point IDs to narrow the match.")
        if (cfg.rows(AUTOMATIONS).any { it.text("trigger") == "unknownWifi" })
            Caption("Changing the saved networks also changes when Unrecognized Wi-Fi actions run.")
        if (uses.isNotEmpty()) Disclosure("Used by", uses.joinToString(limit = 2)) { uses.forEach { Caption(it) } }
        if (error.isNotEmpty()) RuleWarning(error)
        MainButton("Save network", !saving) {
            try {
                val item = entered.normalizedNetwork()
                if (uses.isNotEmpty() && saved?.text("fingerprint") != item.text("fingerprint")) confirm = item
                else save(item)
            } catch (e: InvalidSettings) { error = e.message.orEmpty() }
        }
        if (saved != null) {
            if (uses.isNotEmpty()) Caption("Remove the references above before deleting this network.")
            else TextButton({ remove = true }, enabled = !saving) { Text("Remove network", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (remove) DecisionDialog("Remove network?", original.name, "Remove", { remove = false }) { remove = false; save(null) }
    confirm?.let { item ->
        DecisionDialog("Change network checks?", "These changes affect " + uses.joinToString(limit = 4) + ".",
            "Apply", { confirm = null }) { confirm = null; save(item) }
    }
}
