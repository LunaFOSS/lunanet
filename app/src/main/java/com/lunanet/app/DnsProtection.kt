package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun DnsProtectionLine(app: NetApplication, profile: Doc) {
    var open by rememberMenuState(false, profile.id)
    val checks = dnsAnswerChecks.map { (key, label) -> "$label · ${dnsCheckChoices[profile.dnsCheck(key)]}" }
    val count = profile.optJSONArray(DNS_EXCEPTIONS)?.length() ?: 0
    val detail = if (count == 0) "DNS exceptions" else "DNS exceptions · $count saved"
    Line(DNS_PROTECTION, (checks + detail).joinToString("\n"), Icons.Outlined.Shield, { open = true })
    if (open) DnsProtectionSettings(app, profile) { open = false }
}

private fun Doc.hasDomainBlockList() = rows("lists").any { it.optBoolean("enabled") && !it.optBoolean("allow") }

@Composable
internal fun DnsProtectionSettings(app: NetApplication, profile: Doc, close: () -> Unit) {
    val original = remember(profile.id) { profile }
    var draft by remember(profile.id) { mutableStateOf(profile) }
    var exceptions by rememberMenuState(false, profile.id)
    val entries = remember(profile) { profile.rows(DNS_EXCEPTIONS) }
    val now = exceptionClock(entries)
    val expired = entries.count { it.expiredAt(now) }
    Sheet(DNS_PROTECTION, close) {
        Section(profile.name)
        Caption("Checks replies from DNS servers, including private servers. Local answers, saved device names and MagicDNS skip these checks.")
        Panel {
            for ((key, label) in dnsAnswerChecks) {
                val value = draft.dnsCheck(key)
                if (key == "rebindPolicy") HorizontalDivider()
                Pick(label, value, dnsCheckChoices) { draft = draft.change(key to it) }
                if (key == "cnamePolicy") {
                    Caption("Check whether a site points to another name blocked by your filter lists.")
                    if (value != "off" && !profile.hasDomainBlockList())
                        Caption("Enable a domain blocklist in Rules → Lists & groups to catch aliases.")
                } else {
                    Caption("Check for names that point to private addresses. Blocking can prevent DNS rebinding but may also stop access to internal sites.")
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        Caption("Warn lets the reply through and flags it in Activity when recording is on. Block withholds the answer. Both checks can flag invalid alias chains.")
        val submitted = draft
        if (dnsAnswerChecks.keys.any { submitted.dnsCheck(it) != original.dnsCheck(it) }) {
            SavePolicy(app, profile, close, title = "Save DNS protection") { it.withDnsChecks(original, submitted) }
        }
        Panel {
            val detail = if (entries.isEmpty()) "Allow a specific name for a limited time" else
                joinFields("${entries.size} saved", if (expired == 0) "" else "$expired expired")
            Line("DNS exceptions", detail, Icons.Outlined.Timer, { exceptions = true })
        }
    }
    if (exceptions) DnsExceptions(app, profile) { exceptions = false }
}

private fun Doc.expiredAt(now: Long) = optLong("expires") in 1..now

private fun Doc.normalDnsCheck(kind: String): String = when {
    kind == "private" -> dnsCheckChoices.getValue(dnsCheck("rebindPolicy"))
    !hasDomainBlockList() -> "No blocking lists enabled"
    kind == "alias" -> dnsCheckChoices.getValue(dnsCheck("cnamePolicy"))
    else -> "Block on a filter list match"
}

private fun Doc.expiryDescription(now: Long): String {
    val expires = optLong("expires")
    return when {
        expires == 0L -> "Never expires"
        expires <= now -> "Expired · ${timestamp(expires)}"
        else -> "Expires · ${timestamp(expires)}"
    }
}

@Composable
private fun exceptionClock(entries: List<Doc>): Long {
    val now by produceState(System.currentTimeMillis(), entries) {
        do {
            value = System.currentTimeMillis()
            val next = entries.asSequence().map { it.optLong("expires") }.filter { it > value }.minOrNull() ?: break
            delay((next - value).coerceIn(1, 60_000))
        } while (isActive)
    }
    return now
}

@Composable
private fun DnsExceptions(app: NetApplication, profile: Doc, close: () -> Unit) {
    var editing by rememberMenuState<Doc?>(null, profile.id)
    var query by remember { mutableStateOf("") }
    val entries = remember(profile) { profile.rows(DNS_EXCEPTIONS) }
    val now = exceptionClock(entries)
    val names = rememberAppNames(remember(entries) {
        entries.mapNotNullTo(hashSetOf()) { it.text("app").ifEmpty { null } }
    })
    val term = query.trim()
    val matches = remember(entries, term, names) {
        if (term.isEmpty()) entries else entries.filter { item ->
            val pkg = item.text("app")
            listOf(item.text("domain"), item.text("alias"), pkg, names[pkg].orEmpty()).any { it.contains(term, true) }
        }
    }
    SheetFrame("DNS exceptions", close) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MainButton("Add DNS exception", icon = Icons.Outlined.Add) { editing = doc() }
            if (entries.size > 6 || query.isNotEmpty()) SearchField("Search names or apps", query) { query = it }
        }
        key(term) {
            SheetList {
                item {
                    Caption("Exceptions in ${profile.name} take effect when saved. Each covers one DNS check. Blocking rules and connection filters still apply.")
                    if (entries.isNotEmpty()) Caption("Open an exception to edit, renew or remove it.")
                    if (matches.isEmpty() && term.isNotEmpty()) Caption("No matches")
                }
                items(matches, key = { it.id }) { item ->
                    val pkg = item.text("app")
                    val source = if (pkg.isEmpty()) "All apps" else names[pkg] ?: pkg
                    val name = item.text("domain") + if (item.has("alias")) " → ${item.text("alias")}" else ""
                    val kind = item.text("kind")
                    val detail = joinFields(dnsExceptionKinds.getValue(kind), source)
                    val policy = if (item.expiredAt(now)) "\nCurrent policy · ${profile.normalDnsCheck(kind)}" else ""
                    Line(name, "$detail\n${item.expiryDescription(now)}$policy", onClick = { editing = item })
                    HorizontalDivider()
                }
            }
        }
    }
    editing?.let { DnsExceptionEditor(app, profile, it) { editing = null } }
}

private val durations = mapOf(
    "5" to "5 minutes", "15" to "15 minutes", "60" to "1 hour",
    "360" to "6 hours", "1440" to "24 hours", "0" to "Never expires",
)

@Composable
internal fun DnsExceptionEditor(app: NetApplication, profile: Doc, initial: Doc, close: () -> Unit) {
    val seed = remember(profile.id, initial.id) { initial.dnsExceptionDraft() }
    val existing = remember(seed) { if (initial.id.isEmpty()) profile.matchingException(seed) else initial }
    var draft by remember(seed) { mutableStateOf(existing ?: seed) }
    var picking by rememberMenuState(false, seed)
    var remove by rememberMenuState(false, seed)
    val now = exceptionClock(remember(profile) { profile.rows(DNS_EXCEPTIONS) })
    val keepExpiry = existing != null && !existing.expiredAt(now) && existing.optLong("expires") > 0
    var selected by remember(seed) { mutableStateOf(when {
        keepExpiry -> "keep"
        existing?.optLong("expires") == 0L -> "0"
        else -> "15"
    }) }
    val duration = if (selected == "keep" && !keepExpiry) "15" else selected
    Sheet(if (existing == null) "Add DNS exception" else "Edit DNS exception", close) {
        Caption("Applies only in ${profile.name}. Other checks, blocking rules and connection filters still apply.")
        Panel {
            val kind = draft.text("kind")
            Pick("Skip this check", kind, dnsExceptionKinds) { draft = draft.change("kind" to it) }
            Caption(when (kind) {
                "alias" -> "Skip a filter list match on this CNAME target only when looking up the requested name."
                "private" -> "Allow a private address in replies for this name. Only use this for a name you trust."
                else -> "Skip filter list blocks on the exact name in the DNS question."
            })
            Spacer(Modifier.height(8.dp))
            Field("Requested name", draft.text("domain"), placeholder = "e.g. www.example.org") {
                draft = draft.change("domain" to it)
            }
            if (kind == "alias") {
                Field("CNAME target", draft.text("alias"), placeholder = "e.g. assets.example.org") {
                    draft = draft.change("alias" to it)
                }
            }
            val pkg = draft.text("app")
            val label = if (pkg.isEmpty()) "All apps" else appDisplayName(pkg)
            Line("Applies to", label, Icons.Outlined.Widgets, { picking = true },
                leading = if (pkg.isEmpty()) null else ({ AppIcon(pkg) }),
                description = pkg.takeIf { it != label }.orEmpty())
            if (pkg.isEmpty()) {
                Caption("Includes lookups where Android can’t identify the requesting app.")
            } else {
                Caption("Applies only when Android identifies this app.")
                TextButton(onClick = { draft = draft.change("app" to "") }) { Text("Use all apps") }
            }
        }
        val submitted = draft.dnsExceptionDraft()
        Panel {
            if (existing != null) Caption(existing.expiryDescription(now))
            val options = if (keepExpiry) mapOf("keep" to "Keep current expiry") + durations else durations
            Pick("Duration", duration, options) { selected = it }
            if (duration == "0") Caption("This exception stays in effect until you remove it.")
            else Caption("When it expires, the profile’s policy applies again unless another exception covers this lookup.")
            Caption("Current policy · ${profile.normalDnsCheck(submitted.text("kind"))}")
            if (submitted.text("app").isNotEmpty()) {
                val shared = profile.matchingException(submitted.change("app" to ""))
                if (shared != null && !shared.expiredAt(now))
                    Caption("An exception for all apps also covers this name. ${shared.expiryDescription(now)}")
            }
        }
        val problem = submitted.dnsTargetProblem()
        if (problem != null && submitted.text("domain").isNotBlank()) RuleWarning(problem)
        val minutes = duration.toLongOrNull()
        val title = when {
            existing == null -> "Save exception"
            existing.expiredAt(now) -> "Renew exception"
            else -> "Save changes"
        }
        SavePolicy(app, profile, close, problem == null, title) { current ->
            current.checkPolicyEdit(DNS_EXCEPTIONS, existing ?: submitted, existing != null)
            val expires = when (minutes) {
                null -> requireNotNull(existing).getLong("expires")
                0L -> 0L
                else -> System.currentTimeMillis() + minutes * 60_000
            }
            current.withDnsException(submitted.change("expires" to expires))
        }
        if (existing != null) TextButton(onClick = { remove = true }) {
            Text("Remove exception", color = MaterialTheme.colorScheme.error)
        }
    }
    if (picking) AppPicker(app, { picking = false }, exclude = dnsResolverPackages) {
        draft = draft.change("app" to it)
        picking = false
    }
    if (remove && existing != null) HistoryConfirm("Remove this DNS exception?", "Remove", { remove = false }) {
        app.save { cfg -> cfg.updateProfile(profile.id) { it.removeDnsException(existing) } }
        close()
    }
}
