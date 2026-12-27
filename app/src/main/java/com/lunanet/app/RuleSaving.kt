package com.lunanet.app

import androidx.compose.runtime.*
import kotlinx.coroutines.isActive

// A list download or queued save can finish while the editor is open. A switch
// changes only the latest enabled flag, but replacing the full item needs the
// same snapshot the user reviewed.
internal fun Doc.withPolicyEnabled(key: String, id: String, enabled: Boolean): Doc {
    val current = rows(key).firstOrNull { it.id == id } ?: throw InvalidSettings("This item was removed.")
    return replace(key, current.change("enabled" to enabled))
}

internal fun Doc.checkPolicyEdit(key: String, original: Doc, existing: Boolean) {
    val current = rows(key).firstOrNull { it.id == original.id }
    if (current === original.takeIf { existing }) return
    val label = when (key) {
        "rules" -> "rule"
        "protections" -> "protection"
        else -> "list"
    }
    if (current == null) throw InvalidSettings("This $label was removed.")
    // Renaming a group inside the editor can refresh the generated rule name.
    // The draft computes that name from the current groups when saving.
    if (existing && key == "rules" && original.optBoolean("generatedName") &&
        current.length() == original.length() && original.keys().asSequence().all {
            current.has(it) && (it == "name" || current.opt(it) == original.opt(it))
        }) return
    throw InvalidSettings("This $label changed. Reopen it to review the latest version.")
}

internal fun policyError(message: String) = when (message) {
    "Invalid domain pattern" -> "Enter just the website name, such as example.org. Leave out https:// and any page path."
    "Invalid resolver" -> "Enter a valid DNS server IP. For encrypted DNS, add the server’s certificate hostname."
    "Invalid address, range or CIDR" -> "Check the IP address or range. Try 192.0.2.1 or 192.0.2.0/24."
    "Invalid port range" -> "Use ports from 1 to 65535. For a range, put the lower port first."
    "Use HH:mm-HH:mm" -> "Enter different start and end times in 24-hour format, such as 09:00-17:00."
    "Unsupported list entry" -> "Use a hosts file or enter one site, IP address or IP range per line."
    "Empty list" -> "Add a site or IP address to this list before saving."
    else -> message
}

@Composable
internal fun SavePolicy(
    app: NetApplication,
    p: Doc,
    close: () -> Unit,
    enabled: Boolean = true,
    title: String = "Save changes",
    previewRulesIn: Doc? = null,
    source: HistoryEntry? = null,
    edit: (Doc) -> Doc,
) {
    PolicySubmit(app, p, close, enabled, title, previewRulesIn, source) { it.updateProfile(p.id, edit) }
}

@Composable
internal fun PolicySubmit(
    app: NetApplication,
    profile: Doc,
    close: () -> Unit,
    enabled: Boolean,
    title: String,
    previewRulesIn: Doc?,
    source: HistoryEntry? = null,
    proposed: (Doc) -> Doc,
) {
    val editor = rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    if (error.isNotBlank()) RuleWarning(error)
    if (previewRulesIn != null) {
        RulePreviewButton(app, previewRulesIn, profile, enabled && !saving, source = source, proposed = proposed)
    }
    MainButton(if (saving) "Saving…" else title, enabled = enabled && !saving) {
        saving = true
        error = ""
        // A queued save outlives a dismissed editor. Never close the next sheet.
        app.save(onSaved = { if (editor.isActive) close() }, onError = {
            if (editor.isActive) {
                error = policyError(it)
                saving = false
            }
        }, edit = proposed)
    }
}
