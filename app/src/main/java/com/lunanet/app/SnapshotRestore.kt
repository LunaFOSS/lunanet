package com.lunanet.app

import org.json.JSONArray

internal enum class RestoreKind { NETWORK, PROFILE, RULE, GROUP, BUDGET, DNS_EXCEPTION }
internal data class RestoreTarget(val kind: RestoreKind, val profileId: String = "", val itemId: String = "")
internal class RestorePlan(val proposed: Doc, val warnings: List<String>, val blockers: List<String>)

internal fun planRestore(current: Doc, snapshot: Doc, target: RestoreTarget): RestorePlan {
    val planner = SnapshotRestore(current, snapshot)
    return try {
        planner.plan(target)
    } catch (invalid: InvalidSettings) {
        RestorePlan(current, emptyList(), listOf(invalid.message.orEmpty()))
    }
}

private class SnapshotRestore(private val current: Doc, private val saved: Doc) {
    private val warnings = linkedSetOf<String>()
    private val blockers = linkedSetOf<String>()
    private val savedClients = saved.connections.associateBy { it.id }
    private val currentClients = current.connections.associateBy { it.id }

    fun plan(target: RestoreTarget): RestorePlan {
        if (saved.opt("version") != SETTINGS_VERSION || saved.profiles.isEmpty())
            throw InvalidSettings("This snapshot can’t be restored by this version of Luna Net.")
        val proposed = when (target.kind) {
            RestoreKind.NETWORK -> network()
            RestoreKind.PROFILE -> profile(target.profileId)
            RestoreKind.RULE, RestoreKind.GROUP, RestoreKind.BUDGET, RestoreKind.DNS_EXCEPTION -> {
                val p = current.profiles.find { it.id == target.profileId }
                    ?: throw InvalidSettings("Restore the profile first.")
                val source = saved.profiles.find { it.id == p.id }
                    ?: throw InvalidSettings("This profile wasn’t in the snapshot.")
                current.withProfile(when (target.kind) {
                    RestoreKind.RULE -> rule(p, source, target.itemId)
                    RestoreKind.BUDGET -> budget(p, source, target.itemId)
                    RestoreKind.DNS_EXCEPTION -> dnsException(p, source, target.itemId)
                    else -> group(p, source, target.itemId)
                })
            }
        }
        if (blockers.isNotEmpty()) return RestorePlan(current, warnings.toList(), blockers.toList())
        val checked = if (target.kind == RestoreKind.NETWORK) proposed else reviewTrust(proposed, target)
        val next = preserveViews(checked)
        try {
            next.checkTrustedNetworks()
        } catch (_: InvalidSettings) {
            throw InvalidSettings("Restore the network setup first. A trusted network is missing.")
        }
        next.checkStructure()
        return RestorePlan(next, warnings.toList(), emptyList())
    }

    private fun reviewTrust(proposed: Doc, target: RestoreTarget): Doc {
        val p = proposed.profiles.find { it.id == target.profileId } ?: return proposed
        val references = when (target.kind) {
            RestoreKind.RULE -> setOf(p.rows("rules").find { it.id == target.itemId }?.text("trustedNetwork"))
            RestoreKind.GROUP -> p.rows("networkGroups").find { it.id == target.itemId }?.values(TRUSTED).orEmpty().toSet()
            RestoreKind.BUDGET, RestoreKind.DNS_EXCEPTION -> return proposed
            else -> p.trustedReferences()
        }
        var updated = proposed
        for (prior in saved.rows(TRUSTED).filter { it.id in references }) {
            val now = current.rows(TRUSTED).find { it.id == prior.id } ?: continue
            if (now.text("fingerprint") != prior.text("fingerprint"))
                warnings += "This restore uses the current checks for “${now.name}”, which differ from the snapshot."
            if (now.name != prior.name)
                updated = updated.refreshTrustedRuleNames(prior, now, p.id, target.itemId)
        }
        return updated
    }

