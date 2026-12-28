package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Comparison(val before: Doc, val after: Doc) {
    val changes = snapshotDifferences(before, after)
}

// Pin the exact versions the user is reading. A background edit must never
// change the meaning of an open confirmation dialog.
private class SnapshotRead<T> {
    var value by mutableStateOf<T?>(null)
    var error by mutableStateOf("")
}

@Composable
private fun <T : Any> ReadVersion(
    key: Any, loading: String, read: () -> T, content: @Composable (T) -> Unit,
) {
    val state = retain(key) { SnapshotRead<T>() }
    LaunchedEffect(state) {
        if (state.value == null) try {
            state.value = withContext(Dispatchers.IO) { read() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            state.error = (e as? InvalidSettings)?.message ?: "Couldn’t read this snapshot. Your settings haven’t changed."
        }
    }
    val value = state.value
    when {
        value != null -> content(value)
        state.error.isNotBlank() -> Page { RuleWarning(state.error) }
        else -> Column(Modifier.padding(horizontal = 18.dp)) {
            Caption(loading)
            DelayedProgress()
        }
    }
}

@Composable
internal fun SnapshotComparison(
    actions: SnapshotActions, index: SnapshotIndex, cfg: Doc, target: SnapshotRef, close: () -> Unit, applied: () -> Unit,
) {
    var editing by rememberMenuState(false)
    var fromId by retain { mutableStateOf("") }
    val sourceId = fromId
    val baseline = index.entries.find { it.id == sourceId }
    val choices = remember(index, target) {
        mapOf("" to "Current setup") + index.entries.filterNot { it.id == target.id }
            .associate { it.id to joinFields(it.name, it.savedTime()) }
    }
    val app = actions.app
    SheetFrame("Compare settings", close) {
        ReadVersion(target.id to sourceId, "Comparing settings…", {
            val before = if (sourceId.isEmpty()) cfg else app.snapshots.read(
                baseline ?: throw InvalidSettings("The other snapshot is no longer available. Reopen the comparison."))
            Comparison(before.withProtections(cfg), app.snapshots.read(target).withProtections(cfg))
        }) { comparison ->
            var restoring by rememberMenuState<RestoreTarget?>(null, comparison)
            val live = sourceId.isEmpty()
            val stale = live && cfg !== comparison.before
            SnapshotChanges(comparison.changes, header = {
                Panel {
                    Pick("Before", fromId, choices) { fromId = it }
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Caption("After")
                            Text(target.name, style = MaterialTheme.typography.titleMedium)
                            Caption(target.savedTime())
                            if (target.note.isNotBlank()) Text(target.note, style = MaterialTheme.typography.bodyMedium)
                        }
                        val named = target.kind == SnapshotKind.NAMED
                        CompactAction(if (named) "Edit snapshot" else "Keep as named snapshot",
                            if (named) Icons.Outlined.Edit else Icons.Outlined.BookmarkAdd) { editing = true }
                    }
                }
                if (stale) RuleWarning("Settings changed. Reopen this snapshot for a fresh comparison.")
                else if (comparison.changes.isNotEmpty()) {
                    if (comparison.before.rows("protections").isNotEmpty())
                        Caption("Both previews use your current global protections.")
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        ConfigurationImpactButton(app, comparison.before, comparison.after)
                        if (live) FilledTonalButton(onClick = { restoring = RestoreTarget(RestoreKind.NETWORK) }) {
                            Text("Restore setup")
                        } else TextButton(onClick = { fromId = "" }) { Text("Compare with current") }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }, onRestore = if (live && !stale) ({ restoring = it }) else null)
            restoring?.let { part ->
                RestoreReview(actions, comparison, target, part, { restoring = null }, applied)
            }
        }
    }
    if (editing) SnapshotEditor(actions, target, { editing = false }) { editing = false }
}

private class Review(val plan: RestorePlan, before: Doc) {
    val changes = if (plan.blockers.isEmpty()) snapshotDifferences(before, plan.proposed) else emptyList()
}

