package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

class CellularSurveyTest {
    private val survey = CellularSurvey()
    private val first = CellularSim(7, true, 0, signals = listOf(RadioSignal("LTE", -89)))
    private val second = CellularSim(4, false, 1, signals = listOf(RadioSignal("LTE", -100)))
    private val report = CellularReport(CellularAccess(true, true), LinkType.WIFI, listOf(first, second))

    @Test fun changingDataSimAndSlotOrderKeepsTheSelectedHistoryOnItsSubscription() {
        survey.accept(report, 1000, 1000)
        val selected = survey.observations(7)
        val switched = report.copy(sims = listOf(second.copy(dataSim = true, slot = 0),
            first.copy(dataSim = false, slot = 1)))
        survey.accept(switched, 4000, 4000)
        assertEquals(7, survey.selected?.id)
        assertSame(selected, survey.observations(7))
        assertEquals("Data SIM role changed", selected.history.changes(0).single().title)
        assertEquals(-89, selected.history.readings(0).getValue("LTE").single().dbm)

        survey.accept(switched.copy(sims = switched.sims.take(1)), 7000, 7000)
        assertEquals(4, survey.selected?.id)
        survey.accept(switched, 10000, 10000)
        assertNotSame(selected, survey.observations(7))
        assertEquals(4, survey.selected?.id)
    }

    @Test fun revocationWhileAwayDropsThePreviousCellAndHandoverHistory() {
        survey.accept(report, 1000, 1000)
        val cell = RadioCell(first.signals.single(), true, 1, 2000, "00102", "21", 6, 42, 600, listOf(2))
        survey.observations(7).cells = listOf(cell)
        survey.accept(report, 4000, 4000)
        survey.observations(7).cells = listOf(cell.copy(stampMs = 6000, cellId = "35"))
        survey.accept(report, 7000, 7000)
        assertTrue(survey.observations(7).history.changes(0).isNotEmpty())
        survey.pause()
        assertNull(survey.report)
        survey.accept(report.copy(access = CellularAccess(sims = true)), 10000, 10000)
        val fresh = survey.observations(7)
        assertNull(fresh.cells)
        assertTrue(fresh.history.latest!!.cells.isEmpty())
        assertTrue(fresh.history.changes(0).isEmpty())
    }
}
