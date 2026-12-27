package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun Doc.enabledRuleCount() = rows("rules").count { it.optBoolean("enabled") } +
    if (optBoolean("tailRoutes")) 1 else 0

internal fun Doc.profileSummary(profile: Doc): String {
    if (profile.awaitingMode()) return "Choose a mode on Home"
    val enabled = profile.activeIds.toSet()
    val active = connections.filter { it.id in enabled }
    val rules = profile.enabledRuleCount()
    val mode = modeOf(profile)
    return buildList {
        add(mode.title)
        if (mode == NetMode.CUSTOM) add(routeDescription(profile))
        else if (mode.vpn) add(routeName(profile.internet))
        else if (profile.internet == "direct") add(if (profile.optBoolean("noDirect"))
            "Traffic outside the VPN blocked" else "Regular internet · no VPN")
        val others = active.filter { it.id != profile.internet }
        if (others.size == 1) add(others.first().name)
        if (others.size > 1) add("${others.size} more connections")
        if (mode == NetMode.TAILSCALE && profile.internet == "block") add("Private only")
        if (rules > 0) add(if (rules == 1) "1 rule" else "$rules rules")
    }.joinToString(" · ")
}

@Composable
internal fun ProfileButton(cfg: Doc, p: Doc, click: () -> Unit) {
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    if (width < 360.dp * LocalDensity.current.fontScale) {
        CompactAction("Switch profile", Icons.Outlined.SwitchAccount, onClick = click)
        return
    }
    TextButton(onClick = click) {
        if (cfg.optBoolean("automatic") && cfg.manualProfile == null) {
            Icon(Icons.Outlined.Schedule, "Automatic switching", Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(if (cfg.profiles.size == 1) "Profiles" else p.name, Modifier.widthIn(max = 112.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.ExpandMore, "Switch profile")
    }
}

@Composable
internal fun ProfileSwitcher(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    var creating by rememberMenuState<Doc?>(null)
    var managing by rememberMenuState(false)
    var saving by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    val automatic = cfg.optBoolean("automatic")
    val following = automatic && cfg.manualProfile == null
    fun save(edit: (Doc) -> Doc) {
        if (saving) return
        saving = true
        problem = ""
        app.save(onSaved = close, onError = { problem = it; saving = false }, edit = edit)
    }
    SheetFrame("Switch profile", close) {
        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        SheetList {
            if (automatic) item {
                Line(if (following) "Automatic switching" else "Resume automatic switching",
                    if (following) "Using ${p.name}. Picking a profile pauses automation." else "Automation paused",
                    Icons.Outlined.Schedule, { if (following) close() else save { it.change("manualProfile" to null) } }) {
                    RadioButton(following, onClick = null)
                }
                HorizontalDivider()
            }
            items(cfg.profiles, key = { it.id }) { profile ->
                val current = !following && p.id == profile.id
                val detail = remember(cfg, profile) { cfg.profileSummary(profile) }
                Line(profile.name, detail, onClick = {
                    if (current) close() else save { it.switchProfile(profile.id) }
                }) { RadioButton(current, onClick = null) }
            }
            item {
                HorizontalDivider()
                Line("New profile", icon = Icons.Outlined.Add, onClick = { creating = p })
                Line("Manage profiles", "Edit profiles and automations", Icons.Outlined.Tune, { managing = true })
                if (problem.isNotBlank()) RuleWarning(problem)
            }
        }
    }
    creating?.let { source ->
        Sheet("New profile", { creating = null; problem = "" }) {
            var name by retain { mutableStateOf("") }
            var copy by retain { mutableStateOf(true) }
            Field("Profile name", name) { name = it; problem = "" }
            val duplicate = cfg.profileNameTaken(name)
            if (duplicate) RuleWarning("A profile already uses this name.")
            ProfileCopyChoice(source.name, copy) { copy = it }
            if (automatic) Caption("Switching to this profile pauses automation.")
            if (problem.isNotBlank()) RuleWarning(problem)
            MainButton("Create and switch", name.isNotBlank() && !duplicate && !saving) {
                val from = if (copy) source.id else null
                val label = name.trim()
                save { it.createAndSwitch(label, from) }
            }
        }
    }
    if (managing) Sheet("Profiles and automation", { managing = false }) { Profiles(app, cfg, p) }
}
