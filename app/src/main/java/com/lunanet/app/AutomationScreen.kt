package com.lunanet.app

import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray

@Composable
internal fun AutomationSummary(app: NetApplication, cfg: Doc, p: Doc) {
    if (!cfg.has(AUTOMATIONS)) return
    val current by app.automation.result.collectAsStateWithLifecycle()
    val active = current?.takeIf { it.base === p }?.decisions?.filter { (id, state) ->
        state.applied && id != "profile"
    }.orEmpty()
    var open by rememberMenuState(false)
    if (active.isNotEmpty()) {
        Line("Automation active", active.values.joinToString(limit = 2) { it.label },
            Icons.Outlined.Bolt, { open = true })
    }
    if (open) AutomationSheet(app, cfg, p) { open = false }
}

@Composable
internal fun AutomationSheet(app: NetApplication, cfg: Doc, p: Doc, close: () -> Unit) {
    val result by app.automation.result.collectAsStateWithLifecycle()
    val items = remember(cfg) { cfg.rows(AUTOMATIONS) }
    var editor by rememberMenuState<Doc?>(null)
    var history by rememberMenuState(false)
    val auto = cfg.optBoolean("automatic")
    Sheet("Automations", close, titleAction = {
        HelpButton("How automations work") {
            Line("While Luna Net is running", "Luna checks your conditions when the network changes and about once a second. The first matching profile action wins, followed by the profile schedules and fallback.")
            Line("Priority", "Actions for different settings run together. For the same setting, the first eligible action wins. Use Priority in the editor to move an action.")
            Line("Controlled switches", "Network and Rules show the active setting. Pause automation to change a switch controlled by an action.")
            Line("Temporary changes", "When the conditions end, your saved settings take over. Global protections always apply. To pause everything, choose a profile manually.")
        }
    }) {
        Panel {
            AutomationControls(app, cfg, p)
            HorizontalDivider()
            val selection = result?.takeIf { auto && cfg.manualProfile == null && it.base === p }
                ?.decisions?.get("profile")?.reason
            Line("Automation history", selection ?: "This session", Icons.Outlined.History, { history = true })
        }
        MainButton("Add automation", items.size < 128, Icons.Outlined.Add) {
            editor = doc("id" to newId(), "action" to "profile", "enabled" to true)
        }
        if (items.isEmpty()) Caption("For example, switch profiles at home or connect a VPN while an app is open.")
        for ((index, item) in items.withIndex()) key(item.id) {
            val state = result?.decisions?.get(item.id)
            val issue = remember(cfg, item) { cfg.automationProblem(item) }
            val status = when {
                issue != null -> issue
                !item.optBoolean("enabled") -> "Off"
                !auto -> "Paused · Automatic switching is off"
                cfg.manualProfile != null -> "Paused by manual selection"
                state == null -> "Ready when Luna Net starts"
                else -> joinFields(state.reason, state.remaining?.let { historyDuration(it) }.orEmpty())
            }
            val pkg = item.text("foreground")
            val trigger = item.triggerSummary(cfg, if (pkg.isEmpty()) "" else appDisplayName(pkg))
            val summary = if (state?.applied == true && auto && cfg.manualProfile == null) trigger
                else joinFields(trigger, remember(cfg, item) { cfg.automationAction(item) })
            Panel {
                Line("${index + 1}. ${item.name}", summary,
                    leading = if (pkg.isEmpty()) null else ({ AppIcon(pkg) }),
                    description = status, onClick = { editor = item }) {
                    Switch(item.optBoolean("enabled"), { enabled ->
                        app.save { current -> current.saveAutomation(item, item.change("enabled" to enabled), index) }
                    })
                }
            }
        }
    }
    if (history) AutomationHistory(app) { history = false }
    editor?.let { item -> AutomationEditor(app, cfg, p, item) { if (editor === item) editor = null } }
}

@Composable
internal fun AutomationHistory(app: NetApplication, close: () -> Unit) {
    val history by app.automation.history.collectAsStateWithLifecycle()
    SheetFrame("Automation history", close, titleAction = {
        if (history.isNotEmpty()) CompactAction("Clear automation history", Icons.Outlined.Delete) {
            app.automation.history.value = emptyList()
        }
    }) {
        SheetList {
            item { Caption("The last 150 changes are cleared when Luna Net stops.") }
            if (history.isEmpty()) item { Caption("No decisions yet.") }
            items(history) { event ->
                val decision = event.decision
                Line(decision.label, joinFields(learningTime(event.time), decision.reason, decision.conditions),
                    if (decision.applied) Icons.Outlined.CheckCircle else Icons.Outlined.RemoveCircleOutline)
            }
        }
    }
}

