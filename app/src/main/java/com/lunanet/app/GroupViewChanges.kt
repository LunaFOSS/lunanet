package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal class ViewAppChange(
    val view: SavedActivityView, val included: Set<String>, val excluded: Set<String>,
) {
    val changed get() = included.isNotEmpty() || excluded.isNotEmpty()
    val alert get() = view.alert?.enabled == true
}

// Only the app filter can change. Other filters and the alert trigger still
// apply, so these counts describe membership rather than matching traffic.
internal fun groupViewChanges(
    profile: Doc, original: Doc, draft: Doc, views: List<SavedActivityView>,
): List<ViewAppChange> {
    if (views.isEmpty()) return emptyList()
    val before = profile.activityGroup(original).members
    // An empty group cannot be saved. Keep its references visible while editing.
    val after = if (draft.packages().isEmpty()) before else profile.activityGroup(draft).members
    val added = after - before
    val removed = before - after
    return views.map { view ->
        val apps = view.query.individualApps
        val entering = if (apps.isEmpty()) added else added - apps
        val leaving = if (apps.isEmpty()) removed else removed - apps
        if (view.query.excludingApps) ViewAppChange(view, leaving, entering)
        else ViewAppChange(view, entering, leaving)
    }.sortedByDescending { it.changed }
}

@Composable
internal fun GroupViewChanges(profile: Doc, original: Doc, draft: Doc, views: List<SavedActivityView>) {
    if (views.isEmpty()) return
    val changes = remember(profile, original, draft.text("apps"), views) {
        groupViewChanges(profile, original, draft, views)
    }
    val affected = changes.count { it.changed }
    val alerts = changes.count { it.alert && (affected == 0 || it.changed) }
    val summary = when {
        affected > 0 -> "$affected of ${views.size} affected"
        views.size == 1 -> "1 view"
        else -> "${views.size} views"
    }
    val alertSummary = when (alerts) {
        0 -> ""
        1 -> "1 active alert"
        else -> "$alerts active alerts"
    }
    Disclosure("Saved views", joinFields(summary, alertSummary)) {
        CaptureList {
            for ((i, change) in changes.withIndex()) {
                val view = change.view
                item {
                    if (i > 0) HorizontalDivider()
                    Line(view.name, joinFields(view.source.title, if (change.alert) "Alert on" else ""),
                        leading = { SavedViewIcon(view) },
                        description = if (affected > 0 && !change.changed) "App filter unchanged" else "")
                }
                items(change.included.toList()) { AppChangeRow(it, "Will include") }
                items(change.excluded.toList()) { AppChangeRow(it, "Will exclude") }
            }
        }
    }
}

@Composable
private fun AppChangeRow(pkg: String, effect: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        AppIcon(pkg, 22.dp)
        Text(appDisplayName(pkg), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Caption(effect)
    }
}
