package com.lunanet.app

import org.json.JSONArray

// Folders belong to a profile. Only the order of its rules determines priority.
internal val Doc.ruleGroup: String get() = text("ruleGroup").trim()
internal fun Doc.withRuleGroup(group: String): Doc = change("ruleGroup" to group.trim().ifEmpty { null })

internal fun Doc.ruleFolderNames() = values("ruleFolders").sortedWith(String.CASE_INSENSITIVE_ORDER)

internal fun Doc.ruleFolderNameError(original: String, name: String) =
    folderNameError(values("ruleFolders"), original, name.trim())

internal fun Doc.createRuleFolder(name: String): Doc {
    ruleFolderNameError("", name)?.let { throw InvalidSettings(it) }
    return change("ruleFolders" to JSONArray(ruleFolderNames() + name.trim()))
}

private fun Doc.changeRuleFolder(from: String, to: String): Doc {
    val folders = ruleFolderNames()
    if (from !in folders) throw InvalidSettings("This folder no longer exists.")
    if (from == to) return this
    val remaining = folders - from
    return change(
        "ruleFolders" to JSONArray(if (to.isEmpty()) remaining else remaining + to),
        "rules" to JSONArray(rows("rules").map { if (it.ruleGroup == from) it.withRuleGroup(to) else it }),
    )
}

internal fun Doc.renameRuleFolder(from: String, name: String): Doc {
    ruleFolderNameError(from, name)?.let { throw InvalidSettings(it) }
    return changeRuleFolder(from, name.trim())
}

internal fun Doc.removeRuleFolder(name: String): Doc = changeRuleFolder(name, "")

private fun Doc.ensureRuleFolder(group: String): Doc =
    if (group.trim().isEmpty() || group.trim() in values("ruleFolders")) this else createRuleFolder(group)

internal fun Doc.groupRules(ids: Set<String>, group: String): Doc {
    val rules = rows("rules")
    if (ids.isEmpty() || rules.count { it.id in ids } != ids.size)
        throw InvalidSettings("Select the rules to move again.")
    return ensureRuleFolder(group).change("rules" to JSONArray(
        rules.map { if (it.id in ids) it.withRuleGroup(group) else it }
    ))
}

internal fun Doc.saveRule(rule: Doc, first: Boolean): Doc =
    ensureRuleFolder(rule.ruleGroup).replace("rules", rule, first)

internal fun Doc.removeRule(id: String): Doc = without("rules", id)
