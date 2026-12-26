package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*

private val networks = mapOf("" to "Any connection", "wifi" to "Wi-Fi", "mobile" to "Mobile data", "ethernet" to "Ethernet")
@Composable
internal fun Profiles(app: NetApplication, cfg: Doc, p: Doc) {
    var edit by rememberMenuState<Doc?>(null)
    val auto = cfg.optBoolean("automatic")
    if (auto) Section("Using ${p.name}")
    Panel {
        if (cfg.manualProfile != null) {
            Line("Automation paused", "Resume automatic switching", Icons.Outlined.PlayArrow, {
                app.save { it.change("manualProfile" to null) }
            })
            HorizontalDivider()
        }
        Pick(if (auto) "When nothing matches" else "Current profile", cfg.text("selected"), cfg.profiles.associate { it.id to it.name }) { id ->
            app.save { it.change("selected" to id) }
        }
        val hint = when {
            !auto -> ""
            cfg.profiles.none { it.hasConditions() } -> "Edit a profile to set when it applies."
            else -> "Uses the first matching profile below."
        }
        Toggle("Switch automatically", hint, auto) { enable ->
            app.save { it.change("automatic" to enable, "manualProfile" to null,
                "selected" to (it.manualProfile?.id ?: it.text("selected"))) }
        }
    }
    Section("Edit profiles")
    Panel {
        cfg.profiles.forEach { profile ->
            val pkg = profile.text("foreground")
            val details = listOfNotNull(networks[profile.text("trigger")].takeIf { profile.text("trigger").isNotBlank() },
                profile.text("wifi"), profile.text("hours"), if (pkg.isNotBlank()) appDisplayName(pkg) else "").filter { it.isNotEmpty() }
            Line(profile.name, details.joinToString(" · ").ifEmpty { "Manual selection" }, Icons.Outlined.Edit, { edit = profile },
                leading = if (pkg.isNotBlank()) ({ AppIcon(pkg) }) else null)
        }
    }
    MainButton("Copy current profile", icon = Icons.Outlined.ContentCopy) {
        edit = p.copyProfile("")
    }
    edit?.let { old ->
        val existing = cfg.profiles.any { it.id == old.id }
        Sheet(if (existing) "Edit profile" else "New profile", { edit = null }) {
            var draft by remember { mutableStateOf(old) }
            var chooseApp by rememberMenuState(false)
            var remove by rememberMenuState(false)
            val hours = draft.text("hours")
            val pkg = draft.text("foreground")
            val validTime = hours.validHours()
            Field("Profile name", draft.name) { draft = draft.change("name" to it) }
            Disclosure("When to switch automatically", initiallyOpen = draft.hasConditions()) {
                Caption("All conditions must match. Leave blank for manual use.")
                Pick("Network", draft.text("trigger"), networks) { draft = draft.change("trigger" to it) }
                Field("Wi-Fi name", draft.text("wifi")) { draft = draft.change("wifi" to it) }
                if (draft.text("wifi").isNotBlank() && !cfg.optBoolean("readWifi")) Caption("Turn on Wi-Fi name access in Permissions and app lock.")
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
                val submitted = draft.change("name" to draft.name.trim())
                app.save(onSaved = { if (edit === old) edit = null }) { it.withProfile(submitted) }
            }
            if (old.id != cfg.text("selected") && old.id != p.id && existing) {
                val views = remember(cfg, old) { cfg.groupViews(old).map { it.name } }
                if (views.isNotEmpty()) Caption("Remove this profile’s app groups from saved views first · " + views.joinToString())
                else TextButton(onClick = { remove = true }) { Text("Remove profile", color = MaterialTheme.colorScheme.error) }
            }
            if (remove) DecisionDialog("Remove ${old.name}?", "Deletes its rules and keeps saved VPNs and Tailscale networks.", "Remove", { remove = false }) {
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
