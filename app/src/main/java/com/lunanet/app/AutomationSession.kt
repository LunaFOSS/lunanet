package com.lunanet.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime

internal data class AutomationDecision(val label: String, val reason: String, val applied: Boolean = false,
    val remaining: Long? = null, val conditions: String = "")
internal data class AutomationEvent(val time: Long, val decision: AutomationDecision)
internal data class AutomationResult(
    val base: Doc, val effective: Doc, val decisions: Map<String, AutomationDecision>, val muted: Boolean,
    val controls: Map<String, String> = emptyMap(),
)

// Use elapsed time for delays and wall time for schedules. Never carry a timer
// through a service restart, permission loss, condition edit or manual override.
internal class AutomationSession {
    private class Timer(val since: Long) {
        var activated: Long? = null
        var left: Long? = null
        var applied = false
    }
    private class Action(val item: Doc, cfg: Doc) {
        val problem = cfg.automationProblem(item)
        val conditions = item.triggerSummary(cfg)
        val description = cfg.automationAction(item)
        val checks = when {
            item.text("trigger") == "unknownWifi" -> cfg.rows(TRUSTED).map { it.text("fingerprint") }.toSet()
            item.has("trustedNetwork") -> cfg.rows(TRUSTED).find { it.id == item.text("trustedNetwork") }?.text("fingerprint")
            else -> null
        }
        val keys = when (item.operation) {
            "profile", "mute" -> listOf(item.operation)
            "default" -> listOf("default", "link/${item.targetId}")
            "enable", "disable" -> listOf("rule/${item.targetId}")
            else -> listOf("link/${item.targetId}")
        }
    }

    private val timers = mutableMapOf<String, Timer>()
    private var previousBase: Doc? = null
    private var previousActions = emptyList<Doc>()
    private var previousResult: Doc? = null
    private var source: Doc? = null
    private var plan = emptyList<Action>()

    private fun prepare(cfg: Doc) {
        if (source === cfg) return
        val before = plan.associateBy { it.item.id }
        // Resolve the profile first so a scoped action can't run down its timer
        // while another profile is selected. Preserve priority within each pass.
        plan = cfg.rows(AUTOMATIONS).sortedBy { it.operation != "profile" }.map { Action(it, cfg) }
        val unchanged = plan.filter { action ->
            val old = before[action.item.id]
            old != null && old.item === action.item && old.checks == action.checks
        }
        timers.keys.retainAll(unchanged.mapTo(hashSetOf()) { it.item.id })
        source = cfg
    }

    fun evaluate(cfg: Doc, env: Doc, elapsed: Long, now: LocalTime = LocalTime.now()): AutomationResult {
        prepare(cfg)
        var base = cfg.scheduledProfile(env, now)
        val manual = cfg.manualProfile != null
        val enabled = cfg.optBoolean("automatic")
        val decisions = linkedMapOf<String, AutomationDecision>()
        val accepted = mutableListOf<Doc>()
        val claimed = mutableMapOf<String, Doc>()
        for (action in plan) {
            val item = action.item
            val issue = when {
                !enabled -> "Automatic switching is off"
                manual -> "Paused by manual selection"
                !item.optBoolean("enabled") -> "Off"
                item.scopeId.isNotEmpty() && item.scopeId != base.id -> "Outside selected profile"
                else -> action.problem ?: item.triggerMismatch(env, now)
            }
            val decision = if (issue != null) {
                timers.remove(item.id)
                AutomationDecision(item.name, issue)
            } else {
                val conflict = action.keys.firstNotNullOfOrNull { key ->
                    // Turning on a VPN also used as the default is compatible.
                    claimed[key]?.takeUnless { it.operation == "connect" && item.operation == "default" }
                }
                timed(item, env, elapsed, conflict)
            }
            decisions[item.id] = decision.copy(conditions = action.conditions,
                reason = if (decision.applied) joinFields(decision.reason, action.description) else decision.reason)
            if (!decision.applied) continue
            if (item.operation == "profile") base = cfg.profiles.first { it.id == item.targetId }
            action.keys.forEach { claimed[it] = item }
            if (item.operation != "profile" && item.operation != "mute") accepted.add(item)
        }
        val winner = claimed["profile"]
        if (enabled || plan.isNotEmpty()) {
            val reason = when {
                !enabled -> "Automatic switching is off"
                manual -> "Manual selection · Automation paused"
                winner != null -> "Selected by ${winner.name}"
                base.hasConditions() && base.triggerMismatch(env, now) == null &&
                    (base.text("foreground").isEmpty() || base.text("foreground") in env.values("foreground")) ->
                    "Profile conditions matched · ${base.triggerSummary(cfg)}"
                else -> "No matching profile · Using fallback"
            }
            decisions["profile"] = AutomationDecision(base.name, reason, true)
        }
        // Identity is significant to the native controller. Reuse the immutable
        // policy as long as only a countdown or a diagnostic changed.
        val effective = if (base === previousBase && previousActions == accepted) requireNotNull(previousResult)
            else base.applyActions(accepted)
        previousBase = base
        previousActions = accepted
        previousResult = effective
        return AutomationResult(base, effective, decisions, "mute" in claimed, claimed.mapValues { it.value.name })
    }

