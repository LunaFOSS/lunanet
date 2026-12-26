package com.lunanet.app

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ActivityAppGroupTest {
    private val base = initial()
    private val group = doc("id" to newId(), "name" to "Media", "apps" to "example.music, ?")
    private val profile = base.profiles.single().replace("appGroups", group)
    private val chosen = profile.activityGroup(group)
    private val cfg = base.withProfile(profile)
    private val query = HistoryQuery().withApps(setOf("example.books"), appGroup = chosen)
    private val view = SavedActivityView(newId(), "Players", HistorySource.EVENTS, query, alert = ActivityAlert())
    private val rows = listOf("", "example.music", "example.books", "example.mail").mapIndexed { i, pkg ->
        HistoryEntry("event-$i", 100L - i, app = pkg, network = "wifi")
    }

    private fun HistoryQuery.matches() = run(rows, 200L, ZoneOffset.UTC)!!.matching.map { it.app }

    @Test fun aGroupAndIndividualAppsFormOneSelectionForShowHideAndDrilldown() {
        assertEquals(listOf("", "example.music", "example.books"), query.matches())
        assertEquals(listOf("example.mail"), query.copy(excludeApps = true).matches())
        val grouped = query.copy(group = HistoryField.APP)
        val next = grouped.drillDown("example.music")
        assertNull(next.appGroup)
        assertEquals(listOf("example.music"), next.matches())
        val daily = view.copy(source = HistorySource.DAILY, query = HistoryQuery(appGroup = chosen, excludeApps = true))
        val loaded = cfg.withActivityView(daily).activityViews().single()
        assertEquals(listOf("example.books", "example.mail"), loaded.query.matches())
    }

    @Test fun aViewKeepsItsProfileAndSeesUpdatedMembershipAfterSwitchingProfiles() {
        val stored = cfg.withActivityView(view)
        val other = stored.createAndSwitch("Work", profile.id)
        val edited = other.withProfile(profile.replace("appGroups",
            group.change("name" to "Streaming", "apps" to "example.mail")))
        assertTrue(edited.activityViewsChanged(other))
        assertSame(other.opt("activityViews"), edited.opt("activityViews"))
        val loaded = Doc(edited.toString()).activityViews().single()
        assertEquals("Streaming", loaded.query.appGroup?.name)
        assertEquals(listOf("example.books", "example.mail"), loaded.query.matches())
        assertThrows(InvalidSettings::class.java) { edited.updateActivityView(view, view.copy(pinned = true)) }
        val navigation = HistoryView(query)
        navigation.change(query.copy(filters = setOf(HistoryFilter.WIFI)))
        navigation.refreshGroups(edited)
        assertEquals(loaded.query.matches(), navigation.query.matches())
        navigation.back()
        assertEquals(loaded.query, navigation.query)
        assertFalse(navigation.canUndo)
    }

    @Test fun missingOrEmptyReferencesNeverMatchEvenForAnExclusion() {
        val absent = cfg.withProfile(profile.without("appGroups", group.id))
        val empty = cfg.withProfile(profile.replace("appGroups", group.change("apps" to "")))
        for (settings in listOf(absent, empty)) {
            val unresolved = query.resolveGroup(settings)
            assertTrue(unresolved.matches().isEmpty())
            assertTrue(unresolved.copy(excludeApps = true).matches().isEmpty())
            assertThrows(InvalidSettings::class.java) { settings.withActivityView(view) }
            assertThrows(InvalidSettings::class.java) {
                settings.change("activityViews" to cfg.withActivityView(view).getJSONArray("activityViews")).activityViews()
            }
        }
    }

    @Test fun removingAGroupChipDoesNotRestoreItWhenUndoingAnotherFilter() {
        val blank = HistoryQuery()
        val page = HistoryView(blank)
        page.change(blank.withApps(emptySet(), true, chosen))
        page.change(page.query.toggle(HistoryFilter.WIFI))
        page.change(page.query.withApps(emptySet()))
        assertEquals(setOf(HistoryFilter.WIFI), page.query.filters)
        page.back()
        assertEquals(blank, page.query)
        assertFalse(page.canUndo)
    }

    @Test fun selectiveBackupsRetainStandaloneMembershipAndRemapGroupsOnImport() {
        val stored = cfg.withActivityView(view)
        val file = TransferCatalog(stored)
        val standalone = file.selected(setOf(view.id)).activityViews().single()
        assertNull(standalone.query.appGroup)
        assertEquals(query.matches(), standalone.query.matches())
        val imported = stored.restoreSettings(file, file.all, replace = false)
        val copy = imported.activityViews().last()
        assertNotEquals(profile.id, copy.query.appGroup?.profileId)
        assertEquals(imported.profiles.last().id, copy.query.appGroup?.profileId)
        assertEquals(query.matches(), copy.query.matches())
        assertFalse(copy.alert!!.enabled)
        val other = TransferCatalog(initial())
        val replacement = stored.restoreSettings(other, other.all, replace = true)
        val kept = replacement.activityViews().single()
        assertNull(kept.query.appGroup)
        assertEquals(query.matches(), kept.query.matches())
    }
}
