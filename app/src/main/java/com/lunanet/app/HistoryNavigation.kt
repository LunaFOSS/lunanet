package com.lunanet.app

import androidx.compose.runtime.*

internal enum class ActivityDestination { REPORTS, BOOKMARKS, SAVED_VIEWS, ALERT_HISTORY, FILTERS, DATA_USAGE, BUDGETS }

// Keep investigation state in memory across tab switches. Never put searches,
// destination names or captured records in Android's saved instance state.
internal class HistoryNavigation {
    var source by mutableStateOf(HistorySource.EVENTS)
    private val views = HistorySource.entries.associateWith {
        mutableStateListOf(HistoryView(it.defaultQuery))
    }
    val path get() = views.getValue(source)

    var destination by mutableStateOf<ActivityDestination?>(null)
        private set

    fun open(target: ActivityDestination) {
        destination = when (target) {
            ActivityDestination.DATA_USAGE -> { source = HistorySource.DAILY; null }
            ActivityDestination.BUDGETS -> { source = HistorySource.DAILY; target }
            ActivityDestination.FILTERS -> {
                val view = path.last()
                if (view.editor == null) view.editor = ActivityFilterDraft(view.query)
                null
            }
            else -> target
        }
    }

    fun opened(target: ActivityDestination) {
        if (destination == target) destination = null
    }

    fun openSaved(view: SavedActivityView) = openQuery(view.source, view.query, view.id)

    fun openQuery(next: HistorySource, query: HistoryQuery, id: String? = null) {
        val prior = source
        source = next
        path.add(HistoryView(query, id, prior))
    }

    fun closeView() {
        if (path.size > 1) path.removeAt(path.lastIndex).returnTo?.let { source = it }
        else if (path.last().savedId != null) exitSaved()
    }

    // Explicit exit starts fresh on this tab. Back instead retraces visits,
    // including a saved view opened from the other tab.
    fun exitSaved() {
        path.clear()
        path.add(HistoryView(source.defaultQuery))
    }

    fun forgetSaved(id: String) {
        for (stack in views.values) for (visit in stack) {
            if (visit.savedId == id) visit.savedId = null
        }
    }

    fun openEvent(id: String) {
        val details = path.last().details
        if (details.lastOrNull()?.id != id) details.add(HistoryVisit(id, HistorySource.EVENTS))
    }
}

internal class HistoryView(initial: HistoryQuery, saved: String? = null, val returnTo: HistorySource? = null) {
    var savedId by mutableStateOf(saved)
    var query by mutableStateOf(initial)
        private set
    private val previous = mutableStateListOf<HistoryQuery>()
    private var openedAt = 0
    val canUndo get() = previous.isNotEmpty()
    var searching by mutableStateOf(false)
    var focusSearch = false
    var filtering by mutableStateOf(false)
        private set
    var editor by mutableStateOf<ActivityFilterDraft?>(null)
    var filterTab by mutableStateOf(HistoryTab.APPS)
    var totalsExpanded by mutableStateOf(false)
    var selectedCountry by mutableStateOf<String?>(null)
    val map by lazy { TrafficMapState() }
    // Status, toolbar, filters and the map precede the country rows.
    val countryHeights by lazy { ListHeights(4) }
    val details = mutableStateListOf<HistoryVisit>()
    var index = 0
    var offset = 0

    fun toggleFilters() {
        filtering = !filtering
        openedAt = previous.size
    }

    fun reset(next: HistoryQuery, saved: String? = null) {
        previous.clear()
        openedAt = 0
        savedId = saved
        query = next
        searching = false
    }

    fun search(text: String) {
        // A run of keystrokes counts as one edit, even when separated by live refreshes.
        val next = query.copy(search = text)
        if (text.isEmpty()) {
            query = next
            removeChoices { it.copy(search = "") }
        } else if (previous.lastOrNull()?.copy(search = query.search) == query) query = next
        else commit(next)
    }

    fun change(next: HistoryQuery) {
        if (query == next) return
        val remove = query.removalsTo(next)
        if (remove != null) {
            query = next
            removeChoices(remove)
        } else if (previous.lastOrNull() == next) {
            query = previous.removeAt(previous.lastIndex)
            openedAt = minOf(openedAt, previous.size)
        } else commit(next)
    }

    // Applying the full editor is one operation, however many fields changed.
    fun commit(next: HistoryQuery) {
        if (query == next) return
        previous.add(query)
        query = next
    }

    // Group edits outside Activity affect open filters and their Back history
    // without becoming a filter edit of their own.
    fun refreshGroups(cfg: Doc) {
        query = query.resolveGroup(cfg)
        for (index in previous.indices) {
            val old = previous[index]
            val next = old.resolveGroup(cfg)
            if (next !== old) previous[index] = next
        }
        editor?.let { it.query = it.query.resolveGroup(cfg) }
    }

    private fun removeChoices(remove: (HistoryQuery) -> HistoryQuery) {
        // Deselecting an earlier chip must not resurrect it when a later one is undone.
        var newer = query
        for (i in previous.indices.reversed()) {
            val remaining = remove(previous[i])
            if (remaining == newer) {
                previous.removeAt(i)
                if (i < openedAt) openedAt--
            } else previous[i] = remaining
            newer = remaining
        }
    }

    fun back() {
        when {
            filtering && previous.size <= openedAt -> toggleFilters()
            searching && query.search.isEmpty() -> searching = false
            canUndo -> {
                query = previous.removeAt(previous.lastIndex)
                if (query.search.isEmpty()) searching = false
            }
            searching -> {
                searching = false
                search("")
            }
        }
    }
}

internal class HistoryVisit(val id: String, val source: HistorySource) {
    val sheet = SheetVisit()
}
