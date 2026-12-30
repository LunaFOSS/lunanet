package com.lunanet.app

import android.telephony.CellInfo
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember

private val RadioCell.serving get() = registered || role == CellInfo.CONNECTION_PRIMARY_SERVING ||
    role == CellInfo.CONNECTION_SECONDARY_SERVING

private fun RadioCell.roleLabel() = when (role) {
    CellInfo.CONNECTION_PRIMARY_SERVING -> "Primary serving"
    CellInfo.CONNECTION_SECONDARY_SERVING -> "Secondary serving"
    CellInfo.CONNECTION_NONE -> if (registered) "Registered" else "Neighbor"
    else -> if (registered) "Registered" else "Role unknown"
}

@Composable
internal fun CellularCells(reading: SimObservations, now: Long) {
    val cells = reading.cells
    if (reading.failed) Caption(if (cells.isNullOrEmpty()) "Android didn’t return cell details. Luna will try again."
        else "Couldn’t refresh. Showing the last cell readings.")
    if (cells == null) {
        if (!reading.failed) {
            LinearProgressIndicator()
            Caption("Asking Android for cell details…")
        }
        return
    }
    if (cells.isEmpty()) return Caption("Android hasn’t reported any cells for this SIM.")
    val (serving, other) = remember(cells) {
        cells.sortedByDescending { it.signal.dbm ?: Int.MIN_VALUE }.partition { it.serving }
    }
    PageColumns(first = {
        Section("Serving cells")
        if (serving.isEmpty()) Caption("No serving cell identified.")
        else CellRows(serving.sortedBy { it.role != CellInfo.CONNECTION_PRIMARY_SERVING }, now)
    }, second = {
        Section("Other cells")
        if (other.isEmpty()) Caption("No neighboring cells reported.")
        else CellRows(other, now)
        Caption("Luna checks about every 15 seconds. Android may provide cached or partial lists. Frequencies are channel references. A channel can belong to several bands.")
    })
}

@Composable
private fun CellRows(cells: List<RadioCell>, now: Long) {
    DisclosureGroup {
        for (cell in cells) key(cell.signal.radio, cell.operator, cell.cellId, cell.pci, cell.channel) {
            val signal = cell.signal
            val band = cellularBandLabel(signal.radio, cell.bands, cell.channel)
            val title = joinFields(cell.roleLabel(), signal.radio, band.orEmpty())
            val summary = joinFields(cell.pci?.let { "${cell.pciLabel()} $it" }.orEmpty(),
                signal.dbm?.let { "$it dBm" }.orEmpty(), cell.stampMs.measurementAge(now))
            Disclosure(title, summary, initiallyOpen = cell.serving) {
                Caption(cell.stampMs.measurementAge(now))
                DetailField("Registered", if (cell.registered) "Yes" else "No")
                DetailField("MCC / MNC", cell.operator.orEmpty().operatorLabel())
                DetailField(if (signal.radio == "CDMA") "Base station ID" else "Cell ID", cell.cellId.orEmpty())
                val area = when (signal.radio) {
                    "LTE", "5G NR" -> "Tracking area (TAC)"
                    "CDMA" -> "Network ID"
                    else -> "Location area (LAC)"
                }
                cell.area?.let { DetailField(area, it.toString()) }
                cell.pci?.let { DetailField(cell.pciLabel(), it.toString()) }
                cell.channel?.let { channel ->
                    val label = when (signal.radio) {
                        "LTE" -> "EARFCN"
                        "5G NR" -> "NR-ARFCN"
                        "GSM" -> "ARFCN"
                        else -> "UARFCN"
                    }
                    DetailField(label, channel.toString())
                    DetailField("Reference frequency", cellularFrequency(signal.radio, channel).orEmpty())
                }
                cell.bandwidthKhz?.let { DetailField("Bandwidth", "$it kHz") }
                HorizontalDivider()
                SignalFields(signal)
            }
        }
    }
}

private fun RadioCell.pciLabel() = when (signal.radio) {
    "GSM" -> "BSIC"
    "WCDMA" -> "PSC"
    "TD-SCDMA" -> "CPID"
    else -> "PCI"
}
