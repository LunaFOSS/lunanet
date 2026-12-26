package com.lunanet.app

import org.json.JSONArray

// A saved view follows its original profile even when another profile is active.
// Resolve the members once per settings snapshot, never for each event.
internal data class ActivityAppGroup(
    val profileId: String, val groupId: String, val profileName: String, val name: String,
    val members: Set<String>,
) {
    val available get() = members.isNotEmpty()
    val label get() = if (available) joinFields(name, profileName) else "Unavailable group · $name"
}

internal fun Doc.activityGroup(group: Doc) = ActivityAppGroup(
    id, group.id, name, group.name,
    ruleItems(group.get("apps") as String).mapTo(linkedSetOf()) { if (it == "?") "" else it },
)

internal fun Doc.activityGroup(profileId: String, groupId: String): ActivityAppGroup? {
    val profile = profiles.singleOrNull { it.id == profileId } ?: return null
    val group = profile.rows("appGroups").singleOrNull { it.id == groupId } ?: return null
    return profile.activityGroup(group).takeIf { it.available }
}

internal fun HistoryQuery.resolveGroup(cfg: Doc): HistoryQuery {
    val current = appGroup ?: return this
    val refreshed = cfg.activityGroup(current.profileId, current.groupId) ?: current.copy(members = emptySet())
    return if (refreshed == current) this else copy(appGroup = refreshed)
}

// A view exported without its profile carries the exact app selection and
// cannot bind to a similarly named group on the receiving device.
internal fun SavedActivityView.mapAppGroup(profiles: Map<String, String>): SavedActivityView {
    val group = query.appGroup ?: return this
    require(group.available)
    val mapped = profiles[group.profileId]
    return when (mapped) {
        group.profileId -> this
        null -> copy(query = query.withApps(query.selectedApps, query.excludingApps))
        else -> copy(query = query.copy(appGroup = group.copy(profileId = mapped)))
    }
}

// Changing an app group can change an alert even when the saved view is untouched.
internal data class ActivityViewInputs(
    val views: JSONArray?, val groups: List<Triple<String, String, JSONArray>>,
)

internal fun Doc.activityViewInputs(): ActivityViewInputs {
    val views = optJSONArray("activityViews")
    val groups = if (views == null) emptyList() else profiles.mapNotNull { profile ->
        profile.optJSONArray("appGroups")?.let { Triple(profile.id, profile.name, it) }
    }
    return ActivityViewInputs(views, groups)
}

internal fun Doc.activityViewsChanged(previous: Doc) =
    opt("activityViews") !== previous.opt("activityViews") || activityViewInputs() != previous.activityViewInputs()
