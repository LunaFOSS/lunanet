package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

internal class ActivityFilterHistoryTest {
    private val history = HistoryQuery()
    private val reader = history.withApps(setOf("example.reader"))

    @Test fun removingAnOlderChipKeepsItOutOfTheUndoStack() {
        val view = HistoryView(history)
        view.change(reader)
        view.change(view.query.toggle(HistoryFilter.WIFI))
        view.change(view.query.withCountries(setOf("GB")))
        view.change(view.query.withApps(emptySet()))
        view.back()
        assertEquals(history.toggle(HistoryFilter.WIFI), view.query)
        view.back()
        assertEquals(history, view.query)
        assertFalse(view.canUndo)
    }

    @Test fun enteringSearchIsOneStepAndCanPrecedeAnotherFilter() {
        val view = HistoryView(history)
        view.searching = true
        for (term in listOf("a", "ab", "abc")) view.search(term)
        view.change(view.query.toggle(HistoryFilter.TCP))
        view.back()
        assertEquals(history.copy(search = "abc"), view.query)
        view.back()
        assertFalse(view.searching)
        assertFalse(view.canUndo)
        assertEquals(history, view.query)
    }

    @Test fun nestedViewKeepsItsStartingScopeAndResetDiscardsOldSteps() {
        val parent = HistoryView(history)
        parent.change(history.groupByField(HistoryField.APP))
        val drill = parent.query.drillDown("example.reader")
        val nested = HistoryView(drill)
        nested.change(drill.toggle(HistoryFilter.UDP))
        nested.change(nested.query.withPeriod(HistoryPeriod.TODAY))
        nested.back()
        nested.back()
        assertEquals(drill, nested.query)
        assertFalse(nested.canUndo)
        assertTrue(parent.canUndo)
        parent.reset(history)
        assertFalse(parent.canUndo)
    }

    @Test fun committedEditsStayTogetherWhenFiltersAreReopenedOrCanceled() {
        val view = HistoryView(history)
        view.change(reader)
        val draft = reader.copy(filters = setOf(HistoryFilter.WIFI, HistoryFilter.BLOCKED), search = "notes")
        view.commit(draft)
        view.toggleFilters()
        view.back()
        assertFalse(view.filtering)
        assertEquals(draft, view.query)
        view.back()
        assertEquals(reader, view.query)
        view.back()
        assertFalse(view.canUndo)
    }

    @Test fun removingAChipManuallyAndReapplyingIsStillOneStep() {
        val view = HistoryView(history)
        view.toggleFilters()
        view.change(reader)
        view.change(history)
        assertFalse(view.canUndo)
        view.change(reader)
        view.back()
        assertEquals(history, view.query)
        view.back()
        assertFalse(view.filtering)
    }
}
