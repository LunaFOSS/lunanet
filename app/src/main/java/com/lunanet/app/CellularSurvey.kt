package com.lunanet.app

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*

internal data class CellularFrame(
    val time: Long,
    val elapsed: Long,
    val signals: List<RadioSignal>,
    val cells: List<RadioCell>,
    val network: String,
    val dataSim: Boolean?,
    val signalStamp: Long?,
    val service: String?,
    val dataRadio: String? = null,
)

internal class SimObservations {
    val history = CellularHistory()
    var cells by mutableStateOf<List<RadioCell>?>(null)
    var failed by mutableStateOf(false)
    var nextRequest = 0L
}

internal class CellularSurvey {
    private val observations = mutableMapOf<Int, SimObservations>()
    private var access = CellularAccess()
    var report by mutableStateOf<CellularReport?>(null)
        private set
    var now by mutableLongStateOf(0L)
        private set
    private var selectedId by mutableStateOf<Int?>(null)
    val selected get() = report?.sims?.find { it.id == selectedId }

    fun select(id: Int) {
        if (id in observations) selectedId = id
    }

    fun observations(id: Int) = observations.getValue(id)

    fun accept(update: CellularReport, elapsed: Long, time: Long) {
        if (access.cells && !update.access.cells || access.sims && !update.access.sims) observations.clear()
        access = update.access
        val sims = update.sims
        observations.keys.retainAll(sims.map { it.id }.toSet())
        for (sim in sims) {
            val reading = observations.getOrPut(sim.id) { SimObservations() }
            reading.history.add(CellularFrame(time, elapsed, sim.signals, reading.cells.orEmpty(),
                update.network.title, sim.dataSim, sim.signalStamp, sim.service, sim.dataRadio))
        }
        if (selectedId !in observations) selectedId = (sims.find { it.dataSim == true } ?: sims.firstOrNull())?.id
        now = elapsed
        report = update
    }

    fun pause() {
        report = null
        for (reading in observations.values) {
            reading.history.gap()
            reading.cells = null
            reading.failed = false
            reading.nextRequest = 0L
        }
    }

    suspend fun observe(app: NetApplication) = coroutineScope {
        try {
            while (isActive) {
                val update = withContext(Dispatchers.IO) { app.cellularReport() }
                if (update == null) {
                    delay(500)
                    continue
                }
                accept(update, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                // Refresh each modem independently. A slow or silent SIM must not block the graph.
                if (update.access.cells) for ((id, reading) in observations) {
                    if (now < reading.nextRequest) continue
                    reading.nextRequest = now + 15_000
                    launch {
                        val cells = withContext(Dispatchers.IO) { app.requestCells(id, update.access) }
                        if (observations[id] === reading) {
                            now = SystemClock.elapsedRealtime()
                            reading.failed = cells == null
                            if (cells != null) reading.cells = cells
                        }
                    }
                }
                delay(3_000)
            }
        } finally {
            pause()
        }
    }
}
