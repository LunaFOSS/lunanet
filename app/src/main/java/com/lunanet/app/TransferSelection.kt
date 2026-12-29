package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private data class SettingItem(val id: String, val title: String, val detail: String)

private fun TransferReview.groups(): Map<String, List<SettingItem>> = buildMap {
    val routes = file.data.routes()
    if (file.profiles.isNotEmpty()) put("Profiles", file.profiles.map {
        val rules = it.rows("rules").size
        val lists = it.rows("lists").size
        val budgets = it.rows(BUDGETS).size
        val chains = it.activeIds.count { id -> file.data.connection(id)?.isChain == true }
        SettingItem(it.id, it.name, listOfNotNull(routes[it.internet] ?: "Unavailable",
            if (rules == 1) "1 rule" else "$rules rules",
            if (lists == 1) "1 list" else "$lists lists",
            when (chains) { 0 -> null; 1 -> "1 WireGuard chain"; else -> "$chains WireGuard chains" },
            when (budgets) { 0 -> null; 1 -> "1 budget"; else -> "$budgets budgets" }).joinToString(" · "))
    })
    if (file.links.isNotEmpty()) put("VPNs and Tailscale", file.links.map {
        SettingItem(it.id, it.name, listOf(it.infoLine(), file.data.wirePathLabel(it.id), it.vpnGroup).filter(String::isNotBlank).joinToString(" · "))
    })
    if (file.trusted.isNotEmpty()) put("Trusted networks", file.trusted.map { entry ->
        val checks = trustFields.filterKeys { entry.values(it).isNotEmpty() }.values
        SettingItem(entry.id, entry.name, checks.joinToString())
    })
    if (file.devices.isNotEmpty()) put("Saved devices", file.devices.map { device ->
        val count = device.rows("services").size
        val label = joinFields(device.text("hostname"), device.text("virtual"),
            when (count) { 0 -> ""; 1 -> "1 service"; else -> "$count services" },
            if (device.has("wake")) "Wake-on-LAN · Includes MAC address" else "",
            if (device.id in keptDevices) "Already saved · Keeps original paths" else "")
        val paths = device.devicePaths().joinToString("\n") { path ->
            joinFields(path.text("ip"), file.data.deviceRouteLabel(path), path.deviceWifiLabel(file.data))
        }
        SettingItem(device.id, device.name, "$label\n$paths")
    })
    if (file.protections.isNotEmpty()) put("Global protections", file.protections.map {
        val state = if (it.optBoolean("enabled")) "On" else "Off"
        SettingItem(it.id, it.name, "$state · ${file.data.protectionLabel(it.text("requirement"))}")
    })
    if (file.views.isNotEmpty()) put("Activity views", file.views.map {
        val suffix = if (importing && it.alert != null) " · Alert off on import" else ""
        SettingItem(it.id, it.name, it.source.title + suffix)
    })
    if (file.appearance.isNotEmpty()) put("Appearance", file.appearance.map { id ->
        fun display(data: Doc): String {
            if (id == SIZE) return "${(data.appearancePreferences().scaleFactor() * 100).roundToInt()}%"
            val mode = data.text("theme", "SYSTEM").lowercase().replaceFirstChar(Char::uppercase)
            val accent = data.text("accent", "TEAL").lowercase().replaceFirstChar(Char::uppercase)
            return if (mode == "Custom") "Custom palette" else "$mode · $accent"
        }
        val next = display(file.data)
        val before = display(current)
        SettingItem(id, if (id == SIZE) "Interface size" else "Theme and colors",
            if (importing && before != next) "$before → $next" else next)
    })
}