    private fun network(): Doc {
        if (current.rows("protections").isNotEmpty())
            warnings += "Your current global protections stay in effect. Traffic that requires a missing VPN stays blocked."
        val recovered = savedClients.values.filter { it.isTail && currentClients[it.id]?.isTail != true }
        val renew = current.changedPinnedVpns(saved)
        if (renew.isNotEmpty())
            warnings += "A restored VPN differs from one required by a global protection or saved device. The original requirement stays in effect."
        val recoveredIds = recovered.mapTo(hashSetOf()) { it.id }
        val fresh = (recoveredIds + renew).associateWith { newId() }
        val losesPath = current.rows("devices").any { device ->
            device.devicePaths().any { path ->
                val route = path.text("route")
                route in currentClients && (route !in savedClients || route in fresh)
            }
        }
        if (losesPath)
            warnings += "Some saved device paths will be unavailable. Devices with no usable path stay blocked."
        val retained = savedClients.keys.filterNot { it in recoveredIds }.associateWith { fresh[it] ?: it }
        if (recovered.isNotEmpty()) warnings += "Sign in again to ${recovered.names()}. These Tailscale networks will be off with no exit node."
        val removed = currentClients.values.filter { it.isTail && savedClients[it.id]?.isTail != true }
        if (removed.isNotEmpty()) warnings += "This removes the Tailscale sign-in for ${removed.names()}. Undo can’t recover sign-ins."
        if (currentClients.values.any { it.isChain && !currentClients.sameWireRoute(savedClients, it.id) })
            warnings += "This changes or removes a WireGuard chain. Check the hop order before restoring."
        val keys = savedClients.values.count { it.isWireServer && currentClients[it.id]?.text("config") != it.text("config") }
        if (keys > 0) warnings += if (keys == 1) "Restores one WireGuard configuration and its private key."
            else "Restores $keys WireGuard configurations and their private keys."

        val clients = savedClients.values.map { c ->
            val old = currentClients[c.id]
            if (old != null && c.isTail != old.isTail)
                throw InvalidSettings("A VPN and Tailscale network share an ID. Restore a different snapshot.")
            val restored = c.remapWireHops(fresh)
            if (c.id in fresh) restored.change("id" to fresh.getValue(c.id), "exit" to "", "recent" to null)
            else restored.change("recent" to old?.opt("recent"))
        }
        val profiles = current.profiles.associateBy { it.id }
        val routes = saved.routes().keys + builtIn + if (savedClients.values.any { it.isTail }) setOf(TAIL_BACKUP) else emptySet()
        val restored = saved.profiles.map { source ->
            val p = if (fresh.isEmpty()) source else source.remapProfileTargets(fresh, retained)
            if (source.linkedIds(includeTrafficFilters = false).any { it !in routes })
                warnings += "“${p.name}” already had an unavailable VPN or group. Affected traffic will be blocked or use its saved backup."
            if (source.rows(BUDGETS).any { it.text("route") !in routes })
                warnings += "A data budget in “${p.name}” counts a connection that’s unavailable."
            if (source.rows("rules").any { it.text("bandwidthRoute") !in routes })
                warnings += "A bandwidth rule in “${p.name}” only applies to an unavailable connection."
            if (source.activeIds.any { it in recoveredIds } && (source.optBoolean("tailRoutes") ||
                    source.rows("rules").any { it.text("fallback") == TAIL_BACKUP })) {
                warnings += "In “${p.name}”, automatic Tailscale routes can only use networks that are still on. Review shared subnets before connecting."
            }
            prepareProfile(p, profiles[p.id], restoreClients = true)
        }
        // Copy only network choices. Permissions, locks, recording and other
        // device preferences always come from this installation.
        val trusted = saved.rows(TRUSTED).toMutableList()
        val protected = current.rows("devices").flatMap { it.devicePaths() }.map { it.text("trustedNetwork") }.toSet()
        for (network in current.rows(TRUSTED).filter { it.id in protected }) {
            val prior = trusted.find { it.id == network.id }
            if (prior == null) trusted.add(network)
            else if (prior.text("fingerprint") != network.text("fingerprint"))
                throw InvalidSettings("A saved device uses different checks for ${network.name}. Review its paths before restoring.")
        }
        if (trusted.distinctBy { it.name.lowercase() }.size != trusted.size)
            throw InvalidSettings("A saved device needs a different trusted network with the same name.")
        if (saved.rows(AUTOMATIONS).isNotEmpty()) warnings += "Restores automatic actions and their priority."
        return current.change(
            TRUSTED to JSONArray(trusted).takeIf { trusted.isNotEmpty() },
            AUTOMATIONS to saved.remapAutomations(fresh).optJSONArray(AUTOMATIONS),
            "profiles" to JSONArray(restored), "connections" to JSONArray(clients),
            "selected" to saved.text("selected"), "manualProfile" to saved.manualProfile?.id,
            "automatic" to saved.opt("automatic"), "vpnFolders" to saved.opt("vpnFolders"),
        )
    }

