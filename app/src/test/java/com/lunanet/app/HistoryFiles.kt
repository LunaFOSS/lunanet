package com.lunanet.app

import java.io.File
import org.junit.rules.TemporaryFolder

// Reopen the same encrypted database across simulated restarts. Only the
// Keystore envelope is replaced with an in-memory settings document.
internal class HistoryFiles : TemporaryFolder() {
    private val stores = mutableListOf<HistoryStore>()
    val database get() = File(root, "activity.db")
    var settings: String? = null

    fun store() = HistoryStore(database, { settings }, { settings = it }).also { stores.add(it) }

    override fun after() {
        try {
            stores.forEach { it.close() }
        } finally {
            super.after()
        }
    }
}

internal fun HistoryStore.open(): HistoryState {
    val start = prepare()
    if (start.through == 0L) return HistoryState(start.options, ready = true)
    removeAbandoned(start.through)
    return readRows(start.options)
}