private fun Doc.saveAutomation(old: Doc?, item: Doc?, index: Int): Doc {
    val items = rows(AUTOMATIONS).toMutableList()
    if (old != null && !items.remove(old)) throw InvalidSettings("This automation changed. Open it again.")
    if (item != null) {
        if (item.optBoolean("enabled")) automationProblem(item)?.let { throw InvalidSettings(it) }
        if (items.size >= 128) throw InvalidSettings("You can save up to 128 automations.")
        items.add(index.coerceIn(0, items.size), item)
    }
    return change(AUTOMATIONS to if (items.isEmpty()) null else JSONArray(items))
}

@Composable
private fun AutomationEditor(app: NetApplication, cfg: Doc, p: Doc, item: Doc, close: () -> Unit) {
    val old = retain { cfg.rows(AUTOMATIONS).find { it.id == item.id } }
    val positions = remember(cfg, old) { (1..cfg.rows(AUTOMATIONS).size + (if (old == null) 1 else 0)).associate { "$it" to "$it" } }
    var priority by retain { mutableIntStateOf(if (old == null) positions.size else cfg.rows(AUTOMATIONS).indexOf(item) + 1) }
    var draft by retain { mutableStateOf(item) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var delete by rememberMenuState(false)
    fun edit(value: Doc) { draft = value; error = "" }
    fun submit(value: Doc?) {
        val position = priority - 1
        saving = true
        app.save(onSaved = close, onError = { saving = false; error = it }) { current ->
            if (current.opt(AUTOMATIONS) !== cfg.opt(AUTOMATIONS)) throw InvalidSettings("The automations changed. Reopen the editor.")
            current.saveAutomation(old, value, position)
        }
    }
    Sheet(if (old == null) "New automation" else "Edit automation", close) {
        Field("Name", draft.name, placeholder = "e.g. At home") { edit(draft.change("name" to it)) }
        PageColumns(first = {
            Section("When")
            AutomationConditions(app, cfg, draft, ::edit)
        }, second = {
            Section("Then")
            AutomationAction(cfg, p, draft, ::edit)
            val timing = listOf("delay", "hold", "duration").any { draft.optInt(it) > 0 }
            Disclosure("Timing and priority", if (timing) "Custom timing · Priority $priority" else "Immediately · Priority $priority") {
                if (positions.size > 1) Pick("Priority", priority.toString(), positions, "Position 1 runs first.") { priority = it.toInt() }
                TimeChoice("Start after", draft.optInt("delay"), limit = 86400) { edit(draft.change("delay" to it)) }
                if (draft.text("foreground").isNotEmpty()) {
                    TimeChoice("Restore after closing app", draft.optInt("hold"),
                        "Reopening the app cancels the countdown. Other conditions must still match.", limit = 86400) { edit(draft.change("hold" to it)) }
                }
                TimeChoice("Maximum time active", draft.optInt("duration"), "After expiry, the conditions must reset before it can run again.",
                    "Until conditions end", 86400) { edit(draft.change("duration" to it)) }
            }
        })
        if (!cfg.optBoolean("automatic")) Caption("Turn on “Switch automatically” after saving to run this action.")
        else if (cfg.manualProfile != null) Caption("Resume automation after saving to run this action.")
        if (error.isNotBlank()) RuleWarning(error)
        MainButton("Save automation", !saving) {
            val value = draft.change("name" to draft.name.trim())
            val problem = cfg.automationProblem(value)
            if (problem != null) error = problem else submit(value)
        }
        if (old != null) TextButton({ delete = true }, enabled = !saving) {
            Text("Remove automation", color = MaterialTheme.colorScheme.error)
        }
    }
    if (delete) DecisionDialog("Remove automation?", item.name, "Remove", { delete = false }) {
        delete = false
        submit(null)
    }
}

@Composable
private fun AutomationConditions(app: NetApplication, cfg: Doc, draft: Doc, edit: (Doc) -> Unit) {
    var picking by rememberMenuState(false)
    val pkg = draft.text("foreground")
    Panel {
        Pick("Network", draft.text("trigger"), triggerNetworks) {
            var value = draft.change("trigger" to it)
            if (it !in listOf("", "wifi")) value = value.withTrustedCondition("").change("wifi" to null)
            edit(value)
        }
        if (draft.text("trigger") in listOf("", "wifi")) {
            TrustedNetworkPicker(app, cfg, draft.text("trustedNetwork")) { edit(draft.withTrustedCondition(it).change("wifi" to null)) }
            if (draft.text("trustedNetwork").isNotEmpty()) {
                Toggle("Outside this network", "Runs only when Luna Net can confirm you’re elsewhere.", draft.optBoolean("exceptTrustedNetwork")) {
                    edit(draft.change("exceptTrustedNetwork" to it))
                }
            } else Disclosure("Wi-Fi name", draft.text("wifi")) {
                Field("Exact name", draft.text("wifi")) { edit(draft.change("wifi" to it)) }
                WifiNameAccess(app, cfg)
            }
        } else if (draft.text("trigger") == "unknownWifi")
            Caption("Includes any Wi-Fi Luna can’t verify, even when Android hides the name.")
        Line("While an app is open", if (pkg.isEmpty()) "Any app" else appDisplayName(pkg), Icons.Outlined.Widgets, { picking = true },
            leading = if (pkg.isEmpty()) null else ({ AppIcon(pkg) }))
        if (pkg.isNotEmpty()) {
            if (!cfg.optBoolean("importance") || !app.usage) Caption("Enable App state access in Permissions and app lock.")
            TextButton({ edit(draft.change("foreground" to null, "hold" to null)) }) { Text("Clear app") }
        }
        Disclosure("Time and device", draft.text("hours"), initiallyOpen = triggerStates.keys.any { draft.has(it) }) {
            Field("Time period", draft.text("hours"), trailingIcon = { TimeFormatHelp() }) { edit(draft.change("hours" to it.trim())) }
            if (!draft.text("hours").validHours()) RuleWarning("Enter two different times, e.g. 09:00-17:00.")
            for ((key, labels) in triggerStates) {
                Pick(labels.first(), draft.text(key), mapOf("" to "Any", "yes" to labels[1], "no" to labels[2])) {
                    edit(draft.change(key to it.ifEmpty { null }))
                }
            }
        }
    }
    if (picking) AppPicker(app, { picking = false }) {
        edit(draft.change("foreground" to it))
        picking = false
    }
}

@Composable
private fun AutomationAction(cfg: Doc, p: Doc, draft: Doc, edit: (Doc) -> Unit) {
    val profiles = cfg.profiles.associate { it.id to it.name }
    Panel {
        Pick("Action", draft.operation, automationActions) {
            if (it != draft.operation) edit(draft.change("action" to it, "target" to null,
                "profileId" to if (it == "enable" || it == "disable") p.id else null))
        }
        if (draft.operation != "profile") {
            Pick("In profile", draft.scopeId, if (draft.ruleAction) profiles else mapOf("" to "Any profile") + profiles) {
                edit(draft.change("profileId" to it, "target" to if (draft.ruleAction) null else draft.targetId))
            }
        }
        if (draft.operation != "mute") {
            val (title, options) = when (draft.operation) {
                "profile" -> "Profile" to profiles
                "enable", "disable" -> "Rule" to cfg.profiles.find { it.id == draft.scopeId }?.rows("rules").orEmpty()
                    .associate { it.id to it.name }
                else -> "Connection" to cfg.connections.filter { draft.operation != "default" || it.isVpn && it.canCarryInternet() }
                    .associate { it.id to joinFields(it.name, if (it.isTail) "Tailscale" else it.text("provider")) }
            }
            if (options.isEmpty()) Caption("No available ${title.lowercase()} in this setup.")
            else Pick(title, draft.targetId, options, placeholder = "Choose…".takeIf { draft.targetId.isEmpty() }) {
                edit(draft.change("target" to it))
            }
        }
    }
    when (draft.operation) {
        "connect" -> Caption("Turns on the connection. Your existing rules choose which traffic uses it.")
        "default" -> Caption("Turns on the VPN and uses it for unmatched traffic. DNS and backup settings still apply.")
        "disconnect" -> Caption("Traffic that needs this connection can use its configured backup or be blocked.")
        "mute" -> Caption("Activity alerts still appear inside Luna Net.")
        "disable" -> Caption("Disabling a block can allow traffic. Global protections still apply.")
        else -> Caption("When conditions end, Luna restores your saved settings.")
    }
}
