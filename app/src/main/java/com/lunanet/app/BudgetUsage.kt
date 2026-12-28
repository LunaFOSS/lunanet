package com.lunanet.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow

internal const val BUDGET_CHANNEL = "budgets"
internal const val OPEN_BUDGETS = "com.lunanet.app.BUDGETS"
private const val BUDGET_NOTICE = 47
private const val USAGE_FILE = "traffic-usage"
private fun Doc.watchesTraffic() = rows("rules").any { it.optBoolean("enabled") && it.text("trafficMetric").isNotEmpty() }
internal fun budgetKey(profileId: String, budgetId: String) = "$profileId/$budgetId"

internal fun Doc.budgetCycle(now: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day = optInt("day", 1)
    val dates = when (text("period")) {
        "week" -> {
            val start = today.minusDays((today.dayOfWeek.value - day + 7L) % 7)
            start to start.plusWeeks(1)
        }
        "month" -> {
            fun billingDate(month: YearMonth) = month.atDay(minOf(day, month.lengthOfMonth()))
            val current = YearMonth.from(today)
            val start = if (today < billingDate(current)) current.minusMonths(1) else current
            billingDate(start) to billingDate(start.plusMonths(1))
        }
        else -> today to today.plusDays(1)
    }
    return dates.first.atStartOfDay(zone).toInstant().toEpochMilli() to dates.second.atStartOfDay(zone).toInstant().toEpochMilli()
}

internal fun Doc.budgetStage(used: Long): Int {
    if (!optBoolean("enabled") || optInt("warn") == 0) return 0
    val max = getLong("limit")
    val percent = getInt("warn")
    // Round up to the next byte without multiplying the entire allowance.
    val threshold = max / 100 * percent + (max % 100 * percent + 99) / 100
    return when {
        used >= max -> 100
        used >= threshold -> percent
        else -> 0
    }
}

// Counters live outside both settings backups and Activity. Control can
// publish a final page while the settings worker is removing a budget.
internal class TrafficStore(private val app: NetApplication) {
    val totals = MutableStateFlow<Map<String, Doc>>(emptyMap())
    private var state = Doc()
    private var loaded = false
    private var pending = false
    private var writtenAt = 0L

    @Synchronized fun load(cfg: Doc) {
        if (loaded) return
        state = try {
            app.vault.read(USAGE_FILE)?.let(::Doc) ?: Doc()
        } catch (_: Exception) {
            app.error.value = "Couldn’t read data counters. Profiles that need them can’t start."
            return
        }
        loaded = true
        reconcile(cfg)
    }

    @Synchronized fun seed(profile: Doc, activeId: String? = null): Doc? {
        if (!profile.has(BUDGETS) && !profile.watchesTraffic()) return null
        if (!loaded) throw InvalidSettings("Data counters unavailable")
        if (profile.id == activeId) return null
        val page = state.optJSONObject(profile.id) ?: return null
        return page.change(BUDGETS to page.optJSONObject(BUDGETS)?.change())
    }

    @Synchronized fun reconcile(cfg: Doc) {
        if (!loaded || state.length() == 0) return
        val ids = cfg.profiles.associateBy { it.id }
        for (id in state.keys().asSequence().toList()) {
            val saved = state.getJSONObject(id)
            val profile = ids[id]
            val definitions = profile?.rows(BUDGETS).orEmpty().associateBy { it.id }
            val counters = saved.optJSONObject(BUDGETS) ?: Doc()
            for (key in counters.keys().asSequence().toList()) {
                val budget = definitions[key]
                if (budget == null || budget.text("reset") != counters.optJSONObject(key)?.text("reset")) {
                    counters.remove(key)
                    pending = true
                }
                if (budget?.optBoolean("enabled") != true || budget.optInt("warn") == 0 || !counters.has(key))
                    dismiss(budgetKey(id, key))
            }
            if (saved.has("windows") && profile?.watchesTraffic() != true) {
                saved.remove("windows")
                pending = true
            }
            if (!saved.has("windows") && counters.length() == 0) {
                state.remove(id)
                pending = true
            }
        }
        publish()
        persist(force = true)
    }

