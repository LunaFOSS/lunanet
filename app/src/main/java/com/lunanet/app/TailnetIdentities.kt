package com.lunanet.app

import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

// The engine can still be closing a removed client when the settings commit
// finishes. Journal removals before committing, then wait for the engine barrier.
internal class TailnetIdentities(private val app: NetApplication) {
    val directory = File(app.noBackupFilesDir, "nodes")
    private val pending = mutableSetOf<String>()
    private val active = MutableStateFlow<Set<String>>(emptySet())

    // Only a completed configure or stop guarantees the preceding clients closed.
    fun configured(ids: Set<String>) { active.value = ids }

    // All changes to the journal run on the settings worker.
    private fun savePending() {
        if (pending.isEmpty()) app.vault.delete("retiring")
        else app.vault.write("retiring", JSONArray(pending).toString())
    }

    fun recover(settings: Doc) {
        val ids = app.vault.read("retiring")?.let(::JSONArray) ?: return
        val kept = settings.connections.mapTo(hashSetOf()) { it.id }
        for (i in 0 until ids.length()) {
            val id = ids.getString(i)
            if (id !in kept) pending.add(id)
        }
        // A crash before the settings commit can leave a still-saved identity
        // on the list. Never wait for or cancel sign-in to that network.
        if (pending.size != ids.length()) savePending()
        retireAfterClose(pending.toSet())
    }

    fun prepareRemoval(current: Doc, next: Doc): Set<String> {
        if (current.optJSONArray("connections") === next.optJSONArray("connections")) return emptySet()
        val kept = next.connections.mapTo(hashSetOf()) { it.id }
        val removed = current.connections.filter { it.isTail && it.id !in kept }.mapTo(mutableSetOf()) { it.id }
        if (removed.isNotEmpty()) {
            pending.addAll(removed)
            savePending()
        }
        return removed
    }

    fun retireAfterClose(ids: Set<String>) {
        if (ids.isEmpty()) return
        app.control.launch {
            if (app.enrolling.value in ids) app.login?.cancel()
            active.first { running -> ids.none { it in running } }
            for (id in ids) {
                app.registered.compareAndSet(id, "")
                app.signInIssue.value?.takeIf { it.first == id }?.let { app.signInIssue.compareAndSet(it, null) }
            }
            app.work {
                for (id in ids) {
                    remove(id)
                    pending.remove(id)
                }
                savePending()
            }
        }
    }

    // Serialize native read-modify-write callbacks with deletion. A delayed
    // write from a removed account must never recreate its keys.
    @Synchronized fun access(message: Doc): String {
        val id = message.getString("id")
        require(UUID.fromString(id).toString() == id)
        val writing = message.text("op") == "write"
        if (app.settings.value?.connection(id)?.isTail != true) return if (writing) "true" else "null"
        val file = "node$id"
        val state = app.vault.read(file)?.let(::Doc) ?: Doc()
        val key = message.getString("key")
        if (writing) {
            if (message.isNull("data")) state.remove(key) else state.put(key, message.getString("data"))
            app.vault.write(file, state.toString())
            return "true"
        }
        return if (state.isNull(key)) "null" else JSONObject.quote(state.getString(key))
    }

    @Synchronized private fun remove(id: String) {
        require(UUID.fromString(id).toString() == id)
        val settings = requireNotNull(app.settings.value)
        if (settings.connection(id) == null) {
            app.vault.delete("node$id")
            check(File(directory, id).deleteRecursively())
        }
    }
}
