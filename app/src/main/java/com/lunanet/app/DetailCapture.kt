package com.lunanet.app

import androidx.compose.runtime.*
import androidx.compose.runtime.retain.LocalRetainedValuesStoreProvider
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

// Accessed on the UI thread. The sheet owns the work, so closing an individual
// disclosure can stop waiting without interrupting a read shared by another one.
internal class DetailRead<T : Any>(private val scope: CoroutineScope, private val read: suspend () -> T?) {
    private var pending: Deferred<T?>? = null
    private var cached: T? = null

    suspend fun get(): T? {
        cached?.let { return it }
        val task = pending?.takeIf { it.isActive } ?: scope.async {
            read().also { cached = it }
        }.also { pending = it }
        return task.await()
    }

    fun cancel() { pending?.cancel() }

    @Composable
    fun Display(content: @Composable (T) -> Unit) {
        // Keep the viewer's controls while a fresh read runs after unlock.
        val controls = retainManagedRetainedValuesStore()
        var failed by remember(this) { mutableStateOf(false) }
        var result by remember(this) { mutableStateOf(cached) }
        LaunchedEffect(this) {
            result = get()
            failed = result == null
        }
        val loaded = result
        when {
            loaded != null -> LocalRetainedValuesStoreProvider(controls) { content(loaded) }
            failed -> Caption("Couldn’t load the captured data.")
            else -> DelayedProgress()
        }
    }
}

internal class DetailCapture(scope: CoroutineScope, entry: HistoryEntry, hint: String, load: suspend () -> CaptureParts?) {
    val parts = DetailRead(scope) { load()?.forDetails() }
    val http = DetailRead(scope) {
        val source = parts.get() ?: return@DetailRead null
        withContext(Dispatchers.Default) {
            source.inspection(HTTP_PREVIEW_BYTES)?.let { source to readHttp(entry, it) }
        }
    }
    val protocol = DetailRead(scope) {
        val source = parts.get() ?: return@DetailRead null
        withContext(Dispatchers.Default) {
            val limit = MAX_INLINE_CAPTURE_KIB * 1024
            val sent = source.prefix("sent", limit) ?: return@withContext null
            val received = source.prefix("received", limit) ?: return@withContext null
            inspectTraffic(entry.dns, entry.protocol, hint, sent, received)
        }
    }
}

@Composable
internal fun rememberDetailCapture(entry: HistoryEntry, info: Doc, history: ActivityRecords): DetailCapture {
    val hint = if (entry.inferred) entry.domain else info.text("dnsHint")
    // Duration and the rest of the archive can change without changing any bytes.
    val scope = rememberCoroutineScope()
    // Change the reader without replacing a composition group next to
    // conditional detail rows when an active connection changes state.
    val capture = remember(history, entry.id, entry.time, entry.diskId, entry.payload, entry.hasPackets,
        entry.captureSize, entry.up, entry.down, entry.status, entry.protocol, hint) {
        DetailCapture(scope, entry, hint) { history.captureParts(entry) }
    }
    DisposableEffect(capture) {
        onDispose {
            capture.protocol.cancel()
            capture.http.cancel()
            capture.parts.cancel()
        }
    }
    return capture
}
