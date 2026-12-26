package com.lunanet.app

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TrafficInspection(entry: HistoryEntry, history: History) {
    if (!entry.hasPayload || entry.status == "total") return
    key(entry.id) {
        // Read and parse only while expanded. Active flows can gain bytes between polls.
        val result by produceState<ProtocolDetails?>(null, entry.up, entry.down, entry.status, entry.payload) {
            val payload = entry.payload ?: history.loadPayload(entry.id, MAX_INLINE_CAPTURE_KIB * 1024)
            value = if (payload == null) ProtocolDetails("Couldn’t load the captured data.")
            else withContext(Dispatchers.Default) {
                val decoder = Base64.getDecoder()
                val hint = if (entry.inferred) entry.domain else if (entry.details.isBlank()) "" else Doc(entry.details).text("dnsHint")
                inspectTraffic(entry.dns, entry.protocol, hint,
                    decoder.decode(payload.sent), decoder.decode(payload.received))
            }
        }
        val report = result
        if (report == null) LinearProgressIndicator()
        else {
            if (report.title.isNotEmpty()) Text(report.title, style = MaterialTheme.typography.titleSmall)
            if (report.notes.isNotEmpty()) HistoryCaption(report.notes.joinToString(" · "))
            if (report.fields.isNotEmpty()) Panel {
                report.fields.forEach { (key, value) -> DetailField(key, value) }
            }
        }
    }
}
