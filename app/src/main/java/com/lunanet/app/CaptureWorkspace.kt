package com.lunanet.app

import android.net.Uri
import android.os.CancellationSignal
import androidx.compose.runtime.*
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

internal class CaptureTab(val capture: OfflineCapture) {
    var firstVisible = 0
    var offset = 0
    var query by mutableStateOf(FlowQuery())
}

internal class FlowVisit(val capture: OfflineCapture, val flow: OfflineFlow) {
    val sheet = SheetVisit()
}

// Closing the last descriptor can free a large file. Let that finish even
// after the workspace and its import scope have been dismissed.
private fun OfflineCapture.release() {
    CoroutineScope(Dispatchers.IO).launch {
        try { close() } catch (_: IOException) { }
    }
}

internal class CaptureLoad {
    var bytes by mutableLongStateOf(0)
    var total by mutableLongStateOf(0)
    var packets by mutableIntStateOf(0)
    val signal = CancellationSignal()
    val source = AtomicReference<InputStream>()
    lateinit var job: Job

    fun stop() {
        job.cancel()
        // A document provider can block inside open or read. Never wait for it on the UI thread.
        CoroutineScope(Dispatchers.IO).launch {
            signal.cancel()
            try { source.getAndSet(null)?.close() } catch (_: Exception) { }
        }
    }
}

// Owned by the current Tools visit. A picker or a screen lock can recreate
// the window without starting another import or saving private URIs in a Bundle.
internal class CaptureWorkspace(private val app: NetApplication) : Closeable {
    val document = DocumentSlot()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    var first by mutableStateOf<CaptureTab?>(null)
        private set
    var second by mutableStateOf<CaptureTab?>(null)
        private set
    var selected by mutableStateOf<CaptureTab?>(null)
    var comparing by mutableStateOf(false)
    val visits = mutableStateListOf<FlowVisit>()
    var loading by mutableStateOf<CaptureLoad?>(null)
        private set
    var error by mutableStateOf<String?>(null)

    fun open(uri: Uri, compare: Boolean) {
        if (!scope.isActive || loading != null || comparing || visits.isNotEmpty() || (compare && second != null)) return
        val load = CaptureLoad()
        loading = load
        error = null
        val replace = selected
        load.job = scope.launch(start = CoroutineStart.LAZY) {
            var pending: OfflineCapture? = null
            try {
                withContext(Dispatchers.IO) {
                    if (uri.scheme != "content") throw CaptureReadException("Choose a document from the Android file picker.")
                    val name = try {
                        app.fileName(uri).take(160).filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
                    } catch (_: Exception) { "" }
                    ensureActive()
                    val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r", load.signal)
                        ?: throw CaptureReadException("Couldn’t open the selected file.")
                    descriptor.use {
                        load.total = it.length
                        OfflineCapture.checkSize(load.total)
                        it.createInputStream().use { input ->
                            load.source.set(input)
                            ensureActive()
                            pending = OfflineCapture.read(name.ifBlank { "Capture" }, input, app.cacheDir) { bytes, packets ->
                                load.bytes = bytes
                                load.packets = packets
                            }
                        }
                    }
                }
                if (loading !== load) return@launch
                val tab = CaptureTab(requireNotNull(pending))
                if (compare && first != null) {
                    second = tab
                    comparing = true
                } else {
                    if (first == null || replace === first) first = tab else second = tab
                    selected = tab
                    replace?.capture?.release()
                }
                pending = null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (loading === load) error = when (failure) {
                    is CaptureReadException -> failure.message
                    is SecurityException -> "Can’t read this file. Choose it again to grant access."
                    else -> "Couldn’t open the capture. Check file access and free space."
                }
            } finally {
                load.source.set(null)
                pending?.release()
                if (loading === load) loading = null
            }
        }
        load.job.start()
    }

    fun cancel() {
        val load = loading ?: return
        loading = null
        load.stop()
    }

    fun remove(tab: CaptureTab) {
        if (tab !== first && tab !== second) return
        error = null
        if (tab === first) first = second
        second = null
        selected = first
        comparing = false
        tab.capture.release()
    }

    override fun close() {
        cancel()
        scope.cancel()
        visits.clear()
        first?.capture?.release()
        second?.capture?.release()
        first = null
        second = null
        selected = null
    }
}
