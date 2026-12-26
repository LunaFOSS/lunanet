package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SavedActivityViewTest {
    private val saved = SavedActivityView(newId(), "DNS errors", HistorySource.EVENTS,
        HistoryQuery(period = HistoryPeriod.CUSTOM, from = "2026-01-01", through = "2026-01-07",
            search = "mail", filters = setOf(HistoryFilter.DNS, HistoryFilter.WIFI),
            exact = mapOf(HistoryField.PROVIDER to "Test VPN", HistoryField.NETWORK to "wifi"),
            group = HistoryField.COMPANY, order = HistoryOrder.COUNT, compare = true,
            apps = setOf("org.example.weather", ""), excludeApps = true,
            categories = setOf(UNCLASSIFIED, ""), countries = setOf("DE", "GB", DNS_ONLY),
            dnsResponses = setOf(DnsResponse.NXDOMAIN, DnsResponse.SERVFAIL)),
        icon = "dns", pinned = true, alert = ActivityAlert(AlertKind.MATCH, perApp = true, cooldownMinutes = 10))

    @Test fun settingsStoreCompleteFiltersAndRecomputeMovingPeriods() {
        val daily = SavedActivityView(newId(), "Mobile uploads", HistorySource.DAILY,
            HistoryQuery(period = HistoryPeriod.TODAY, filters = setOf(HistoryFilter.MOBILE),
                group = HistoryField.APP, order = HistoryOrder.SENT), icon = "app:org.example.weather")
        val original = initial()
        val settings = original.updateActivityView(null, saved).updateActivityView(null, daily)
        val loaded = Doc(settings.toString()).activityViews()
        assertTrue(original.activityViews().isEmpty())
        assertEquals(listOf(saved, daily), loaded)
        val event = HistoryEntry("usage", 10, network = "mobile", up = 28)
        val query = loaded.last().query
        assertEquals(listOf(event), query.run(listOf(event), 100, ZoneOffset.UTC)!!.matching)
        assertTrue(query.run(listOf(event), 86_400_100, ZoneOffset.UTC)!!.matching.isEmpty())
        val after = settings.updateActivityView(saved, null)
        assertEquals(listOf(daily), after.activityViews())
        assertEquals(loaded, settings.activityViews())
    }

    @Test fun invalidOrBroadenedFiltersAndDuplicateViewsAreRejected() {
        fun reject(change: (Doc) -> Unit) {
            val raw = saved.encode()
            change(raw)
            val input = doc("activityViews" to JSONArray(listOf(raw)))
            assertThrows(InvalidSettings::class.java) { input.activityViews() }
        }
        reject { it.put("source", "DAILY") }
        reject { it.put("id", "bad") }
        reject { it.put("icon", "missing") }
        reject { it.put("pinned", "false") }
        reject { it.getJSONObject("alert").put("enabled", "true") }
        reject { it.getJSONObject("query").remove("apps") }
        reject { it.getJSONObject("query").put("through", "2025-01-01") }
        reject { it.getJSONObject("query").getJSONArray("filters").put("UNRECOGNIZED") }
        reject { it.getJSONObject("query").getJSONArray("apps").put(10) }
        reject { it.getJSONObject("query").getJSONObject("exact").put("NETWORK", 3) }
        val settings = initial().updateActivityView(null, saved)
        val duplicate = settings.change("activityViews" to JSONArray(listOf(saved.encode(), saved.encode())))
        assertThrows(InvalidSettings::class.java) { duplicate.activityViews() }
        val conflict = saved.copy(id = newId(), name = saved.name.uppercase())
        assertThrows(InvalidSettings::class.java) { settings.updateActivityView(null, conflict) }
    }

    @Test fun anOpenEditorCannotUndoLaterAlertChangesOrMakeAnAlertInvalid() {
        val settings = initial().updateActivityView(null, saved)
        val spike = saved.copy(alert = ActivityAlert(AlertKind.SPIKE, threshold = 500))
        val latest = settings.updateActivityView(saved, spike)
        val invalid = spike.copy(query = spike.query.withPeriod(HistoryPeriod.ALL))
        assertNotNull(invalid.problem(listOf(spike)))
        assertThrows(InvalidSettings::class.java) { latest.updateActivityView(spike, invalid) }
        assertThrows(InvalidSettings::class.java) { latest.updateActivityView(saved, saved.copy(name = "New name")) }
        assertThrows(InvalidSettings::class.java) { latest.updateActivityView(saved, null) }
        assertEquals(listOf(spike), latest.activityViews())
    }

    @Test fun backRestoresTheOriginalViewAndItsOwnUndoHistoryAcrossSources() {
        val navigation = HistoryNavigation()
        val original = navigation.path.last()
        original.change(original.query.copy(search = "reader"))
        navigation.openSaved(saved)
        assertEquals(saved.query, navigation.path.last().query)
        navigation.openQuery(HistorySource.DAILY, HistorySource.DAILY.defaultQuery)
        assertEquals(HistorySource.DAILY, navigation.source)
        navigation.closeView()
        assertEquals(HistorySource.EVENTS, navigation.source)
        assertEquals(saved.id, navigation.path.last().savedId)
        navigation.closeView()
        assertSame(original, navigation.path.last())
        assertEquals("reader", original.query.search)
        original.back()
        assertEquals("", original.query.search)
    }
}