private fun RestoreTarget.label() = when (kind) {
    RestoreKind.NETWORK -> "Entire network setup"
    RestoreKind.PROFILE -> "One profile"
    RestoreKind.RULE -> "One rule"
    RestoreKind.GROUP -> "One group"
    RestoreKind.BUDGET -> "One data budget"
    RestoreKind.DNS_EXCEPTION -> "One DNS exception"
}

private fun NetApplication.checkRestore(target: RestoreTarget, ref: SnapshotRef) {
    if (snapshots.load().entries.none { it.id == ref.id }) throw InvalidSettings("This snapshot is no longer available.")
    if (target.kind == RestoreKind.NETWORK && (signIn.busy || importing.value))
        throw InvalidSettings("Finish the VPN import or Tailscale sign-in before restoring the network setup.")
}

private fun NetApplication.applySnapshot(
    before: Doc, plan: RestorePlan, ref: SnapshotRef, target: RestoreTarget, done: () -> Unit, failed: (String) -> Unit,
) = save(onSaved = done, onError = failed, restoring = true, beforeWrite = { checkRestore(target, ref) }) { current ->
    if (current !== before) throw InvalidSettings("Settings changed. Reopen this snapshot and review the changes again.")
    if (plan.blockers.isNotEmpty() || plan.proposed === current) throw InvalidSettings("This restore can’t be applied.")
    checkRestore(target, ref)
    plan.proposed
}

@Composable
private fun RestoreReview(
    actions: SnapshotActions, comparison: Comparison, ref: SnapshotRef, part: RestoreTarget, close: () -> Unit, applied: () -> Unit,
) {
    val app = actions.app
    val current by app.settings.collectAsStateWithLifecycle()
    val phase by app.phase.collectAsStateWithLifecycle()
    val before = comparison.before
    SheetFrame("Review restore", close) {
        ReadVersion(part to comparison, "Checking dependencies…", {
            Review(planRestore(before, comparison.after, part), before)
        }) { review ->
            val plan = review.plan
            val stale = current !== before
            val allowed = !stale && plan.blockers.isEmpty() && review.changes.isNotEmpty()
            var confirm by rememberMenuState(false)
            if (plan.blockers.isNotEmpty()) Page {
                Section("Can’t restore this selection")
                for (message in plan.blockers) RuleWarning(message)
                for (message in plan.warnings) Caption(message)
            } else {
                Box(Modifier.weight(1f)) {
                    SnapshotChanges(review.changes, header = {
                        Text(joinFields(part.label(), ref.name), style = MaterialTheme.typography.titleMedium)
                        for (message in plan.warnings) {
                            Spacer(Modifier.height(8.dp))
                            RuleWarning(message)
                        }
                        if (allowed) ConfigurationImpactButton(app, before, plan.proposed, part.profileId.ifEmpty { null })
                        Spacer(Modifier.height(8.dp))
                    })
                }
                Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
                    if (stale) RuleWarning("Settings changed. Reopen this snapshot and review the changes again.")
                    MainButton("Apply changes", enabled = allowed) { confirm = true }
                }
            }
            if (confirm) {
                val effects = buildList {
                    add(if (part.kind == RestoreKind.NETWORK) "Replace all network profiles, VPNs, rules and DNS settings with the reviewed setup?"
                        else "Apply the reviewed changes to your current settings?")
                    if (phase != Phase.OFF) add("Changes take effect while Luna Net is running and may interrupt connections.")
                    add("Luna will save your current setup as the new undo copy, including WireGuard keys. This replaces any previous undo copy.")
                }
                DecisionDialog("Apply changes from “" + ref.name + "”?", effects.joinToString("\n\n"), "Restore",
                    { confirm = false }, allowed && actions.progress.isEmpty()) {
                    confirm = false
                    if (actions.begin("Saving undo copy and restoring settings…")) {
                        app.applySnapshot(before, plan, ref, part, {
                            actions.progress = ""
                            applied()
                        }, actions::failed)
                    }
                }
            }
        }
    }
}