    // An automatic download was authorized for one URL through one connection.
    // Even the same VPN ID can now have a different configuration or exit node.
    private fun sameSubscription(list: Doc, prior: Doc?, restoreClients: Boolean): Boolean {
        val via = list.text("via")
        if (prior == null || !prior.optBoolean("auto") || prior.text("url") != list.text("url") || prior.text("via") != via)
            return false
        if (list.optBoolean("enabled") && !prior.updatesAutomatically()) return false
        if (via == "direct") return true
        val client = currentClients[via] ?: return false
        if (!restoreClients) return true
        return if (client.isVpn) currentClients.sameWireRoute(savedClients, via)
            else savedClients[via]?.isTail == true && client.text("exit") == savedClients[via]?.text("exit")
    }

    private fun prepareProfile(source: Doc, old: Doc?, restoreClients: Boolean = false): Doc {
        val previous = old?.rows("lists").orEmpty().associateBy { it.id }
        var result = source.withLocalBudgetResets(old).change("learning" to old?.opt("learning"))
        val localBudgets = old?.rows(BUDGETS).orEmpty().associateBy { it.id }
        if (source.rows(BUDGETS).any { it.changedBudgetPeriod(localBudgets[it.id]) })
            warnings += "Changing the reset period starts a new count for affected data budgets in “${source.name}”."
        val lists = source.rows("lists").map { list ->
            if (!list.optBoolean("auto") || sameSubscription(list, previous[list.id], restoreClients)) return@map list
            warnings += "Automatic updates for “${list.name}” will stay off. Turn them on again in Rules."
            list.change("auto" to false)
        }
        if (lists.isNotEmpty()) result = result.change("lists" to JSONArray(lists))
        for ((key, label) in dnsAnswerChecks) {
            if (old?.dnsCheck(key) == "block" && source.dnsCheck(key) != "block")
                warnings += "“${source.name}” will stop blocking DNS replies flagged by the $label check."
        }
        if (old?.optBoolean(ISOLATE_DNS) == true && !source.optBoolean(ISOLATE_DNS))
            warnings += "“${source.name}” will allow DNS matches from the shared Android resolver again."
        if (old != null && '#' in old.text("resolver") && '#' !in source.text("resolver") && source.text("dns") != "block")
            warnings += "“${source.name}” will stop using its encrypted DNS server."
        source.plainBackupWarning()?.let { warnings += "“${source.name}” · $it" }
        if (old?.optBoolean("noDirect") == true && !source.optBoolean("noDirect"))
            warnings += "“${source.name}” will no longer block all traffic outside the VPN."
        if (!source.optBoolean("noDirect") && (source.text("fallback").directRoute ||
                source.text("dnsFallback").directRoute || source.rows("rules").any { it.optBoolean("enabled") && current.directRuleBackup(source, it) != null }))
            warnings += "A backup in “${source.name}” can send traffic or DNS outside the VPN."
        return result
    }

