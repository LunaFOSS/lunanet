package com.lunanet.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray

internal class ActivityChanges {
    val updated = linkedSetOf<String>()
    val removed = mutableSetOf<String>()
}

// Only references to saved, completed events can go to disk. A threshold may
// include traffic seen while saving was paused, so its figures stay in memory.
internal data class AlertRecord(
    val token: String, val viewId: String, val eventId: String, val kind: AlertKind, val time: Long,
    val saved: Boolean, val value: String = "", val amount: Long = 0, val prior: Long = 0,
    val compared: Int = 0, val since: Long? = null,
) {
    fun encode() = doc("id" to token, "view" to viewId, "event" to eventId, "kind" to kind.name, "time" to time)

    companion object {
        fun decode(row: Doc) = AlertRecord(row.id, row.getString("view"), row.getString("event"),
            AlertKind.valueOf(row.getString("kind")), row.getLong("time"), true)
    }
}

private const val FILE = "activity-alerts"
internal const val ALERT_LIMIT = 500

internal fun List<AlertRecord>.reconcile(
    views: Set<String>, updates: Map<String, HistoryEntry>, removed: Set<String>, full: Boolean,
): List<AlertRecord> = mapNotNull { record ->
    val row = updates[record.eventId]
    when {
        record.viewId !in views || record.eventId in removed || (full && row == null) -> null
        !record.saved && row != null && row.diskId > 0 -> record.copy(saved = true)
        else -> record
    }
}

private class AlertPoll(val cfg: Doc, var state: HistoryState, val reset: Boolean, val muted: Boolean) {
    val events = linkedMapOf<String, HistoryEntry>()
    val removed = mutableSetOf<String>()
}

// Separate from both the packet engine and the history writer. Coalesce polls
// during a long initial scan without retaining a timeline snapshot per second.
internal class ActivityAlerts(private val app: NetApplication) {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val evaluator = AlertEvaluator()
    private val notices = AlertNotices(app)
    private val labels = mutableMapOf<String, String>()
    private var pending: AlertPoll? = null
    private var previousViews: ActivityViewInputs? = null
    private var views = emptyList<SavedActivityView>()
    private var revision = -1
    private var countries: HistoryCountries? = null
    private var lookups: ActivityLookups? = null
    private var retained = emptyList<AlertRecord>()
    private var written = emptyList<AlertRecord>()
    val records = MutableStateFlow<List<AlertRecord>>(emptyList())
    val ready = MutableStateFlow(false)
    val error = MutableStateFlow("")

    // History can skip collecting deltas entirely on phones without saved views.
    val hasViews get() = (app.settings.value?.optJSONArray("activityViews")?.length() ?: 0) > 0

    @Synchronized
    fun submit(state: HistoryState, updated: List<HistoryEntry>, removed: Set<String>, reset: Boolean): Boolean {
        val cfg = app.settings.value ?: return false
        val muted = app.automation.result.value?.muted == true
        val poll = pending?.takeIf {
            !reset && !it.reset && it.events.isNotEmpty() && it.cfg === cfg && it.muted == muted &&
                it.state.sessionStart == state.sessionStart && it.state.options == state.options
        } ?: AlertPoll(cfg, state, reset, muted).also { fresh ->
            pending = fresh
            worker.launch {
                synchronized(this@ActivityAlerts) { if (pending === fresh) pending = null }
                try {
                    process(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    evaluator.reset()
                    error.value = "Couldn’t check Activity alerts."
                } finally {
                    ready.value = true
                }
            }
        }
        poll.state = state
        for (event in updated) poll.events[event.id] = event
        poll.removed.addAll(removed)
        for (id in removed) poll.events.remove(id)
        return true
    }

    fun clear() {
        synchronized(this) { pending = null }
        worker.launch { publish(emptyList(), clear = true) }
    }

    private fun process(poll: AlertPoll) {
        val cfg = poll.cfg
        val state = poll.state
        val initializing = !ready.value
        if (initializing) {
            written = app.vault.read(FILE)?.let { text ->
                val items = JSONArray(text)
                List(items.length()) { AlertRecord.decode(items.getJSONObject(it)) }
            }.orEmpty()
            retained = written
            notices.restore()
        }
        val definitions = cfg.activityViewInputs()
        val edited = initializing || previousViews != definitions
        if (edited) views = cfg.activityViews()
        previousViews = definitions
        val enabled = views.filter { it.alert?.enabled == true }
        val ids = views.mapTo(mutableSetOf()) { it.id }
        val full = initializing || poll.reset
        val updates = if (full && retained.isNotEmpty()) {
            val wanted = retained.mapTo(mutableSetOf()) { it.eventId }
            state.events.asSequence().filter { it.id in wanted }.associateBy { it.id }
        } else poll.events
        val kept = retained.reconcile(ids, updates, poll.removed, full)
        if (full || edited) {
            labels.clear()
            countries = null
            lookups = null
        }
        if (full || enabled.isEmpty()) evaluator.reset()
        if (enabled.isEmpty()) {
            if (initializing || edited || kept != retained || error.value.isNotEmpty()) publish(kept)
            return
        }
        val version = app.databases.revision.value
        val reload = revision != version
        if (reload || countries == null) {
            revision = version
            val databases = app.ipDatabases.value
            countries = HistoryCountries(databases::country)
            lookups = ActivityLookups(databases, ActivityTrackers { app.noBackupFilesDir })
        }
        if (enabled.any { it.query.search.isNotBlank() }) {
            val rows = if (full || edited || reload || labels.isEmpty()) state.events else poll.events.values
            for (row in rows) labels.getOrPut(row.app) { app.packageManager.labelForApp(row.app) }
        }
        val now = System.currentTimeMillis()
        val hits = evaluator.update(enabled, state, poll.events.values.toList(), poll.removed, now,
            labels = labels, countries = countries, lookups = lookups, revision = version, recent = kept)
        val additions = hits.takeLast(ALERT_LIMIT).asReversed().map { hit ->
            AlertRecord(newId(), hit.view.id, hit.event.id, requireNotNull(hit.view.alert).kind, now,
                hit.event.diskId > 0, hit.value, hit.amount, hit.prior, hit.compared, hit.since)
        }
        if (initializing || edited || additions.isNotEmpty() || kept != retained || error.value.isNotEmpty()) {
            publish(additions + kept)
        }
        // A busy worker can finish after the automation has ended.
        if (poll.muted) return
        for ((id, batch) in additions.groupBy { it.viewId }) {
            val view = enabled.first { it.id == id }
            if (app.automation.result.value?.muted != true) notices.show(view, batch.first(), batch.size)
        }
    }

    private fun publish(next: List<AlertRecord>, clear: Boolean = false) {
        // Temporary activity must not evict earlier saved alerts. Show the
        // newest 500 while preserving the saved baseline across a pause.
        val visible = next.take(ALERT_LIMIT)
        val saved = next.filter { it.saved }.take(ALERT_LIMIT)
        retained = if (next.size <= ALERT_LIMIT) next else visible + saved.drop(visible.count { it.saved })
        records.value = visible
        notices.retain(visible, views)
        try {
            if (clear || saved != written) {
                if (saved.isEmpty()) app.vault.delete(FILE)
                else app.vault.write(FILE, JSONArray(saved.map { it.encode() }).toString())
                written = saved
            }
            error.value = ""
        } catch (_: Exception) {
            error.value = if (saved.isEmpty()) "Couldn’t clear saved alerts. Try again."
                else "Couldn’t save alert history. Check free space."
        }
    }
}
