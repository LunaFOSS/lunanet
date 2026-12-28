package com.lunanet.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.util.UUID

private const val CATALOG = "snapshotIndex"
internal enum class SnapshotKind { NAMED, AUTOMATIC, UNDO }

internal data class SnapshotRef(
    val id: String, val name: String, val note: String, val kind: SnapshotKind, val time: Long,
    val bytes: Long, val profiles: Int, val rules: Int, val connections: Int,
) {
    val file get() = "snapshot-$id"

    fun encode() = doc("id" to id, "name" to name, "note" to note, "kind" to kind.name, "time" to time,
        "bytes" to bytes, "profiles" to profiles, "rules" to rules, "connections" to connections)
}

internal data class SnapshotIndex(
    val entries: List<SnapshotRef> = emptyList(), val automatic: Boolean = false, val keep: Int = 10,
) {
    init { require(keep in 1..100) }

    fun encode() = doc("entries" to JSONArray(entries.map { it.encode() }), "automatic" to automatic, "keep" to keep)

    fun trimmed(): SnapshotIndex {
        var auto = 0
        var undo = 0
        return copy(entries = entries.filter {
            when (it.kind) {
                SnapshotKind.NAMED -> true
                SnapshotKind.AUTOMATIC -> !automatic || ++auto <= keep
                SnapshotKind.UNDO -> ++undo == 1
            }
        })
    }
}

private fun decodeIndex(text: String): SnapshotIndex {
    val data = Doc(text)
    val entries = data.rows("entries").map {
        require(UUID.fromString(it.id).toString() == it.id)
        SnapshotRef(it.id, it.name, it.text("note"), SnapshotKind.valueOf(it.getString("kind")),
            it.getLong("time"), it.getLong("bytes"), it.getInt("profiles"), it.getInt("rules"), it.getInt("connections"))
    }
    require(data.has("entries") && entries.distinctBy { it.id }.size == entries.size)
    return SnapshotIndex(entries, data.getBoolean("automatic"), data.getInt("keep"))
}

// Use a positive list. Device security, local activity and running observation
// windows must never travel backwards with the network configuration.
internal fun Doc.snapshotNetwork(): Doc = doc(
    "version" to SETTINGS_VERSION,
    "selected" to text("selected"),
    "manualProfile" to manualProfile?.id,
    "automatic" to optBoolean("automatic"),
    AUTOMATIONS to optJSONArray(AUTOMATIONS),
    TRUSTED to optJSONArray(TRUSTED),
    "vpnFolders" to optJSONArray("vpnFolders"),
    "profiles" to JSONArray(profiles.map { it.withLocalBudgetResets().change("learning" to null) }),
    "connections" to JSONArray(connections.map { it.change("recent" to null) }),
)

private fun Doc.beforeChange(next: Doc): String? {
    if (!sameContent(opt(TRUSTED), next.opt(TRUSTED))) return "Before changing trusted networks"
    if (!sameContent(opt(AUTOMATIONS), next.opt(AUTOMATIONS))) return "Before changing automations"
    if (opt("profiles") !== next.opt("profiles")) {
        val old = profiles
        val updated = next.profiles
        if (old.map { it.id } != updated.map { it.id }) return when {
            old.size > updated.size -> "Before removing a profile"
            old.size < updated.size -> "Before adding a profile"
            else -> "Before changing profiles"
        }
        for ((i, p) in old.withIndex()) {
            val q = updated[i]
            if (p.sameNetworkPolicy(q)) continue
            if (sameContent(p.withLocalBudgetResets().change("learning" to null),
                    q.withLocalBudgetResets().change("learning" to null))) continue
            val label = when {
                !sameContent(p.opt(DNS_EXCEPTIONS), q.opt(DNS_EXCEPTIONS)) -> "Before changing DNS exceptions"
                p.optBoolean(ISOLATE_DNS) != q.optBoolean(ISOLATE_DNS) -> "Before changing DNS isolation"
                dnsAnswerChecks.keys.any { p.dnsCheck(it) != q.dnsCheck(it) } -> "Before changing DNS protection"
                p.opt(BUDGETS) !== q.opt(BUDGETS) -> "Before changing data budgets"
                p.opt("rules") !== q.opt("rules") -> "Before changing rules"
                SharedGroup.entries.any { p.opt(it.collection) !== q.opt(it.collection) } -> "Before changing groups"
                p.opt("lists") !== q.opt("lists") -> {
                    val lists = p.rows("lists")
                    val changed = q.rows("lists")
                    if (lists.size == changed.size && lists.indices.all { n ->
                        lists[n] === changed[n] ||
                            sameContent(lists[n].change("updated" to null), changed[n].change("updated" to null))
                    } && p.change("lists" to null).sameNetworkPolicy(q.change("lists" to null))) continue
                    "Before changing filter lists"
                }
                p.internet != q.internet || p.activeIds != q.activeIds -> "Before changing routes"
                p.serverSelection != q.serverSelection || !sameContent(p.opt(POOL_SELECTIONS), q.opt(POOL_SELECTIONS)) ->
                    "Before changing server selection"
                !sameContent(p.opt(ON_DEMAND), q.opt(ON_DEMAND)) -> "Before changing on-demand VPNs"
                dnsSettingsFields.any { p.text(it) != q.text(it) } -> "Before changing DNS"
                else -> "Before editing profile"
            }
            return joinFields(label, p.name)
        }
    }
    if (text("selected") != next.text("selected") || text("manualProfile") != next.text("manualProfile") ||
        optBoolean("automatic") != next.optBoolean("automatic")) return "Before switching profiles"
    if (opt("vpnFolders") !== next.opt("vpnFolders") && values("vpnFolders") != next.values("vpnFolders"))
        return "Before changing VPN folders"
    if (opt("connections") !== next.opt("connections")) {
        val old = connections
        val updated = next.connections
        if (old.size > updated.size) return "Before removing a VPN"
        if (old.size < updated.size) return "Before adding a VPN"
        for ((i, c) in old.withIndex()) {
            if (c !== updated[i] && !sameContent(c.change("recent" to null, "favorite" to null),
                    updated[i].change("recent" to null, "favorite" to null))) return "Before editing VPNs"
        }
    }
    return null
}