    private fun profile(id: String): Doc {
        val old = current.profiles.find { it.id == id }
        val source = saved.profiles.find { it.id == id }
        if (source == null) {
            if (old == null) throw InvalidSettings("This profile is unavailable.")
            if (current.profiles.size == 1 || current.text("selected") == id || current.manualProfile?.id == id)
                throw InvalidSettings("Choose a different current and default profile before removing “${old.name}”.")
            warnings += "This removes “${old.name}” and its rules and budgets. Your saved VPNs will stay."
            return current.without("profiles", id)
        }
        if (current.profileNameTaken(source.name, id))
            throw InvalidSettings("Rename the other “${source.name}” profile first.")
        val profile = prepareProfile(source, old)
        dependencies(profile, source, source)
        source.rows(BUDGETS).forEach { trafficFilterConnection(it, "route") }
        source.rows("rules").forEach { trafficFilterConnection(it, "bandwidthRoute") }
        val folders = current.values("vpnFolders").toSet()
        for ((pool, selection) in source.poolSelections) {
            val name = pool.substringAfter(':')
            if (pool.startsWith("group:") && name !in folders)
                blockers += "The VPN folder “$name” is missing. Restore the network setup first."
            else if (selection.weights.keys.any { currentClients[it]?.matchesConnection(pool) == false })
                blockers += "Some weighted VPNs no longer belong to “$name”. Restore the network setup first."
        }
        val profiles = restorePosition(current.profiles, saved.profiles, profile)
        return current.change("profiles" to JSONArray(profiles))
    }

    private fun rule(p: Doc, source: Doc, id: String): Doc {
        val rules = source.rows("rules")
        val savedRule = rules.find { it.id == id }
        if (savedRule == null) {
            val old = p.rows("rules").find { it.id == id } ?: throw InvalidSettings("This rule is unavailable.")
            warnings += "This removes “${old.name}” from “${p.name}”."
            return p.removeRule(id)
        }
        dependencies(p, source, savedRule)
        trafficFilterConnection(savedRule, "bandwidthRoute")
        if (!p.optBoolean("noDirect") && savedRule.optBoolean("enabled") && current.directRuleBackup(p, savedRule) != null)
            warnings += "This rule’s backup can send traffic outside the VPN."
        var rule: Doc = savedRule
        for (kind in SharedGroup.entries) {
            val ref = rule.text(kind.field)
            if (ref.isEmpty()) continue
            val previous = source.sharedGroup(kind, ref) ?: throw InvalidSettings("The snapshot is missing a ${kind.shortTitle}.")
            val group = p.sharedGroup(kind, ref)
            if (group == null) blockers += "Restore the ${kind.shortTitle} “${previous.name}” first."
            else if (previous.toString() != group.toString()) {
                rule = rule.refreshGroupName(kind, previous, group)
                warnings += "This rule will use the current ${kind.shortTitle} “${group.name}”, which differs from the snapshot."
            }
        }
        val budgetId = rule.text("budgetId")
        if (budgetId.isNotEmpty()) {
            val prior = source.budget(budgetId) ?: throw InvalidSettings("The snapshot is missing a data budget.")
            val local = p.budget(budgetId)
            if (local == null) blockers += "Restore the data budget “${prior.name}” first."
            else if (prior.toString() != local.change("reset" to null).toString()) {
                rule = rule.refreshBudgetName(prior, local)
                warnings += "This rule will use the current data budget “${local.name}”, which differs from the snapshot."
            }
        }
        rule.sharedReferenceProblem(p)?.let { if (blockers.isEmpty()) blockers += it }
        val ordered = restorePosition(p.rows("rules"), rules, rule)
        return p.saveRule(rule, first = false).change("rules" to JSONArray(ordered))
    }

