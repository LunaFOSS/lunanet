package com.lunanet.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class AlertLookupTest {
    @get:Rule val directory = TemporaryFolder()
    private val event = HistoryEntry("web", 1, status = "closed", app = "example.reader", route = "direct",
        ip = "8.8.8.8", domain = "sub.sample.example")

    private fun watch(kind: AlertKind, query: HistoryQuery = HistoryQuery()) = SavedActivityView(
        kind.name, "Watch", HistorySource.EVENTS, query, alert = ActivityAlert(kind, cooldownMinutes = 0))

    @Test fun directInternetAndBackupAlertsUseRecordedUpstreamAndActualFailover() {
        val rows = listOf(
            event, event.copy(id = "local", ip = "192.168.0.1"), event.copy(id = "failed", status = "failed"),
            event.copy(id = "blocked", status = "blocked"),
            event.copy(id = "backup", route = "vpn", details = doc("backupUsed" to true).toString()),
            event.copy(id = "planned", route = "vpn", details = doc("backupUsed" to false).toString()),
            event.copy(id = "unknown", dns = true),
            event.copy(id = "dns", dns = true, ip = "10.111.0.2", details = doc("dnsResolver" to "8.8.8.8").toString()),
        )
        val views = listOf(watch(AlertKind.DIRECT), watch(AlertKind.BACKUP))
        val hits = AlertEvaluator().update(views, HistoryState(events = rows), rows, now = 2)
        assertEquals(listOf("web", "dns", "backup"), hits.map { it.event.id })
        assertEquals(listOf(AlertKind.DIRECT, AlertKind.DIRECT, AlertKind.BACKUP), hits.map { it.view.alert?.kind })
    }

    @Test fun anOperatorWatchRespectsTheViewsInstalledTrackerFiltersAndAppSearch() {
        val db = IpDatabases(ApplicationProvider.getApplicationContext<Context>())
        DatabaseSource.GHOSTERY.trackerIndex(directory.root).install(mapOf(
            "sample.example" to TrackerInfo(owner = "Example", category = "Analytics"),
        )) {}
        val lookup = ActivityLookups(db, ActivityTrackers { directory.root })
        val query = HistoryQuery(search = "books", filters = setOf(HistoryFilter.GHOSTERY),
            exact = mapOf(HistoryField.GHOSTERY_CATEGORY to "Analytics"))
        val rows = listOf(
            event.copy(id = "other", app = "example.other"), event.copy(id = "different", domain = "other.example"),
            event.copy(id = "dns", dns = true), event.copy(id = "local", ip = "192.168.1.2"),
            event, event.copy(id = "second"),
        )
        val hit = AlertEvaluator().update(listOf(watch(AlertKind.OPERATOR, query)), HistoryState(events = rows),
            rows, now = 2, labels = mapOf(event.app to "Books"), lookups = lookup).single()
        assertEquals(event.id, hit.event.id)
        assertTrue(hit.value.contains("Google"))
    }

    @Test fun codecKeepsLargeThresholdsAndRejectsCoercionAndUnknownSettings() {
        val alert = ActivityAlert(AlertKind.UPLOAD, 64L * 1024 * 1024 * 1024, true, 60, enabled = false)
        assertEquals(alert, decodeActivityAlert(Doc(alert.encode().toString())))
        for ((key, value) in listOf(
            "enabled" to "true", "kind" to "UNSUPPORTED", "perApp" to 1, "threshold" to 1.5,
            "threshold" to 0, "cooldownMinutes" to (1L shl 32), "unknown" to true,
        )) {
            assertThrows(IllegalArgumentException::class.java) { decodeActivityAlert(alert.encode().put(key, value)) }
        }
    }
}
