package com.lunanet.app

import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

private enum class CellularPage(val title: String) {
    SIGNAL("Signal"), CELLS("Cells"), HISTORY("History"), SIMS("SIMs")
}

@Composable
internal fun CellularAnalyzer(app: NetApplication, cfg: Doc, close: () -> Unit) {
    val survey = retain { CellularSurvey() }
    val owner = LocalActivity.current as? LifecycleOwner ?: LocalLifecycleOwner.current
    LaunchedEffect(owner, survey, cfg.optBoolean("readCells"), cfg.optBoolean("readSims")) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { survey.observe(app) }
    }
    var permissions by rememberMenuState(false)
    CellularScreen(survey, close) { permissions = true }
    if (permissions) Sheet("Optional access", { permissions = false }) {
        Panel { CellularPermissionSettings(app, cfg) }
        Caption("Cell identities can reveal your approximate location. Luna doesn’t request your coordinates or phone numbers.")
        Caption("Readings stay in memory for this visit. Closing the analyzer or losing either enabled permission clears all SIM histories.")
    }
}

@Composable
internal fun CellularScreen(survey: CellularSurvey, close: () -> Unit, permissions: () -> Unit) {
    var page by retain { mutableStateOf(CellularPage.SIGNAL) }
    SheetFrame(NetworkTool.CELLULAR.title, close, titleAction = {
        HelpButton("About cellular readings") {
            Text("Luna rates each measurement separately. A strong signal can still be hard to distinguish from interference. Android’s own rating can use different criteria.")
            Spacer(Modifier.height(12.dp))
            Text("Compare the same SIM and radio. Signal checks about every 3 seconds and Cells about every 15 seconds. Android can return older measurements on either tab.")
            Spacer(Modifier.height(12.dp))
            RatingGuide()
            Spacer(Modifier.height(12.dp))
            Text("RSSI includes all received power, including interference. Timing advance is a radio timing adjustment. It can’t give an exact distance to a tower.")
            Spacer(Modifier.height(12.dp))
            Text("Cell details uses precise location for serving and nearby cells. SIM details uses Phone access to compare active SIMs. You can enable either under Optional access.")
            Spacer(Modifier.height(12.dp))
            Text("History stays in memory for this visit. Switching SIMs here changes only what you see.")
        }
    }) {
        val state = rememberSaveableStateHolder()
        val report = survey.report
        if (report?.supported == false) {
            Page { Caption("Android reports no cellular radio on this device.") }
            return@SheetFrame
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (item in CellularPage.entries) FilterChip(page == item, { page = item }, { Text(item.title) })
        }
        if (report == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@SheetFrame
        }
        val sim = survey.selected
        state.SaveableStateProvider(page) {
            Page {
                if (sim == null) {
                    Panel {
                        DetailField("Current network", report.network.title)
                        Line("No active SIM visible", if (report.access.sims) "Check your mobile network settings in Android."
                            else "Check mobile network settings or enable SIM details if mobile data is off.")
                    }
                    AccessLink(permissions)
                } else if (page == CellularPage.SIMS) {
                    SimOverview(report, survey.now, permissions) {
                        survey.select(it)
                        page = CellularPage.SIGNAL
                    }
                } else {
                    if (report.sims.size > 1) Panel {
                        Pick("Viewing", sim.id.toString(), report.sims.associate { it.id.toString() to it.title() }) {
                            survey.select(it.toInt())
                        }
                    }
                    val reading = survey.observations(sim.id)
                    key(reading) {
                        when (page) {
                            CellularPage.SIGNAL -> SignalOverview(sim, report, survey.now, permissions)
                            CellularPage.CELLS -> if (report.access.cells) CellularCells(reading, survey.now)
                                else AccessLink(permissions, "Enable Cell details and allow precise location to see cells, bands and frequencies.")
                            CellularPage.HISTORY -> {
                                CellularTimeline(reading.history)
                                if (!report.access.cells) AccessLink(permissions, "Enable Cell details to follow serving cell changes.")
                                var clear by rememberMenuState(false, reading)
                                TextButton(onClick = { clear = true }) { Text("Clear this SIM’s history") }
                                if (clear) DecisionDialog("Clear this SIM’s history?",
                                    "Remove readings and changes for this SIM from this visit. Observation will continue.",
                                    "Clear", { clear = false }) {
                                    clear = false
                                    reading.history.clear(SystemClock.elapsedRealtime())
                                }
                            }
                            CellularPage.SIMS -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccessLink(open: () -> Unit, hint: String = "Cell details and SIM details") {
    Panel { Line("Optional access", hint, Icons.Outlined.Settings, open) }
}

private fun CellularSim.title(): String {
    val data = if (Build.VERSION.SDK_INT >= 30) "Data SIM" else "Default data SIM"
    val name = slot?.let { "SIM ${it + 1}" }.orEmpty()
    return joinFields(name, carrier, if (dataSim == true) data else "").ifEmpty { "Mobile network" }
}

@Composable
private fun SignalOverview(sim: CellularSim, report: CellularReport, now: Long, permissions: () -> Unit) {
    PageColumns(first = {
        Panel {
            if (report.sims.size == 1) {
                Line(sim.title(), icon = Icons.Outlined.SimCard)
                HorizontalDivider()
            }
            DetailField("Current network", report.network.title)
            SimFields(sim)
        }
        if (report.network != LinkType.MOBILE)
            Caption("Android can still report cellular signal when mobile data is inactive.")
        else if (sim.dataSim == false)
            Caption("Another SIM is selected for mobile data.")
    }, second = {
        val signals = sim.signals
        if (signals.isEmpty()) Panel { Line("No signal readings", "Waiting for Android to report signal strength.") }
        else {
            Caption(sim.signalStamp.measurementAge(now))
            for (signal in signals) Panel { SignalFields(signal) }
            Caption("Power closer to 0 dBm is stronger. Higher RSRQ means better quality. Higher RSSNR or SINR means the signal stands out more clearly from noise.")
        }
    }, belowFirst = {
        AccessLink(permissions)
    })
}

@Composable
private fun SimFields(sim: CellularSim) {
    DetailField("Data radio", sim.dataRadio.orEmpty())
    DetailField("Voice service", sim.service.orEmpty())
    DetailField("MCC / MNC", sim.operator)
    sim.roaming?.let { DetailField("Roaming", if (it) "Yes" else "No") }
}

@Composable
private fun SimOverview(report: CellularReport, now: Long, permissions: () -> Unit, view: (Int) -> Unit) {
    Caption("Current network · ${report.network.title}")
    for (sim in report.sims) Panel {
        Line(sim.title(), if (sim.embedded == true) "eSIM" else "", Icons.Outlined.SimCard)
        HorizontalDivider()
        SimFields(sim)
        for (signal in sim.signals) SignalPower(signal, signal.radio)
        if (sim.signals.isNotEmpty()) Caption(sim.signalStamp.measurementAge(now))
        TextButton(onClick = { view(sim.id) }) { Text("View signal") }
    }
    if (!report.simListAvailable) Caption("Android hasn’t shared the list of active SIMs. Showing the data SIM only.")
    if (!report.access.sims) AccessLink(permissions, "Enable SIM details and allow Phone access to compare active SIMs.")
    else Caption("Viewing a SIM here leaves your mobile data settings unchanged. Android may hide some subscriptions.")
}

internal fun Long?.measurementAge(now: Long) =
    if (this == null || this !in 1..now) "Measurement time unknown" else "Measured ${seenAgo(now, this)}"
