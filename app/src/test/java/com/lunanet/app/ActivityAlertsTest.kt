package com.lunanet.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class ActivityAlertsTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val history get() = app.history
    private val alerts get() = app.alerts
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val view = SavedActivityView(newId(), "Mobile browsing", HistorySource.EVENTS,
        HistoryQuery(filters = setOf(HistoryFilter.MOBILE)), alert = ActivityAlert(cooldownMinutes = 0))

    @Before fun start() {
        app.vault.useTestKey()
        runBlocking {
            withTimeout(10_000) {
                history.state.first { it.ready }
                alerts.ready.first { it }
            }
        }
        app.settings.value = initial().withActivityView(view).change("lock" to true)
        history.refreshAlerts()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        runBlocking { history.beginSession() }
    }

    private fun fixture(id: String, status: String = "closed", network: String = "mobile") =
        doc("id" to id, "time" to System.currentTimeMillis(), "status" to status, "network" to network,
            "ip" to "192.0.2.2", "domain" to "test.example", "app" to "example.browser")

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000
        while (!condition() && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(alerts.error.value, condition())
    }

    @Test fun groupEditsChangeLiveAlertMatchesWithoutRewritingTheView() {
        val cfg = initial()
        val group = doc("id" to newId(), "name" to "Browsers", "apps" to "example.browser")
        val profile = cfg.profiles.single().replace("appGroups", group)
        val selected = cfg.withProfile(profile).withActivityView(view.copy(
            query = view.query.copy(appGroup = profile.activityGroup(group))))
        app.settings.value = selected
        history.refreshAlerts()
        history.recordEvent(fixture("first"))
        await { alerts.records.value.any { it.eventId == "first" } }
        app.settings.value = selected.withProfile(profile.replace("appGroups", group.change("apps" to "example.reader")))
        history.refreshAlerts()
        history.recordEvent(fixture("ignored"))
        history.recordEvent(fixture("second").change("app" to "example.reader"))
        await { alerts.records.value.any { it.eventId == "second" } }
        assertEquals(setOf("first", "second"), alerts.records.value.mapTo(mutableSetOf()) { it.eventId })
    }

    @Test fun queuedMatchesRemainMutedAfterTheAutomationEnds() {
        val profile = requireNotNull(app.settings.value).profiles.single()
        val event = HistoryEntry("muted", System.currentTimeMillis(), network = "mobile", status = "closed")
        fun submit(row: HistoryEntry) = alerts.submit(history.state.value.copy(events = listOf(row)),
            listOf(row), emptySet(), false)
        // Hold the queue until the mute ends, then let the worker process the match.
        synchronized(alerts) {
            app.automation.publish(AutomationResult(profile, profile, emptyMap(), muted = true))
            submit(event)
            app.automation.reset()
        }
        await { alerts.records.value.singleOrNull()?.eventId == event.id }
        submit(event.copy(diskId = 1))
        await { alerts.records.value.singleOrNull()?.saved == true }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun pausedEventsAppearOnlyInMemoryAndNotificationCarriesAnOpaqueLink() {
        history.recordEvent(fixture("wifi-event", network = "wifi"))
        history.recordEvent(fixture("secret-event"))
        await { manager.activeNotifications.size == 1 }
        val notice = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertEquals("Activity alert", notice.extras.getString(Notification.EXTRA_TITLE))
        val intent = shadowOf(notice.contentIntent).savedIntent
        val record = alerts.records.value.single()
        assertEquals(record.token, intent.alertToken())
        assertFalse(intent.action.orEmpty().contains("secret-event"))
        assertNull(intent.extras)
        assertFalse(record.saved)
        assertNull(app.vault.read("activity-alerts"))
        history.recordEvent(fixture("another"))
        await { manager.activeNotifications.size == 1 && alerts.records.value.size == 2 }
        runBlocking { history.endSession() }
        await { alerts.records.value.isEmpty() && manager.activeNotifications.isEmpty() }
        assertNull(app.vault.read("activity-alerts"))
    }

    @Test fun onlyFinalSavedRowsSurviveAndDeletionRetiresTheirPointers() {
        history.configure { it.copy(persistent = true) }
        await { history.state.value.options.persistent }
        history.recordEvent(fixture("one", status = "active"))
        await { alerts.records.value.size == 1 }
        val token = alerts.records.value.single().token
        assertNull(app.vault.read("activity-alerts"))
        history.recordEvent(fixture("one"))
        await { app.vault.read("activity-alerts") != null }
        val encoded = requireNotNull(app.vault.read("activity-alerts"))
        assertFalse("test.example" in encoded || "example.browser" in encoded || "192.0.2.2" in encoded)
        assertEquals(token, AlertRecord.decode(JSONArray(encoded).getJSONObject(0)).token)
        history.configure { it.copy(persistent = false) }
        await { !history.state.value.options.persistent }
        history.recordEvent(fixture("two", status = "active"))
        await { alerts.records.value.size == 2 }
        history.configure { it.copy(persistent = true) }
        await { history.state.value.options.persistent }
        history.recordEvent(fixture("two"))
        runBlocking { history.endSession() }
        await { alerts.records.value.singleOrNull()?.token == token }
        assertEquals(encoded, app.vault.read("activity-alerts"))
        val restored = ActivityAlerts(app)
        restored.submit(history.state.value, emptyList(), emptySet(), true)
        await { restored.ready.value }
        assertEquals(token, restored.records.value.single().token)
        history.delete(setOf("one"))
        await { alerts.records.value.isEmpty() && app.vault.read("activity-alerts") == null }
        assertEquals(view, app.settings.value?.activityViews()?.single())
    }

    @Test fun clearingAlertsLeavesMatchingAndSourceRecordsIntactWithPermissionDenied() {
        shadowOf(manager).setNotificationsEnabled(false)
        history.recordEvent(fixture("first"))
        await { alerts.records.value.size == 1 }
        alerts.clear()
        await { alerts.records.value.isEmpty() }
        history.recordEvent(fixture("later"))
        await { alerts.records.value.singleOrNull()?.eventId == "later" }
        assertEquals(2, history.state.value.events.size)
        assertEquals(0, manager.activeNotifications.size)
        app.settings.value = initial()
        history.refreshAlerts()
        await { alerts.records.value.isEmpty() }
        assertEquals(2, history.state.value.events.size)
    }

    @Test fun aBurstWhilePausedCannotDisplaceSavedAlertsAndAutomaticCleanupPrunesOldSources() {
        history.configure { it.copy(persistent = true) }
        await { history.state.value.options.persistent }
        history.recordEvent(fixture("retained"))
        await { app.vault.read("activity-alerts") != null }
        val before = app.vault.read("activity-alerts")
        history.configure { it.copy(persistent = false) }
        await { !history.state.value.options.persistent }
        val burst = JSONArray(List(ALERT_LIMIT + 1) { fixture("burst-$it") })
        runBlocking { history.drain(doc("events" to burst)) }
        await { alerts.records.value.size == ALERT_LIMIT }
        runBlocking { history.endSession() }
        await { alerts.records.value.singleOrNull()?.eventId == "retained" }
        assertEquals(before, app.vault.read("activity-alerts"))
        history.configure { it.copy(persistent = true, maxEvents = 1) }
        await { history.state.value.options.maxEvents == 1 }
        runBlocking { history.beginSession() }
        history.recordEvent(fixture("replacement"))
        await { alerts.records.value.singleOrNull()?.eventId == "replacement" }
        await { app.vault.read("activity-alerts")?.contains("replacement") == true }
        assertFalse("retained" in requireNotNull(app.vault.read("activity-alerts")))
    }

    @Test fun addressFiltersCombineWithNetworkAndTransferDirection() {
        val base = HistoryEntry("lan", 1, network = "mobile", ip = "fd00::2", up = 10, route = "direct")
        val rows = listOf(base, base.copy(id = "public", ip = "2606:4700:4700::1111"),
            base.copy(id = "receive", ip = "10.1.2.3", up = 0, down = 12),
            base.copy(id = "wifi", network = "wifi"))
        fun matching(address: HistoryFilter, direction: HistoryFilter): List<String> {
            val query = HistoryQuery(filters = setOf(HistoryFilter.MOBILE, address, direction))
            return requireNotNull(query.run(rows, 2, java.time.ZoneOffset.UTC)).matching.map { it.id }
        }
        assertEquals(listOf("lan"), matching(HistoryFilter.LAN, HistoryFilter.UPLOAD))
        assertEquals(listOf("receive"), matching(HistoryFilter.LAN, HistoryFilter.DOWNLOAD))
        assertEquals(listOf("public"), matching(HistoryFilter.PUBLIC, HistoryFilter.UPLOAD))
    }

    @Test fun encryptedSelectionImportsOnlyChosenViewsAsDisabledCopies() {
        val cfg = requireNotNull(app.settings.value).withActivityView(view.copy(id = newId(), name = "Other"))
        val password = "test transfer password"
        val file = TransferCatalog.open(TransferCatalog(cfg).exportSettings(password, setOf(view.id)), password)
        assertTrue(file.network.isEmpty())
        assertEquals(setOf(view.id), file.all)
        val restored = cfg.restoreSettings(file, file.all, false)
        val copy = restored.activityViews().last()
        assertEquals("Mobile browsing (2)", copy.name)
        assertNotEquals(view.id, copy.id)
        assertEquals(view.query, copy.query)
        assertFalse(requireNotNull(copy.alert).enabled)
        assertEquals(view, restored.activityViews().first())
        assertSame(cfg.profiles.single(), restored.profiles.single())
    }
}
