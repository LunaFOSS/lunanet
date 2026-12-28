package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain

private val networks = mapOf("" to "Any connection", "wifi" to "Wi-Fi", "mobile" to "Mobile data", "ethernet" to "Ethernet")
@Composable
internal fun AutomationControls(app: NetApplication, cfg: Doc, p: Doc) {
    val auto = cfg.optBoolean("automatic")
    val paused = cfg.manualProfile != null
    val detail = when {
        !auto -> "Use profile conditions and automations"
        paused -> "Paused · Using ${p.name}"
        else -> "On · Using ${p.name}"
    }
    Toggle("Switch automatically", detail, auto) { enable ->
        app.save { it.change("automatic" to enable, "manualProfile" to null,
            "selected" to (it.manualProfile?.id ?: it.text("selected"))) }
    }
    if (auto) {
        HorizontalDivider()
        Line(if (paused) "Resume automation" else "Pause automation",
            if (paused) "Follow your conditions again" else "Keep ${p.name} until you resume",
            if (paused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause, {
                app.save { it.change("manualProfile" to if (paused) null else p.id) }
            })
    }
}

@Composable
internal fun ProfileCopyChoice(name: String, copy: Boolean, change: (Boolean) -> Unit) {
    Panel {
        Toggle("Copy $name", if (copy) "Keep its connections, rules, filters, DNS and budgets. Usage starts at zero."
            else "Start empty. Traffic is blocked until you choose a mode.", copy, change)
    }
    Caption("Saved VPNs and Tailscale accounts are shared across profiles.")
}

@Composable
internal fun Profiles(app: NetApplication, cfg: Doc, p: Doc) {
    var edit by rememberMenuState<Doc?>(null)
    val auto = cfg.optBoolean("automatic")
    var automations by rememberMenuState(false)
    val actions = remember(cfg) { cfg.rows(AUTOMATIONS) }
    Panel {
        Pick(if (auto) "When nothing matches" else "Current profile", cfg.text("selected"), cfg.profiles.associate { it.id to it.name }) { id ->
            app.save { it.change("selected" to id) }
        }
        HorizontalDivider()
        AutomationControls(app, cfg, p)
    }
    Panel {
        val summary = if (actions.isEmpty()) "Switch profiles, VPNs or rules"
            else "${actions.count { it.optBoolean("enabled") }} of ${actions.size} enabled · Priority and history"
        Line("Automations", summary, Icons.Outlined.Bolt, { automations = true })
    }
    if (auto) Caption("Automations run first, then the first matching profile below.")
    if (automations) AutomationSheet(app, cfg, p) { automations = false }
    Section("Edit profiles")
    Panel {
        cfg.profiles.forEach { profile ->
            val pkg = profile.text("foreground")
            val conditions = profile.triggerSummary(cfg, if (pkg.isNotEmpty()) appDisplayName(pkg) else "")
            val selectedBy = actions.filter { it.operation == "profile" && it.targetId == profile.id }
                .joinToString(limit = 2) { it.name }
            val summary = joinFields(conditions, if (selectedBy.isEmpty()) "" else "Automation · $selectedBy")
            Line(profile.name, summary.ifEmpty { "Manual selection" }, Icons.Outlined.Edit, { edit = profile },
                leading = if (pkg.isNotBlank()) ({ AppIcon(pkg) }) else null)
        }
    }
    MainButton("New profile", icon = Icons.Outlined.Add) {
        edit = p.copyProfile(p.name)
    }
    edit?.let { old ->
        val existing = retain(old) { cfg.profiles.any { it.id == old.id } }
        Sheet(if (existing) "Edit profile" else "New profile", { edit = null }) {
            var draft by retain { mutableStateOf(if (existing) old else old.change("name" to "")) }
            var copy by retain { mutableStateOf(true) }
            var chooseApp by rememberMenuState(false)
            var remove by rememberMenuState(false)
            val hours = draft.text("hours")
            val pkg = draft.text("foreground")
            val validTime = hours.validHours()
            Field("Profile name", draft.name) { draft = draft.change("name" to it) }
            if (!existing) ProfileCopyChoice(old.name, copy) { copy = it }
            Disclosure("When to switch automatically", initiallyOpen = draft.hasConditions()) {
                Caption("All conditions must match. Leave blank for manual use.")
                Pick("Network", draft.text("trigger"), networks) {
                    draft = draft.change("trigger" to it)
                    if (it !in listOf("", "wifi")) draft = draft.withTrustedCondition("").change("wifi" to "")
                }
                if (draft.text("trigger") in listOf("", "wifi")) {
                    TrustedNetworkPicker(app, cfg, draft.text("trustedNetwork")) {
                        draft = draft.withTrustedCondition(it, false).change("wifi" to "")
                    }
                    if (draft.text("trustedNetwork").isEmpty()) {
                        Field("Wi-Fi name", draft.text("wifi")) { draft = draft.change("wifi" to it) }
                        if (draft.text("wifi").isNotBlank()) WifiNameAccess(app, cfg)
                    }
                }
                Field("Time period", hours, trailingIcon = { TimeFormatHelp() }) { draft = draft.change("hours" to it.trim()) }
                if (!validTime) RuleWarning("Enter two different times, e.g. 09:00-17:00.")
                Line("While an app is open", if (pkg.isEmpty()) "Any app" else appDisplayName(pkg), Icons.Outlined.Widgets, { chooseApp = true },
                    leading = if (pkg.isNotBlank()) ({ AppIcon(pkg) }) else null)
                if (pkg.isNotBlank()) {
                    TextButton(onClick = { draft = draft.change("foreground" to "") }) { Text("Clear app") }
                    if (!cfg.optBoolean("importance")) Caption("Turn on app state access in Permissions and app lock.")
                }
                Disclosure("Enter a package name") {
                    Field("Foreground package", pkg) { draft = draft.change("foreground" to it.trim()) }
                }
                if (!auto && draft.hasConditions()) Caption("Automatic switching is off.")
            }
            val duplicate = cfg.profileNameTaken(draft.name, draft.id)
            if (duplicate) RuleWarning("A profile already uses this name.")
            MainButton("Save profile", validTime && draft.name.isNotBlank() && !duplicate) {
                val base = if (existing || copy) draft else initial().profiles.single().withProfileDetails(draft)
                val submitted = base.change("name" to draft.name.trim())
                app.save(onSaved = { if (edit === old) edit = null }) { current ->
                    current.saveProfileDetails(if (existing) old else null, submitted)
                }
            }
            if (old.id != cfg.text("selected") && old.id != p.id && existing) {
                val views = remember(cfg, old) { cfg.groupViews(old).map { it.name } }
                if (views.isNotEmpty()) Caption("Remove this profile’s app groups from saved views first · " + views.joinToString())
                else TextButton(onClick = { remove = true }) { Text("Remove profile", color = MaterialTheme.colorScheme.error) }
            }
            if (remove) DecisionDialog("Remove ${old.name}?", "Deletes its rules and data budgets. Saved VPNs and Tailscale networks stay.", "Remove", { remove = false }) {
                app.save(onSaved = { edit = null }) {
                    if (it.groupViews(old).isNotEmpty()) throw InvalidSettings("A saved view uses this profile’s app groups.")
                    it.without("profiles", old.id)
                }
            }
            if (chooseApp) AppPicker(app, { chooseApp = false }) {
                draft = draft.change("foreground" to it)
                chooseApp = false
            }
        }
    }
}