    private fun publish() {
        totals.value = buildMap {
            for (id in state.keys()) {
                val budgets = state.getJSONObject(id).optJSONObject(BUDGETS) ?: continue
                for (key in budgets.keys()) put(budgetKey(id, key), budgets.getJSONObject(key))
            }
        }
    }

    @Synchronized fun accept(result: Doc, stopping: Boolean = false) {
        val changed = result.optJSONObject("usage")
        if (changed != null) {
            val cfg = app.settings.value ?: return
            val profiles = cfg.profiles.associateBy { it.id }
            val now = System.currentTimeMillis()
            for (id in changed.keys()) {
                val profile = profiles[id] ?: continue
                val page = changed.getJSONObject(id)
                val counters = page.optJSONObject(BUDGETS) ?: Doc()
                val previous = state.optJSONObject(id)?.optJSONObject(BUDGETS)
                for (key in counters.keys().asSequence().toList()) {
                    val counter = counters.getJSONObject(key)
                    val b = profile.budget(key)
                    if (b == null || counter.text("reset") != b.text("reset")) {
                        counters.remove(key)
                        continue
                    }
                    val (start, end) = b.budgetCycle(now)
                    // A cycle can span two UTC offsets. Use Android's zone
                    // rules for its displayed boundaries and warning identity.
                    if (kotlin.math.abs(start - counter.optLong("start")) < 12 * 3600000L) {
                        counter.put("start", start).put("end", end)
                    }
                    val old = previous?.optJSONObject(key)
                    val prior = old?.takeIf { it.optLong("start") == start && it.text("reset") == b.text("reset") }
                        ?.let { b.budgetStage(it.optLong("used")) }
                    val stage = b.budgetStage(counter.optLong("used"))
                    val tag = budgetKey(id, key)
                    if (stage > (prior ?: 0)) notifyLimit(tag, b, stage)
                    else if (prior == null && old != null) dismiss(tag)
                }
                if (!profile.watchesTraffic()) page.remove("windows")
                if (page.has("windows") || counters.length() > 0) state.put(id, page) else state.remove(id)
            }
            publish()
            pending = true
        }
        persist(stopping)
    }

    private fun persist(force: Boolean) {
        if (!pending) return
        val now = SystemClock.elapsedRealtime()
        if (!force && writtenAt != 0L && now - writtenAt < 5000) return
        writtenAt = now
        try {
            if (state.length() == 0) app.vault.delete(USAGE_FILE)
            else app.vault.write(USAGE_FILE, state.toString())
            pending = false
        } catch (_: Exception) {
            // Keep enforcing in memory and retry on the next checkpoint.
            app.error.value = "Couldn’t save data counters. Recent usage may be lost on restart."
        }
    }

    private fun dismiss(tag: String) {
        try { app.getSystemService(NotificationManager::class.java).cancel(tag, BUDGET_NOTICE) }
        catch (_: RuntimeException) { /* Android notification service unavailable */ }
    }

    @SuppressLint("MissingPermission")
    private fun notifyLimit(tag: String, budget: Doc, stage: Int) {
        try {
            val manager = app.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(BUDGET_CHANNEL, "Data budgets", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java).setAction(OPEN_BUDGETS), PendingIntent.FLAG_IMMUTABLE)
            val message = when {
                stage < 100 -> "$stage% of the allowance used"
                budget.optBoolean("block") -> "Limit reached · Matching traffic blocked"
                else -> "Data limit reached"
            }
            val title = if (app.settings.value?.optBoolean("lock") == true) "Data budget" else budget.name
            manager.notify(tag, BUDGET_NOTICE, Notification.Builder(app, BUDGET_CHANNEL)
                .setContentTitle(title).setContentText(message).setSmallIcon(R.drawable.mono)
                .setLocalOnly(true).setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(open).setAutoCancel(true).build())
        } catch (_: RuntimeException) { /* The dashboard still shows the current usage. */ }
    }
}
