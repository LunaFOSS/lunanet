package com.lunanet.app

import org.json.JSONArray

// Only a session-local number goes into event history. Compare immutable settings
// on configuration changes, never on the forwarding path or at every poll.
internal class RuleRevisions {
    private val installed = mutableMapOf<String, Pair<Doc, Long>>()

    fun next(profile: Doc): Long {
        val (previous, revision) = installed[profile.id] ?: return 1
        return if (collections.all { sameCollection(previous, profile, it) }) revision else revision + 1
    }

    fun applied(settings: Doc, profile: Doc, revision: Long) {
        installed.keys.retainAll(settings.profiles.map { it.id }.toSet())
        installed[profile.id] = profile to revision
    }

    private fun sameCollection(a: Doc, b: Doc, field: String): Boolean {
        if (a.optJSONArray(field) === b.optJSONArray(field)) return true
        val before = a.rows(field)
        val after = b.rows(field)
        return before.size == after.size && before.indices.all { i ->
            val x = before[i]
            val y = after[i]
            if (x === y) true else {
                val keys = if (field == "lists") listFields else
                    (x.keys().asSequence() + y.keys().asSequence()).toSet() - labels
                keys.all { key ->
                    val old = x.opt(key)
                    val new = y.opt(key)
                    old == new || old is JSONArray && new is JSONArray && old.toString() == new.toString()
                }
            }
        }
    }

    private companion object {
        val collections = listOf("rules", "lists", "protections", "devices", TRUSTED) + SharedGroup.entries.map { it.collection }
        val listFields = setOf("id", "text", "enabled", "allow")
        val labels = setOf("name", "description", "icon", "generatedName", "ruleGroup", "companyName")
    }
}