    private fun group(p: Doc, source: Doc, id: String): Doc {
        val kind = SharedGroup.entries.singleOrNull { p.sharedGroup(it, id) != null || source.sharedGroup(it, id) != null }
            ?: throw InvalidSettings("Can’t identify this group. Restore the profile instead.")
        val old = p.sharedGroup(kind, id)
        val savedGroup = source.sharedGroup(kind, id)
        val uses = p.sharedUses(kind, id).size
        if (savedGroup == null) {
            if (uses > 0) throw InvalidSettings("Remove references to “${old?.name}” before restoring this change.")
            warnings += "This removes “${old?.name}” from “${p.name}”."
            return p.removeSharedGroup(kind, id)
        }
        if (uses > 0) warnings += "“${savedGroup.name}” will change everywhere it’s used in “${p.name}”."
        return p.saveSharedGroup(kind, old, savedGroup)
    }

    // A route filter can be restored even when all matching VPNs are off.
    private fun trafficFilterConnection(owner: Doc, field: String) {
        val route = owner.text(field)
        if (route.isEmpty() || route == "direct") return
        if (route.isServerPool) {
            val label = route.substringAfter(':')
            val before = savedClients.values.filter { it.matchesConnection(route) }.map { it.id }.toSet()
            val now = currentClients.values.filter { it.matchesConnection(route) }.map { it.id }.toSet()
            if (route.startsWith("group:") && label !in current.values("vpnFolders"))
                blockers += "The VPN folder “$label” is missing. Restore the network setup first."
            else if (before != now) warnings += "“${owner.name}” will cover a different set of VPNs in “$label”."
        } else {
            val old = savedClients[route]
            val client = currentClients[route]
            if (old == null || client == null || old.isTail != client.isTail || old.isVpn && !currentClients.sameWireRoute(savedClients, route))
                blockers += "Restore the connection used by “${owner.name}” from the network setup first."
        }
    }

    private fun dnsException(p: Doc, source: Doc, id: String): Doc {
        val prior = source.rows(DNS_EXCEPTIONS).find { it.id == id }
        if (prior == null) {
            val old = p.rows(DNS_EXCEPTIONS).find { it.id == id } ?: throw InvalidSettings("This exception is unavailable.")
            warnings += "This removes the DNS exception from “${p.name}”."
            return p.removeDnsException(old)
        }
        if (prior.optLong("expires") in 1..System.currentTimeMillis())
            warnings += "This DNS exception has expired. Restoring it keeps its original expiry."
        return p.withDnsException(prior)
    }

    private fun budget(p: Doc, source: Doc, id: String): Doc {
        val old = p.budget(id)
        val prior = source.budget(id)
        if (prior == null) {
            if (old == null) throw InvalidSettings("This data budget is unavailable.")
            warnings += "This removes “${old.name}” from “${p.name}”."
            return p.removeBudget(id)
        }
        trafficFilterConnection(prior, "route")
        val groupId = prior.text("appGroup")
        if (groupId.isNotEmpty()) {
            val previous = source.appGroup(groupId) ?: throw InvalidSettings("The snapshot is missing an app group.")
            val group = p.appGroup(groupId) ?: throw InvalidSettings("Restore the app group “${previous.name}” first.")
            if (previous.toString() != group.toString()) warnings += "This budget will use the current app group “${group.name}”."
        }
        if (prior.changedBudgetPeriod(old)) warnings += "Changing the reset period starts a new count for “${prior.name}”."
        if (p.budgetUses(id).isNotEmpty()) warnings += "Rules that check “${prior.name}” will use the restored budget."
        return p.withBudget(prior.change("reset" to null))
    }

    private fun preserveViews(proposed: Doc): Doc {
        val existing = current.activityViews()
        val updated = existing.map { view ->
            val group = view.query.appGroup ?: return@map view
            val next = proposed.activityGroup(group.profileId, group.groupId)
            if (next == null) {
                warnings += "Saved view “${view.name}” will keep a fixed list of apps. Undo won’t relink it to “${group.name}”."
                view.mapAppGroup(emptyMap())
            } else {
                if (group.members != next.members)
                    warnings += "The apps in saved view “${view.name}”${if (view.alert?.enabled == true) " and its alert" else ""} will change."
                view
            }
        }
        return if (updated == existing) proposed else proposed.change("activityViews" to JSONArray(updated.map { it.encode() }))
    }

