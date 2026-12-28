package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun Doc.appLabels(): String {
    val apps = packages()
    if (apps.size > 2) return "${apps.size} apps"
    val labels = mutableListOf<String>()
    for (pkg in apps) labels += if (pkg == "?") "Unknown apps" else appDisplayName(pkg)
    return labels.joinToString()
}

@Composable
private fun TargetMatch(draft: Doc, choose: (Boolean) -> Unit) {
    val any = draft.optBoolean("matchAnyTarget")
    val apps = draft.text("apps").isNotBlank() || draft.text("appGroup").isNotEmpty()
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        for ((index, label) in listOf("All lists (AND)", "Any list (OR)").withIndex()) {
            SegmentedButton(index == (if (any) 1 else 0), { choose(index == 1) },
                shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(label) }
        }
    }
    Caption(when {
        apps && any -> "Selected apps to any destination, plus any app to the listed destinations."
        apps -> "Only selected apps going to the listed destinations. Every list must match."
        any -> "Any destination list can match."
        else -> "Every destination list must match."
    })
    if (any && (draft.hasOperatorScope() || draft.hasDomainScope() || draft.text("countries").isNotEmpty())) {
        Caption("Country, operator, company and category filters still apply.")
    }
}

@Composable
internal fun TailDestinationPicker(
    app: NetApplication, cfg: Doc, p: Doc, devicesOnly: Boolean = false, choose: (String, String) -> Unit,
) {
    val networks = rememberTailNetworks(app, cfg, p)
    val options = remember(networks, devicesOnly) {
        buildMap {
            put("", "Choose a destination")
            for (network in networks) for (target in network.targets) {
                if (devicesOnly && target.subnet) continue
                put(network.id + "|" + target.addresses.joinToString(), network.name + " · " + target.label)
            }
        }
    }
    val title = if (devicesOnly) "Fill address and route from Tailscale" else "Tailscale device or network"
    if (options.size > 1) Pick(title, "", options) {
        if (it.isNotEmpty()) choose(it.substringBefore("|"), it.substringAfter("|"))
    }
}

@Composable
internal fun RuleApps(
    app: NetApplication, p: Doc?, draft: Doc, labels: String, appRequired: Boolean, choose: () -> Unit,
    set: (String, Any) -> Unit,
) {
    val packages = remember(draft.text("apps")) { draft.packages() }
    if (packages.isEmpty()) {
        Line("Choose apps", when {
            draft.text("appGroup").isNotEmpty() -> "Add individual apps"
            !appRequired -> "All apps"
            else -> ""
        },
            Icons.Outlined.Widgets, choose)
    } else {
        Line(labels, onClick = choose, leading = {
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                packages.take(3).forEach { AppIcon(it, if (packages.size == 1) 32.dp else 24.dp) }
            }
        }) {
            CompactAction("Edit apps", Icons.Outlined.Edit, onClick = choose)
            if (packages.size == 1) IconButton(onClick = { set("apps", "") }) {
                Icon(Icons.Outlined.Close, "Remove ${packages.first()}")
            }
        }
    }
    if (p != null) SharedGroupPicker(app, p, SharedGroup.APPS, draft.text("appGroup")) { set("appGroup", it) }
    if (draft.text("appGroup").isNotEmpty() && packages.isNotEmpty()) Caption("Includes the group and the apps above.")
    Disclosure("Enter package names") {
        RuleListField(RuleList.APPS, draft.text("apps")) { set("apps", it) }
    }
}

