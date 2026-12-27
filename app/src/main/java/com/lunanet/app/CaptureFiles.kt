package com.lunanet.app

import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.OutputStream

internal data class Recording(
    val packets: Long = 0, val bytes: Long = 0, val skipped: Long = 0,
    val starting: Boolean = false, val stopping: Boolean = false, val done: Boolean = false,
    val failed: Boolean = false,
) {
    val title get() = when {
        failed -> "Couldn’t finish recording"
        done -> "PCAP saved"
        starting -> "Opening file…"
        stopping -> "Finishing recording…"
        else -> "Recording to PCAP"
    }
    val note get() = if (failed) "The file may be incomplete. Check storage and file access."
        else joinFields("$packets packets", trafficBytes(bytes), if (skipped > 0) "$skipped missed" else "")
}

// The VPN can be stopped while the picker is open, and a document provider
// can take time to return a writable descriptor.
internal class CaptureFiles(private val app: NetApplication) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val live = MutableStateFlow<Recording?>(null)
    val result = MutableStateFlow("")
    fun begin(uri: Uri, session: Long) {
        val old = live.value
        if (old != null && !old.done || !live.compareAndSet(old, Recording(starting = true))) return
        scope.launch {
            try {
                requireNotNull(app.contentResolver.openFileDescriptor(uri, "wt")).use { file ->
                    check(app.phase.value == Phase.ON && app.history.state.value.sessionStart == session)
                    Native.request("beginPcap", fd = file.detachFd())
                }
                while (isActive) {
                    val status = Native.request("pcapStatus")
                    val active = status.optBoolean("recording")
                    val done = status.optBoolean("done")
                    live.value = Recording(status.optLong("packets"), status.optLong("size"), status.optLong("dropped"),
                        stopping = !active, done = done, failed = status.optBoolean("failed"))
                    if (done) break
                    delay(500)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                live.value = Recording(failed = true, done = true)
            }
        }
    }
    fun finish() {
        scope.launch { Native.request("endPcap") }
    }

    fun save(uri: Uri, action: suspend (OutputStream) -> Int) {
        scope.launch {
            result.value = "Saving…"
            val message = try {
                val skipped = requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).buffered().use { action(it) }
                if (skipped == 0) "Export saved" else "Export saved · $skipped captures were unavailable"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Couldn’t finish the export. Check file access and whether the data is still available."
            }
            result.value = message
            app.error.value = message
        }
    }
}

@Composable
internal fun RecordingStatus(files: CaptureFiles) {
    val state by files.live.collectAsStateWithLifecycle()
    state?.let { RecordingStatus(files, it) }
}

@Composable
private fun RecordingStatus(files: CaptureFiles, recording: Recording) {
    Panel {
        Line(recording.title, recording.note) {
            if (recording.done) TextButton(onClick = { files.live.compareAndSet(recording, null) }) { Text("Dismiss") }
            else if (!recording.starting && !recording.stopping) TextButton(onClick = files::finish) { Text("Stop recording") }
        }
    }
}

@Composable
internal fun LivePacketCapture(app: NetApplication, running: Boolean, home: () -> Unit) {
    var open by rememberMenuState(false)
    val state by app.captureFiles.live.collectAsStateWithLifecycle()
    val title = "Record live packets"
    Line(title, state?.title ?: "Save traffic from all apps to a PCAP file", Icons.Outlined.FiberManualRecord,
        { open = true })
    if (open) Sheet(title, { open = false }) {
        state?.let {
            RecordingStatus(app.captureFiles, it)
            if (!it.done) return@Sheet
        }
        if (!running) {
            Caption("Start Luna Net to record a PCAP file.")
            MainButton("Go to Home") {
                open = false
                home()
            }
            return@Sheet
        }
        val documents = LocalDocuments.current
        Caption("PCAP · All apps · No capture limit")
        Caption(FILE_WARNING)
        MainButton("Choose file and record", icon = Icons.Outlined.FiberManualRecord) {
            val session = app.history.state.value.sessionStart
            documents.write("LunaNet-live.pcap") { app.captureFiles.begin(it, session) }
        }
    }
}

@Composable
internal fun ExportRecord(entry: HistoryEntry, history: ActivityRecords) {
    Disclosure("Export") {
        ExportOptions(listOf(entry), history, single = true)
    }
}

private const val FILE_WARNING = "Unencrypted file · May contain passwords and messages"

@Composable
internal fun ExportOptions(rows: List<HistoryEntry>, history: ActivityRecords, single: Boolean = false,
    extra: (@Composable () -> Unit)? = null) {
    val app = LocalContext.current.applicationContext as NetApplication
    val documents = LocalDocuments.current
    val files = app.captureFiles
    val feedback by files.result.collectAsStateWithLifecycle()
    val one = if (single) rows.single() else null
    val captures = rows.count { it.hasPackets }
    suspend fun data(entry: HistoryEntry) = entry.payload ?: history.loadPayload(entry.id)
    fun write(name: String, save: suspend (OutputStream) -> Int) {
        files.result.value = ""
        documents.write("LunaNet-$name") { files.save(it, save) }
    }
    Caption(FILE_WARNING)
    Panel {
        extra?.invoke()
        if (captures > 0) Line("Packet capture (.pcap)",
            if (single) "For Wireshark" else if (captures == 1) "1 record with packets" else "$captures records with packets",
            Icons.Outlined.FileDownload, {
                write("packets.pcap") { out -> mergePacketFile(out, rows, history::captureParts) }
            })
        if (rows.any { it.canInspectHttp }) {
            val large = rows.any { it.canInspectHttp && maxOf(it.up, it.down) > HTTP_PREVIEW_BYTES }
            val detail = if (large) "Up to 2 MiB each way per connection" else "Readable requests and replies"
            Line("HTTP archive (.har)", detail, Icons.Outlined.FileDownload, {
                write("requests.har") { out ->
                    val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
                    if (one != null) {
                        writeHar(out, one, requireNotNull(data(one)), version)
                        0
                    } else writeHarSelection(out, rows, version) { data(it) }
                }
            })
        }
        if (one?.hasPayload == true) {
            for (sent in listOf(true, false)) {
                if ((if (sent) one.up else one.down) == 0L) continue
                val part = if (sent) "Sent" else "Received"
                Line("$part bytes (.bin)", icon = Icons.Outlined.FileDownload, onClick = {
                    write("$part.bin") { out ->
                        val capture = requireNotNull(history.captureParts(one))
                        capture.writeStream(if (sent) "sent" else "received", out)
                        0
                    }
                })
            }
        }
        Line("Event details (.json)", "Metadata only",
            Icons.Outlined.FileDownload, {
                write("activity.json") { out ->
                    val writer = out.bufferedWriter()
                    writer.write("[")
                    for ((i, entry) in rows.withIndex()) {
                        if (i > 0) writer.write(",")
                        writer.write(entry.metadata().toString())
                    }
                    writer.write("]")
                    writer.flush()
                    0
                }
            })
    }
    if (feedback.isNotEmpty()) Caption(feedback)
}
