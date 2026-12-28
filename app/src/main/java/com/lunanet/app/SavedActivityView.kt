package com.lunanet.app

import java.time.ZoneOffset
import java.util.UUID
import org.json.JSONArray

internal data class SavedActivityView(
    val id: String,
    val name: String,
    val source: HistorySource,
    val query: HistoryQuery,
    val icon: String = "",
    val pinned: Boolean = false,
    val alert: ActivityAlert? = null,
) {
    fun encode() = doc(
        "id" to id, "name" to name, "source" to source.name, "query" to query.encodeViewQuery(),
        "icon" to icon, "pinned" to pinned, "alert" to alert?.encode(),
    )

    fun problem(others: List<SavedActivityView>): String? = when {
        name.isBlank() -> "Enter a view name."
        name.any { it.isISOControl() } -> "Use a single line for the view name."
        others.any { it.id != id && it.name.equals(name.trim(), ignoreCase = true) } ->
            "That name is already in use."
        query.appGroup?.available == false -> "Choose an available app group or clear the group filter."
        alert?.supports(query) == false ->
            "Choose a time period that can be compared with the previous one, or change the alert."
        else -> null
    }
}

// Store the choices themselves. A relative period is recalculated when the
// view is opened, and saving a view never copies events or captured data.
private fun HistoryQuery.encodeViewQuery() = doc(
    "period" to period.name, "from" to from, "through" to through, "search" to search,
    "filters" to JSONArray(filters.map { it.name }),
    "exact" to Doc().also { out -> exact.forEach { (field, value) -> out.put(field.name, value) } },
    "group" to group.name, "order" to order.name, "compare" to compare,
    "apps" to JSONArray(apps), "excludeApps" to excludeApps, "categories" to JSONArray(categories),
    "appGroup" to appGroup?.let { doc("profile" to it.profileId, "group" to it.groupId) },
    "countries" to JSONArray(countries), "dnsResponses" to JSONArray(dnsResponses.map { it.name }),
)

// Do not use optString or optBoolean here. Their coercions could turn a
// malformed backup into a broader filter or an unexpected live alert.
private fun Doc.strings(key: String): Set<String> {
    val items = getJSONArray(key)
    return buildSet {
        for (i in 0 until items.length()) require(add(items.get(i) as String))
    }
}

private fun Doc.decodeViewQuery(source: HistorySource, settings: Doc): HistoryQuery {
    val fields = getJSONObject("exact")
    val selection = if (has("appGroup")) {
        val ref = getJSONObject("appGroup")
        require(ref.length() == 2)
        val profile = ref.get("profile") as String
        val group = ref.get("group") as String
        require(UUID.fromString(profile).toString() == profile && UUID.fromString(group).toString() == group)
        requireNotNull(settings.activityGroup(profile, group))
    } else null
    val query = HistoryQuery(
        period = HistoryPeriod.valueOf(get("period") as String),
        from = get("from") as String, through = get("through") as String, search = get("search") as String,
        filters = strings("filters").mapTo(linkedSetOf(), HistoryFilter::valueOf),
        exact = fields.keys().asSequence().associate { HistoryField.valueOf(it) to fields.get(it) as String },
        group = HistoryField.valueOf(get("group") as String),
        order = HistoryOrder.valueOf(get("order") as String),
        compare = get("compare") as Boolean,
        apps = strings("apps"), excludeApps = get("excludeApps") as Boolean,
        appGroup = selection,
        categories = strings("categories"), countries = strings("countries"),
        dnsResponses = strings("dnsResponses").mapTo(linkedSetOf(), DnsResponse::valueOf),
    )
    with(query) {
        require(this@decodeViewQuery.length() == if (selection == null) 14 else 15)
        if (period == HistoryPeriod.CUSTOM) require(window(0, ZoneOffset.UTC) != null)
        else require(from.isEmpty() && through.isEmpty())
        require(!compare || period.supportsComparison)
        require(!excludeApps || selectedApps.isNotEmpty())
        require(HistoryField.ROW !in exact && HistoryField.DNS_RESPONSE !in exact)
        require(HistoryField.APP !in exact || apps.isEmpty() && appGroup == null)
        require(HistoryField.CATEGORY !in exact || categories.isEmpty())
        require(HistoryField.COUNTRY !in exact || countries.isEmpty())
        require(selectedCategories.all { it in categoryTitles })
        require(selectedCountries.all { it in countryCodes || it in setOf("", NON_PUBLIC, UNKNOWN_COUNTRY, DNS_ONLY) })
        require(HistoryFilter.DIRECT_PUBLIC !in filters || HistoryFilter.DIRECT !in filters)
        require(HistoryFilter.CONNECTIONS !in filters || HistoryFilter.DNS !in filters && dnsResponses.isEmpty() &&
            filters.none { it.category == HistoryTab.DNS_PROTECTION })
        if (source == HistorySource.DAILY) {
            require(!period.requiresExactTime && !group.detailed && order != HistoryOrder.DURATION)
            require(filters.none { it.detailed } && exact.keys.none { it.detailed })
            require(categories.isEmpty() && countries.isEmpty() && dnsResponses.isEmpty())
        }
    }
    return query
}

private fun Doc.decodeView(settings: Doc): SavedActivityView {
    require(length() == if (has("alert")) 7 else 6)
    val source = HistorySource.valueOf(get("source") as String)
    val view = SavedActivityView(
        id = get("id") as String, name = get("name") as String, source = source,
        query = getJSONObject("query").decodeViewQuery(source, settings),
        icon = get("icon") as String, pinned = get("pinned") as Boolean,
        alert = if (has("alert")) decodeActivityAlert(getJSONObject("alert")) else null,
    )
    require(UUID.fromString(view.id).toString() == view.id)
    require(view.name == view.name.trim() && view.problem(emptyList()) == null)
    require(view.icon.isEmpty() || view.icon.customIcon() != null)
    return view
}

internal fun Doc.activityViews(): List<SavedActivityView> {
    if (!has("activityViews")) return emptyList()
    return try {
        val ids = mutableSetOf<String>()
        val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val array = getJSONArray("activityViews")
        List(array.length()) { index ->
            val view = array.getJSONObject(index).decodeView(this)
            require(ids.add(view.id) && names.add(view.name))
            view
        }
    } catch (_: Exception) {
        throw InvalidSettings("Check the saved Activity views and alerts.")
    }
}

internal fun Doc.withActivityView(view: SavedActivityView): Doc {
    view.problem(activityViews())?.let { throw InvalidSettings(it) }
    if (view.query.resolveGroup(this) != view.query)
        throw InvalidSettings("This app group changed. Reopen the filter to review it.")
    return replace("activityViews", view.encode()).also { it.activityViews() }
}

internal fun Doc.updateActivityView(expected: SavedActivityView?, next: SavedActivityView?): Doc {
    val id = expected?.id ?: requireNotNull(next).id
    if (next != null) require(next.id == id)
    // Editing a shared group in the filter picker changes its resolved members,
    // but leaves the view's reference untouched. The submitted view is checked below.
    val current = expected?.let { it.copy(query = it.query.resolveGroup(this)) }
    if (activityViews().firstOrNull { it.id == id } != current)
        throw InvalidSettings("This view changed. Open it again to make changes.")
    return if (next == null) without("activityViews", id) else withActivityView(next)
}
