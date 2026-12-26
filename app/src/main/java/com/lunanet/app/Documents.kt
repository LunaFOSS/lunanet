package com.lunanet.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.staticCompositionLocalOf
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal val LocalDocuments = staticCompositionLocalOf<Documents> { error("No document launcher") }

// Only editors held by the task can keep their picker action across rotation.
// The action and any password it uses must never go in a saved-state Bundle.
internal class DocumentSlot {
    var receive: ((Uri) -> Unit)? = null
    var deferred: (() -> Unit)? = null
}

internal class Documents(activity: ComponentActivity, private val retained: () -> DocumentSlot? = { null },
    private val locked: () -> Boolean) {
    private val local = DocumentSlot()
    private val slot get() = retained() ?: local
    private var afterUnlock: (() -> Unit)? = null
    private var multiple: ((List<Uri>) -> Unit)? = null
    private var consent: ((Boolean) -> Unit)? = null

    private fun deliver(action: () -> Unit) {
        if (locked()) afterUnlock = action else action()
    }
    fun resume() {
        val pending = slot
        val document = pending.deferred
        pending.deferred = null
        document?.invoke()
        val task = afterUnlock
        afterUnlock = null
        task?.invoke()
    }
    private fun receive(uri: Uri?) {
        val pending = slot
        val action = pending.receive ?: return
        pending.receive = null
        if (uri == null) return
        if (locked()) pending.deferred = { action(uri) } else action(uri)
    }
    private val open = activity.registerForActivityResult(ActivityResultContracts.OpenDocument(), ::receive)
    private val create = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"), ::receive)
    private val files = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val action = multiple
        multiple = null
        if (uris.isNotEmpty() && action != null) deliver { action(uris) }
    }
    private val vpn = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val action = consent
        consent = null
        if (action != null) deliver { action(result.resultCode == Activity.RESULT_OK) }
    }
    fun read(action: (Uri) -> Unit) {
        slot.receive = action
        open.launch(arrayOf("*/*"))
    }
    fun write(name: String, action: (Uri) -> Unit) {
        slot.receive = action
        create.launch(name)
    }
    fun import(action: (List<Uri>) -> Unit) {
        multiple = action
        files.launch(arrayOf("*/*"))
    }
    fun prepare(intent: Intent, denied: () -> Unit, start: () -> Unit) {
        consent = { if (it) start() else denied() }
        vpn.launch(intent)
    }
}

internal fun NetApplication.fileName(uri: Uri): String = contentResolver.query(uri,
    arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
    if (it.moveToFirst()) it.getString(0) else null
} ?: "Imported"

internal fun NetApplication.readDocument(uri: Uri, limit: Int): ByteArray {
    return requireNotNull(contentResolver.openInputStream(uri)).use { it.bounded(limit) }
}

internal fun InputStream.bounded(limit: Int): ByteArray {
    val buffer = ByteArray(8192)
    val out = ByteArrayOutputStream()
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        if (out.size() + n > limit) throw InvalidSettings("File too large")
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