    private fun Collection<Doc>.names() = joinToString(limit = 4) { "“${it.name}”" }

    private fun dependencies(p: Doc, source: Doc, item: Doc) {
        val enabled = p.activeIds.toSet()
        val previous = source.activeIds.toSet()
        val ids = item.linkedIds(includeTrafficFilters = false)
        val rules = if (item === source) source.rows("rules") else listOf(item)
        if (rules.any { it.pruneRuleWeights(currentClients) !== it })
            blockers += "Some weighted VPNs are missing or no longer belong to this rule’s providers or folders. Restore the network setup first."
        fun checkChain(id: String) {
            if (currentClients[id]?.isChain != true && savedClients[id]?.isChain != true) return
            if (!currentClients.sameWireRoute(savedClients, id))
                blockers += "The WireGuard chain for “${savedClients.getValue(id).name}” changed. Restore the network setup first."
        }
        for (id in ids) {
            if (id in builtIn) continue
            val savedClient = savedClients[id]
            val selected = currentClients[id]
            if (savedClient?.isVpn == true && selected?.isVpn == true) checkChain(id)
            when {
                id.startsWith("group:") || id.startsWith("provider:") || id == TAIL_BACKUP -> {
                    val title = if (id == TAIL_BACKUP) "Tailscale backup" else "“${id.substringAfter(':')}”"
                    val was = savedClients.values.filter { it.id in previous && it.matchesConnection(id) }.map { it.id }.toSet()
                    val now = currentClients.values.filter { it.id in enabled && it.matchesConnection(id) }.map { it.id }.toSet()
                    for (vpn in was.intersect(now)) checkChain(vpn)
                    if (now.isEmpty()) blockers += "No matching VPN is on for $title. Check Network or restore the network setup."
                    else if (was.isNotEmpty() && now.none { it in was })
                        blockers += "$title has none of its original VPNs turned on. Check Network or restore the network setup."
                    else if (was != now) warnings += "$title will use a different set of VPNs than in the snapshot."
                }
                selected == null || savedClient == null || selected.isTail != savedClient.isTail -> {
                    val label = savedClient?.let { "“${it.name}”" } ?: "A saved VPN"
                    blockers += "$label is unavailable for this restore. Restore the network setup or choose another snapshot."
                }
                selected.isVpn && selected.text("config") != savedClient.text("config") ->
                    blockers += "“${selected.name}” has a different WireGuard configuration. Restore the network setup first."
                selected.isTail && selected.text("exit") != savedClient.text("exit") ->
                    warnings += "“${selected.name}” will keep the current exit node setting."
                id in previous && id !in enabled -> warnings += "“${selected.name}” is off. Traffic may be blocked or use its backup."
            }
        }
    }
}

private val builtIn = setOf("", "default", "block", "lan", "direct", "route")

// Restore priority among surviving neighbors without moving unrelated rows.
// Keep newer insertions in place if the target already fits between them.
private fun restorePosition(current: List<Doc>, saved: List<Doc>, item: Doc): List<Doc> {
    val index = saved.indexOfFirst { it.id == item.id }
    val positions = saved.withIndex().associate { it.value.id to it.index }
    val other = current.filterNot { it.id == item.id }.toMutableList()
    val start = other.indexOfLast { (positions[it.id] ?: index) < index } + 1
    val end = other.indexOfFirst { (positions[it.id] ?: index) > index }.takeIf { it >= 0 } ?: other.size
    val position = current.indexOfFirst { it.id == item.id }.takeIf { it >= 0 } ?: index
    val destination = if (start <= end) position.coerceIn(start, end) else index.coerceAtMost(other.size)
    other.add(destination, item)
    return other
}