// Run index edits on the same worker as settings commits. The index contains
// only metadata so browsing many snapshots never decrypts every VPN library.
internal class SnapshotStore(private val vault: Vault) {
    private val catalog = MutableStateFlow<SnapshotIndex?>(null)
    val state = catalog.asStateFlow()

    fun load(): SnapshotIndex = catalog.value ?: run {
        val index = vault.read(CATALOG)?.let(::decodeIndex) ?: SnapshotIndex()
        discardOrphans(index)
        catalog.value = index
        index
    }

    private fun discardOrphans(index: SnapshotIndex) {
        vault.discardUnlistedSnapshots(index.entries.mapTo(hashSetOf()) { it.file })
    }

    private fun publish(next: SnapshotIndex) {
        val encoded = next.encode().toString()
        vault.write(CATALOG, encoded)
        // Never unlink an old version unless its replacement is durable.
        check(vault.read(CATALOG) == encoded)
        catalog.value = next
    }

    private fun prune(next: SnapshotIndex) {
        if (next != catalog.value) publish(next)
        discardOrphans(next)
    }

    fun read(ref: SnapshotRef): Doc {
        if (load().entries.none { it.id == ref.id }) throw InvalidSettings("This snapshot was deleted.")
        val text = vault.read(ref.file) ?: throw InvalidSettings("This snapshot is missing.")
        val network = Doc(text)
        if (network.opt("version") != SETTINGS_VERSION) throw InvalidSettings("Unsupported snapshot format.")
        network.checkStructure()
        return network
    }

    private fun add(cfg: Doc, name: String, note: String, kind: SnapshotKind): SnapshotRef {
        val index = load()
        val id = newId()
        val file = "snapshot-$id"
        val body = cfg.snapshotNetwork()
        vault.write(file, body.toString())
        val bytes = vault.size(file)
        check(bytes > 0)
        val profiles = body.profiles
        val ref = SnapshotRef(id, name, note, kind, System.currentTimeMillis(), bytes, profiles.size,
            profiles.sumOf { it.rows("rules").size }, body.connections.size)
        publish(index.copy(entries = listOf(ref) + index.entries))
        return ref
    }

    fun saveNamed(cfg: Doc, existing: SnapshotRef?, name: String, note: String) {
        val index = load()
        val title = name.trim()
        if (title.length !in 1..80 || note.length > 2000) throw InvalidSettings("Check the snapshot name and description.")
        if (index.entries.any { it.kind == SnapshotKind.NAMED && it.id != existing?.id && it.name.equals(title, true) })
            throw InvalidSettings("Choose a different snapshot name.")
        if (existing == null) add(cfg, title, note.trim(), SnapshotKind.NAMED)
        else {
            if (existing !in index.entries) throw InvalidSettings("This snapshot changed. Reopen it to try again.")
            val saved = existing.copy(name = title, note = note.trim(), kind = SnapshotKind.NAMED)
            publish(index.copy(entries = index.entries.map { if (it == existing) saved else it }))
        }
    }

    fun delete(entries: Set<SnapshotRef>) {
        val current = load()
        prune(current.copy(entries = current.entries.filterNot { it in entries }))
    }

    fun configure(automatic: Boolean, keep: Int) {
        val next = load().copy(automatic = automatic, keep = keep)
        prune(if (automatic) next.trimmed() else next)
    }

    // Install the undo copy before replacing settings. Keep the preceding undo
    // until that write succeeds, including if Android kills us mid-commit.
    fun commit(
        current: Doc, next: Doc, restore: Boolean, warn: (String) -> Unit, write: () -> Unit,
    ) {
        val before = try {
            val index = load()
            val reason = if (restore) "Before restore" else if (index.automatic) current.beforeChange(next) else null
            if (reason == null) null else {
                add(current, reason, "", if (restore) SnapshotKind.UNDO else SnapshotKind.AUTOMATIC)
                index
            }
        } catch (_: Exception) {
            if (restore) throw InvalidSettings("Couldn’t save an undo copy. No settings were restored.")
            // A full disk must not prevent the user from applying a block.
            warn("Couldn’t save an automatic snapshot. Check configuration history and free space.")
            null
        }
        try {
            write()
        } catch (failure: Exception) {
            if (before != null) runCatching { prune(before) }
            throw failure
        }
        if (before != null) {
            try { prune(load().trimmed()) }
            catch (_: Exception) { warn("Settings saved. Couldn’t clean up older snapshots.") }
        }
    }
}
