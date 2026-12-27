package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray

@Composable
internal fun SharedGroupFields(app: NetApplication, kind: SharedGroup, draft: Doc, edit: (Doc) -> Unit) {
    when (kind) {
        SharedGroup.APPS -> {
            var picking by rememberMenuState(false)
            val apps = remember(draft) { draft.packages() }
            Line("Choose apps", draft.appLabels(), Icons.Outlined.Apps, { picking = true },
                leading = if (apps.isEmpty()) null else ({
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        apps.take(3).forEach { AppIcon(it, 24.dp) }
                    }
                }))
            Disclosure("Enter package names") {
                RuleListField(RuleList.APPS, draft.text("apps")) { edit(draft.change("apps" to it)) }
            }
            if (picking) RuleAppPicker(app, apps, { picking = false }) {
                edit(draft.change("apps" to it.joinToString()))
                picking = false
            }
        }
        SharedGroup.DESTINATIONS -> {
            RuleListField(RuleList.SITES, draft.text("domains")) { edit(draft.change("domains" to it)) }
            RuleListField(RuleList.IPS, draft.text("ips")) { edit(draft.change("ips" to it)) }
            val cfg by app.settings.collectAsStateWithLifecycle()
            cfg?.let { current ->
                DevicePicker(current, "Add device") { device, _ -> edit(draft.targetDevice(device, null)) }
            }
            Caption("A match on any website or IP in this group counts.")
        }
        SharedGroup.NETWORKS -> {
            val environment by app.environment.collectAsStateWithLifecycle()
            val current = environment.text("ssid")
            val names = draft.values("ssids")
            fun save(items: List<String>) = edit(draft.change("ssids" to JSONArray(items)))
            for ((index, name) in names.withIndex()) {
                Field("Wi-Fi name", name, trailingIcon = {
                    if (names.size > 1) CompactAction("Remove Wi-Fi name ${index + 1}", Icons.Outlined.Close) {
                        save(names.toMutableList().apply { removeAt(index) })
                    }
                }) { save(names.toMutableList().apply { set(index, it) }) }
            }
            FlowRow {
                AddItem("Add network") { save(names + "") }
                if (current.isNotBlank() && current !in names) TextButton({
                    save(names.filterNot { it.isEmpty() } + current)
                }) { Text("Use current Wi-Fi") }
            }
            Caption("Names are case-sensitive. Different Wi-Fi networks can share a name.")
            val cfg by app.settings.collectAsStateWithLifecycle()
            cfg?.let { WifiNameAccess(app, it) }
        }
        SharedGroup.SERVICES -> {
            val services = draft.rows("services")
            fun save(items: List<Doc>) = edit(draft.change("services" to JSONArray(items)))
            for ((index, service) in services.withIndex()) {
                fun set(key: String, value: String) = save(services.toMutableList().apply {
                    set(index, service.change(key to value))
                })
                Panel {
                    EntryTitle("Service", index, services.size) { save(services - service) }
                    Pick("Protocol", service.text("protocol"), ruleProtocols) { set("protocol", it) }
                    RuleListField(RuleList.PORTS, service.text("ports")) { set("ports", it) }
                    if (service.text("protocol").isNotEmpty() && service.text("ports").isBlank())
                        Caption("All ${service.text("protocol").uppercase()} ports")
                }
            }
            AddItem("Add service") { save(services + Doc()) }
            if (services.size > 1) Caption("Any one service can match.")
        }
        SharedGroup.SCHEDULE -> {
            val windows = draft.rows("windows")
            fun save(items: List<Doc>) = edit(draft.change("windows" to JSONArray(items)))
            for ((index, window) in windows.withIndex()) {
                val days = window.days()
                val hours = window.text("hours")
                fun set(key: String, value: Any) = save(windows.toMutableList().apply {
                    set(index, window.change(key to value))
                })
                Panel {
                    EntryTitle("Time window", index, windows.size) { save(windows - window) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((i, day) in dayNames.withIndex()) {
                            val n = i + 1
                            FilterChip(n in days, {
                                set("days", JSONArray((if (n in days) days - n else days + n).sorted()))
                            }, label = { Text(day) })
                        }
                    }
                    FlowRow {
                        TextButton({ set("days", JSONArray(everyDay)) }) { Text("Every day") }
                        TextButton({ set("days", JSONArray(weekdays)) }) { Text("Weekdays") }
                        TextButton({ set("days", JSONArray(everyDay - weekdays)) }) { Text("Weekend") }
                    }
                    Field("Time of day", hours, placeholder = "All day", trailingIcon = { TimeFormatHelp() }) {
                        set("hours", it.trim())
                    }
                    if (hours.isEmpty()) Caption("All day on the selected days")
                    else if (hours.validHours() && hours.take(5) > hours.takeLast(5))
                        Caption("Starts on each selected day and ends the next morning at ${hours.takeLast(5)}.")
                }
            }
            AddItem("Add time window") { save(windows + newWindow()) }
            Caption("Uses the phone’s local time. Any one window can match.")
        }
    }
}