// Keep the initial template stable as the user types. Only choices that
// change which targets are valid (such as local DNS) move fields.
@Composable
internal fun RuleTargets(
    app: NetApplication, cfg: Doc, p: Doc, initial: Doc, draft: Doc, labels: String, dnsOnly: Boolean,
    set: (String, Any) -> Unit, update: (Doc) -> Unit,
) {
    val task = initial.text("task")
    val local = draft.localAnswer
    val shortcut = task == LOCAL_ANSWER
    val action = draft.text("route")
    val groupId = draft.text("destinationGroup")
    var chooseApp by retain(initial) { mutableStateOf(false) }

    val appRequired = task in appTasks
    val prominentScope = task == "category" || initial.hasDomainScope()
    val countryRule = task == "country"
    val showAllTargets = task.isEmpty() || task == "targets"
    val showApps = showAllTargets || task == "bandwidth" || appRequired ||
        initial.packages().isNotEmpty() || initial.text("appGroup").isNotBlank()
    val showSites = local || showAllTargets || task == "site" || initial.text("domains").isNotBlank()
    val showIPs = if (local) draft.text("ips").isNotBlank()
        else showAllTargets || task == "ip" || initial.text("ips").isNotBlank()
    val apps: @Composable () -> Unit = {
        RuleApps(app, p, draft, labels, appRequired, { chooseApp = true }, set)
    }
    val sites: @Composable () -> Unit = {
        if (shortcut) {
            Field("Hostnames", draft.text("domains"), lines = 2, placeholder = "e.g. jellyfin.home", trailingIcon = {
                HelpButton("Local name formats") {
                    Line("jellyfin.home", "Only this exact name. Separate multiple names with spaces or commas.")
                    Line("*.home", "All names ending in .home, excluding home itself.")
                    Line(".example.org", "The name example.org and its subdomains.")
                }
            }) { set("domains", it) }
        } else RuleListField(RuleList.SITES, draft.text("domains")) { set("domains", it) }
    }
    val ips: @Composable () -> Unit = {
        RuleListField(RuleList.IPS, draft.text("ips")) { set("ips", it) }
        if (!local && !dnsOnly) {
            val services = listOf("ips", "ports", "protocol", "serviceGroup").all { draft.text(it).isBlank() }
            DevicePicker(cfg, if (services) "Add device or service" else "Add device", services) { device, service ->
                update(draft.targetDevice(device, service))
            }
            val selectedDevices = remember(cfg, draft.text("ips")) {
                val entries = ruleItems(draft.text("ips")).toSet()
                cfg.rows("devices").filter { it.text("virtual") in entries }
            }
            for (device in selectedDevices) {
                val paths = device.devicePaths()
                val info = joinFields(device.name, paths.joinToString(" → ") { cfg.deviceRouteLabel(it) })
                if (action !in listOf("", "block", "default") && paths.none {
                        it.text("route") == action || it.text("route") == "lan" && action == "direct"
                    }) RuleWarning("$info · This route is unavailable for this device.")
                else Caption(info)
            }
        }
    }
    if (prominentScope) Panel { DomainScopeFields(draft, set) }
    if (countryRule) RuleCountries(draft, set)
    if (showApps) Panel { apps() }
    if (showSites) sites()
    if (shortcut) LocalAnswerFields(app, cfg, p, draft, update)
    if (showIPs) ips()
    val moreTargets = buildList {
        if (!showApps) add(draft.appTargets(labels, p))
        if (!showSites) add(RuleList.SITES.summary(draft.text("domains")))
        if (!showIPs) add(RuleList.IPS.summary(draft.text("ips")))
        p.sharedGroup(SharedGroup.DESTINATIONS, groupId)?.let { add(it.name) }
        if (!countryRule) add(draft.countryScope())
        if (!prominentScope) add(draft.domainScope())
        add(draft.operatorScope())
    }.filter(String::isNotBlank).joinToString(" · ")
    val targetOptions = buildList {
        if (!showApps) add("apps")
        if (!showSites) add("websites")
        if (!showIPs && !local) add("IP addresses")
        if (!shortcut) add("destination groups")
        if (!dnsOnly && !countryRule) add("countries")
        if (!prominentScope) add("categories and companies")
        if (!dnsOnly) add("operators")
    }
    Disclosure("More targets", moreTargets.ifEmpty { targetOptions.joinToString().replaceFirstChar(Char::uppercase) }) {
        if (!showApps) apps()
        if (!showSites) sites()
        if (!showIPs && !local) ips()
        if (!local) TailDestinationPicker(app, cfg, p) { network, addresses ->
            val target = draft.change("ips" to addresses)
            update(if (action == "block" || action.isEmpty()) target
                else target.change("route" to network, "fallback" to ""))
        }
        if (!shortcut) SharedGroupPicker(app, p, SharedGroup.DESTINATIONS, groupId) { set("destinationGroup", it) }
        if (!countryRule && (!dnsOnly || draft.text("countries").isNotEmpty())) RuleCountries(draft, set)
        if (!prominentScope) DomainScopePicker(draft, set)
        if (!dnsOnly || draft.hasOperatorScope()) OperatorScopeFields(draft, update)
    }
    if (draft.targetCount() > 1) TargetMatch(draft) { set("matchAnyTarget", it) }
    if (chooseApp) RuleAppPicker(app, draft.packages(), { chooseApp = false }) { selected ->
        set("apps", selected.joinToString())
        chooseApp = false
    }
}