    private fun timed(item: Doc, env: Doc, elapsed: Long, conflict: Doc?): AutomationDecision {
        val pkg = item.text("foreground")
        val active = pkg.isBlank() || pkg in env.values("foreground")
        val old = timers[item.id]
        val delay = item.optLong("delay") * 1000
        val limit = item.optLong("duration") * 1000
        val hold = item.optLong("hold") * 1000
        fun end(reason: String): AutomationDecision {
            timers.remove(item.id)
            return AutomationDecision(item.name, reason)
        }
        if (!active) {
            if (pkg !in env.values("backgroundApps")) return end("App state unavailable")
            if (old?.applied != true || hold == 0L) return end("App isn’t in the foreground")
        }
        val timer = old ?: Timer(elapsed).also { timers[item.id] = it }
        val waiting = delay - (elapsed - timer.since)
        if (waiting > 0) return AutomationDecision(item.name, "Waiting to start", remaining = waiting)
        val expires = timer.activated?.let { limit - (elapsed - it) }?.takeIf { limit > 0 }
        if (expires != null && expires <= 0) {
            if (!active) return end("App isn’t in the foreground")
            return AutomationDecision(item.name, "Time limit reached · Waiting for conditions to reset")
        }
        if (conflict != null) {
            timer.applied = false
            return AutomationDecision(item.name, "Higher priority · ${conflict.name}")
        }
        timer.applied = true
        if (active) {
            if (timer.activated == null) timer.activated = elapsed
            timer.left = null
            return AutomationDecision(item.name, "Active", true, expires ?: limit.takeIf { it > 0 })
        }
        val left = timer.left ?: elapsed.also { timer.left = it }
        val remaining = hold - (elapsed - left)
        if (remaining <= 0) return end("Closing delay ended")
        return AutomationDecision(item.name, "App closed · Restoring soon", true, minOf(remaining, expires ?: remaining))
    }
}

// Publish only installed actions. History is bounded and never written to disk.
internal class AutomationMonitor {
    val result = MutableStateFlow<AutomationResult?>(null)
    val history = MutableStateFlow<List<AutomationEvent>>(emptyList())

    fun publish(next: AutomationResult, time: Long = System.currentTimeMillis()) {
        val old = result.value
        if (next == old) return
        val changes = next.decisions.mapNotNull { (id, decision) ->
            val entry = decision.copy(remaining = null)
            if (old?.decisions?.get(id)?.copy(remaining = null) == entry) null else AutomationEvent(time, entry)
        }
        if (changes.isNotEmpty()) history.update { (changes.asReversed() + it).take(150) }
        result.value = next
    }

    fun reset() {
        result.value = null
        history.value = emptyList()
    }
}

internal fun NetApplication.currentProfile(cfg: Doc, env: Doc): Doc {
    val applied = automation.result.value?.base
    return if (cfg.manualProfile == null && cfg.optBoolean("automatic") && cfg.has(AUTOMATIONS) &&
        applied != null && applied in cfg.profiles) applied else cfg.profile(env)
}

@Composable
internal fun NetApplication.liveProfile(cfg: Doc, p: Doc): Doc {
    val result = automation.result.collectAsStateWithLifecycle()
    return remember(cfg, p, result) {
        derivedStateOf { result.value?.takeIf { it.base === p && p in cfg.profiles }?.effective ?: p }
    }.value
}

@Composable
internal fun NetApplication.automationControls(p: Doc): Map<String, String> {
    val result = automation.result.collectAsStateWithLifecycle()
    return remember(p, result) {
        derivedStateOf { result.value?.takeIf { it.base === p }?.controls.orEmpty() }
    }.value
}