@Composable
private fun EntryTitle(label: String, index: Int, count: Int, remove: () -> Unit) {
    if (count > 1) Row(Modifier.fillMaxWidth()) {
        Text("$label ${index + 1}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        CompactAction("Remove ${label.lowercase()} ${index + 1}", Icons.Outlined.Close, onClick = remove)
    }
}

@Composable
private fun AddItem(title: String, action: () -> Unit) {
    TextButton(action) {
        Icon(Icons.Outlined.Add, null)
        Text(title)
    }
}

internal fun SharedGroup.newDraft(): Doc = doc("id" to newId()).let { draft ->
    when (this) {
        SharedGroup.SERVICES -> draft.change("services" to JSONArray().put(Doc()))
        SharedGroup.NETWORKS -> draft.change("ssids" to JSONArray().put(""))
        SharedGroup.SCHEDULE -> draft.change("windows" to JSONArray().put(newWindow()))
        else -> draft
    }
}

internal fun SharedGroup.prepare(draft: Doc): Doc {
    val named = draft.change("name" to draft.name.trim())
    fun Doc.items(field: String) = ruleItems(text(field)).joinToString()
    return when (this) {
        SharedGroup.APPS -> named.change("apps" to named.items("apps"))
        SharedGroup.DESTINATIONS -> named.change("domains" to named.items("domains"), "ips" to named.items("ips"))
        SharedGroup.SERVICES -> named.change("services" to JSONArray(named.rows("services").map {
            it.change("ports" to it.items("ports").ifEmpty { it.text("ports").trim() })
        }))
        else -> named
    }
}

@Composable
internal fun NetworkGroupField(app: NetApplication, profile: Doc, draft: Doc, change: (Doc) -> Unit) {
    val group = draft.text("networkGroup")
    SharedGroupPicker(app, profile, SharedGroup.NETWORKS, group) { id ->
        change(draft.change("networkGroup" to id.ifEmpty { null },
            "exceptNetworkGroup" to true.takeIf { id.isNotEmpty() && draft.optBoolean("exceptNetworkGroup") }))
    }
    if (group.isNotEmpty()) Pick("Apply", if (draft.optBoolean("exceptNetworkGroup")) "outside" else "inside",
        mapOf("inside" to "On these Wi-Fi networks", "outside" to "Outside these Wi-Fi networks"),
        "Outside includes mobile data and other Wi-Fi networks.") { mode ->
        change(draft.change("exceptNetworkGroup" to true.takeIf { mode == "outside" }))
    }
    if (group.isNotEmpty() || draft.text("ssid").isNotBlank()) {
        val settings by app.settings.collectAsStateWithLifecycle()
        settings?.let { WifiNameAccess(app, it) }
    }
}
