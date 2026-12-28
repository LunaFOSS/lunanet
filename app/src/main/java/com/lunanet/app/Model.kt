package com.lunanet.app

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal const val SETTINGS_VERSION = 1

internal typealias Doc = JSONObject
internal fun doc(vararg pairs: Pair<String, Any?>) = Doc().apply { pairs.forEach { put(it.first, it.second) } }

// Copy only the edited level. Callers use identity to reject stale edits, so never
// modify a nested object or array shared with a published settings snapshot.
internal fun Doc.change(vararg pairs: Pair<String, Any?>) = Doc().also { out ->
    keys().forEach { out.put(it, get(it)) }
    pairs.forEach { out.put(it.first, it.second) }
}

// Most edits share the unmodified objects. Compare changed branches without
// serializing an entire profile or a multi-megabyte filter list twice.
internal fun sameContent(a: Any?, b: Any?): Boolean = when {
    a === b -> true
    a is Doc && b is Doc -> a.length() == b.length() &&
        a.keys().asSequence().all { key -> b.has(key) && sameContent(a.opt(key), b.opt(key)) }
    a is JSONArray && b is JSONArray -> a.length() == b.length() &&
        (0 until a.length()).all { sameContent(a.opt(it), b.opt(it)) }
    else -> a == b
}

internal fun Doc.text(key: String, default: String = "") = if (isNull(key)) default else optString(key, default)
internal fun Doc.rows(key: String) = optJSONArray(key)?.let { a -> List(a.length()) { a.getJSONObject(it) } }.orEmpty()
internal fun Doc.values(key: String) = optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
internal val Doc.id get() = text("id")
internal val Doc.name get() = text("name")
internal val Doc.connections get() = rows("connections")
internal val Doc.profiles get() = rows("profiles")
internal val Doc.activeIds get() = values("enabled")
internal fun newId() = UUID.randomUUID().toString()

internal fun initial(): Doc {
    val p = doc("id" to newId(), "name" to "Personal", "route" to "block", "dns" to "route")
    return doc("version" to SETTINGS_VERSION, "selected" to p.id, "profiles" to JSONArray(listOf(p)), "connections" to JSONArray())
}

internal fun Doc.replace(key: String, item: Doc, first: Boolean = false): Doc {
    val list = rows(key).toMutableList()
    val index = list.indexOfFirst { it.id == item.id }
    if (index >= 0) list[index] = item else list.add(if (first) 0 else list.size, item)
    return change(key to JSONArray(list))
}

internal fun Doc.without(key: String, id: String) = change(key to JSONArray(rows(key).filterNot { it.id == id }))

internal fun Doc.protectionLabel(requirement: String) = protectionRequirements[requirement]
    ?: connection(requirement)?.let { "Only ${it.name}" } ?: "Missing VPN · Matches blocked"

internal fun Doc.withProfile(p: Doc) = replace("profiles", p)
internal fun Doc.updateProfile(id: String, f: (Doc) -> Doc) = withProfile(f(profiles.first { it.id == id }))
internal fun Doc.toggleLink(id: String, enable: Boolean) = change("enabled" to JSONArray(
    if (enable) (activeIds + id).distinct() else activeIds - id))

internal fun folderNameError(names: List<String>, original: String, name: String): String? = when {
    name.isEmpty() -> "Enter a folder name."
    name.equals("Ungrouped", true) -> "Choose a name other than Ungrouped."
    names.any { it != original && it.equals(name, true) } -> "That folder already exists."
    else -> null
}