@Composable
internal fun TransferSelection(review: TransferReview, running: Boolean) {
    val groups = remember(review) { review.groups() }
    val file = review.file
    val selected = review.selected
    val required = review.required
    val hasNetwork = selected.any { it in file.network }
    val keys = file.links.count { it.isVpn && it.id in selected }
    val hasTails = file.links.any { it.isTail && it.id in selected }
    fun choose(ids: Set<String>) {
        review.picked = ids
        if (!file.complete(review.selected)) review.replace = false
    }
    ScrollList(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${selected.size} of ${file.all.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { choose(file.all) }) { Text("All") }
                TextButton(onClick = { choose(emptySet()) }) { Text("None") }
            }
        }
        if (review.error.isNotBlank()) item { RuleWarning(review.error) }
        if (file.links.any { it.isChain && it.id in selected }) item {
            Caption("Each chain includes all of its VPNs and their WireGuard keys.")
        }
        if (file.profiles.any { it.id in selected && it.rows(BUDGETS).isNotEmpty() }) item {
            Caption(if (review.replace) "Matching budgets keep their local usage unless the reset schedule changes."
                else if (review.importing) "Copied budgets start at zero."
                else "Includes data budget settings. Usage totals stay on this device.")
        }
        if (file.complete(selected) && file.data.rows(AUTOMATIONS).isNotEmpty()) item {
            Caption(if (!review.importing) "Includes automations with the full network setup."
                else if (review.replace) "Restores automations. Review actions and priority before starting Luna Net."
                else "Choose Replace network setup to restore automations.")
        }
        if (review.importing && file.protections.any { it.id in selected })
            item { Caption("Imported protections apply across all profiles. Your existing protections stay in effect.") }
        if (review.importing && file.devices.any { it.id in selected }) {
            item { Caption("Imported devices and services apply across all profiles. Conflicting addresses or hostnames stop the import.") }
            if (!review.current.optBoolean("readWifi") && file.devices.any { device ->
                    device.id in selected && device.devicePaths().any { it.has("wifi") || it.has("trustedNetwork") }
                }) item { Caption("Paths tied to a Wi-Fi name stay off until you enable Wi-Fi name access in Settings.") }
            if (file.devices.any { device ->
                    device.id in selected && device.id !in review.keptDevices && device.devicePaths().any { it.optBoolean("anyWifi") }
                }) item { RuleWarning("Some devices allow any Wi-Fi. Another network could have a different device at the same IP.") }
        }
        if ((review.replace && review.current.rows("devices").isNotEmpty()) || review.keptDevices.any { it in selected })
            item { Caption("Existing devices keep their original paths. A copy of a removed network won’t take over its path.") }
        if (review.replace && review.current.rows("protections").isNotEmpty())
            item { Caption("Local protections still require their original VPNs. Review missing networks in Rules after import.") }
        if (file.views.any { it.id in selected && it.query.appGroup?.let { group -> group.profileId !in selected } == true })
            item { Caption("Views without their profile keep a fixed list of apps from the group.") }
        if (review.replace && review.current.activityViews().any { it.query.appGroup != null })
            item { Caption("Existing views keep their current app lists when you replace profiles.") }
        if (running) item { RuleWarning("Stop Luna Net and finish any Tailscale sign-in to import network settings.") }
        for ((title, rows) in groups) {
            val open = title in review.expanded
            val count = rows.count { it.id in selected }
            item("header:$title") {
                val state = when (count) {
                    0 -> ToggleableState.Off
                    rows.size -> ToggleableState.On
                    else -> ToggleableState.Indeterminate
                }
                Panel {
                    Line(title, when (title) {
                        "Profiles" -> "$count of ${rows.size} · Rules, budgets, DNS and filter lists"
                        "VPNs and Tailscale", "Saved devices", "Trusted networks" -> {
                            val needed = rows.count { it.id in required }
                            "$count of ${rows.size}" + if (needed == 0) "" else " · $needed required"
                        }
                        else -> "$count of ${rows.size}"
                    }, onClick = {
                        review.expanded = if (open) review.expanded - title else review.expanded + title
                    }, leading = {
                        TriStateCheckbox(state, enabled = rows.any { it.id !in required },
                            modifier = Modifier.semantics { contentDescription = "Select $title" },
                            onClick = {
                                val ids = rows.map { it.id }.toSet()
                                choose(if (count == rows.size) review.picked - ids else review.picked + ids)
                            })
                    }) { Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null) }
                }
            }
            if (open) items(rows, key = { it.id }) { row ->
                val checked = row.id in selected
                val needed = row.id in required
                Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !needed, role = Role.Checkbox) {
                    choose(if (it) review.picked + row.id else review.picked - row.id)
                }.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, null, enabled = !needed, modifier = Modifier.padding(12.dp))
                    Line(row.title, if (needed) "${row.detail} · Required by selection" else row.detail)
                }
            }
        }
        if (review.importing && hasNetwork) {
            val copyInfo = if (file.profiles.any { it.id in selected }) {
                "Add copies without automatic triggers. Keep the current profile."
            } else "Add copies without changing your profiles."
            if (file.complete(selected)) item {
                Toggle("Replace network setup", if (review.replace) "Replace profiles, VPNs and automation. Remove existing Tailscale sign-ins."
                    else copyInfo, review.replace) {
                    review.replace = it
                }
            }
            else item { Caption(copyInfo) }
            if (hasTails) item { Caption("Sign in to imported Tailscale networks again.") }
            if (file.profiles.any { it.id in selected && it.rows("lists").any { list -> list.optBoolean("auto") } }) {
                item { Caption("Automatic list updates will be off.") }
            }
        }
        if (!review.importing && keys > 0) item {
            Caption(if (keys == 1) "Includes 1 WireGuard private key." else "Includes $keys WireGuard private keys.")
        }
    }
}
