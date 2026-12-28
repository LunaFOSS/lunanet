package com.lunanet.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
internal class BudgetUsageTest {
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication
    private val budget = doc("id" to newId(), "name" to "Travel", "period" to "month", "day" to 31,
        "limit" to 101L, "warn" to 80, "enabled" to true, "block" to true)
    private val base = initial()
    private val profile = base.profiles.single().withBudget(budget)
    private val cfg = base.withProfile(profile)
    private val key = budgetKey(profile.id, budget.id)

    @Before fun prepare() {
        app.vault.useTestKey()
        runBlocking { withTimeout(10_000) { app.settings.first { it != null } } }
        app.settings.value = cfg
    }

    private fun reopen() = TrafficStore(app).apply { load(requireNotNull(app.settings.value)) }

    private fun page(used: Long, definition: Doc = budget): Doc {
        val (start, end) = definition.budgetCycle(System.currentTimeMillis())
        val counter = doc("used" to used, "since" to start, "start" to start, "end" to end, "reset" to definition.opt("reset"))
        return doc(BUDGETS to doc(definition.id to counter))
    }

    private fun update(used: Long, definition: Doc = budget) = doc("usage" to doc(profile.id to page(used, definition)))

    @Test fun clearingTemporaryHistoryAndStoppingPreserveTheLatestBudgetTotal() = runBlocking {
        withTimeout(10_000) {
            val history = app.history
            history.state.first { it.ready }
            assertFalse(history.state.value.options.persistent)
            history.beginSession()
            history.drain(eventPage(doc("id" to "transfer", "time" to System.currentTimeMillis(),
                "status" to "closed", "up" to 14, "down" to 45)))
            assertTrue(history.state.value.events.single().sessionOnly)
            val store = app.traffic
            store.accept(update(14))
            store.accept(update(59))
            history.delete()
            history.deletion.first { it?.stage == HistoryDeletion.Stage.SUCCEEDED }
            history.endSession()
            assertTrue(history.state.value.events.isEmpty() && history.state.value.daily.isEmpty())
            store.accept(doc(), stopping = true)
            val restored = reopen()
            assertEquals(59L, restored.totals.value.getValue(key).getLong("used"))
            val counters = requireNotNull(restored.seed(profile)).getJSONObject(BUDGETS)
            assertEquals(59L, counters.getJSONObject(budget.id).getLong("used"))
            assertNull(restored.seed(profile.copyProfile("Other")))
        }
    }

    @Test fun resettingOneProfileAndDeletingAnotherRejectLatePagesAndRemoveOrphanedTotals() {
        val copy = profile.copyProfile("Work")
        val other = budgetKey(copy.id, budget.id)
        val both = cfg.withProfile(copy)
        app.settings.value = both
        val store = reopen()
        store.accept(doc("usage" to doc(profile.id to page(53), copy.id to page(24))), stopping = true)
        val reset = budget.change("reset" to newId())
        val changed = both.withProfile(profile.withBudget(reset))
        app.settings.value = changed
        store.reconcile(changed)
        store.accept(update(58), stopping = true)
        val retained = reopen().totals.value
        assertFalse(retained.containsKey(key))
        assertEquals(24L, retained.getValue(other).getLong("used"))

        val single = changed.without("profiles", copy.id)
        app.settings.value = single
        store.reconcile(single)
        store.accept(doc("usage" to doc(copy.id to page(28), profile.id to page(7, reset))), stopping = true)
        val fresh = reopen().totals.value
        assertEquals(setOf(key), fresh.keys)
        assertEquals(7L, fresh.getValue(key).getLong("used"))

        val empty = single.updateProfile(profile.id) { it.removeBudget(budget.id) }
        app.settings.value = empty
        store.reconcile(empty)
        store.accept(update(12, reset), stopping = true)
        assertNull(app.vault.read("traffic-usage"))
        assertTrue(reopen().totals.value.isEmpty())
    }

    @Test fun appTrafficWindowsStayEncryptedAndAreDiscardedWhenTheirLastRuleTurnsOff() {
        val rule = newRule().withTrafficMetric("upload").change("trafficLimit" to "200", "trafficNetwork" to "mobile")
        val watching = profile.replace("rules", rule)
        app.settings.value = cfg.withProfile(watching)
        val windows = """{"Series":[{"Window":"hour","Network":"mobile","App":"example.reader","Samples":[[1,11,22,1]]}]}"""
        fun poll() = doc("usage" to doc(profile.id to page(33).change("windows" to windows)))
        val store = reopen()
        store.accept(poll(), stopping = true)
        assertEquals(windows, reopen().seed(watching)?.text("windows"))
        val encrypted = File(app.noBackupFilesDir, "vault/traffic-usage").readBytes().decodeToString()
        assertFalse(encrypted.contains("example.reader") || encrypted.contains(budget.id))

        val paused = watching.withPolicyEnabled("rules", rule.id, false)
        app.settings.value = cfg.withProfile(paused)
        store.reconcile(requireNotNull(app.settings.value))
        assertFalse(requireNotNull(store.seed(paused)).has("windows"))
        store.accept(poll(), stopping = true)
        val restarted = reopen()
        assertFalse(requireNotNull(restarted.seed(paused)).has("windows"))
        assertEquals(33L, restarted.totals.value.getValue(key).getLong("used"))
    }

    @Test fun warningsRoundUpDoNotRepeatOnRestartAndHideLockedBudgetNames() {
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        app.settings.value = cfg.change("lock" to true)
        val store = reopen()
        store.accept(update(80))
        assertTrue(manager.activeNotifications.isEmpty())
        store.accept(update(81), stopping = true)
        val notice = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertEquals("Data budget", notice.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notice.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("80%"))
        val intent = shadowOf(notice.contentIntent).savedIntent
        assertEquals(OPEN_BUDGETS, intent.action)
        assertNull(intent.extras)
        manager.cancelAll()

        val restored = reopen()
        restored.accept(update(100))
        assertTrue(manager.activeNotifications.isEmpty())
        restored.accept(update(101))
        val limit = manager.activeNotifications.single().notification
        assertTrue(limit.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("blocked"))
        restored.reconcile(cfg.withProfile(profile.withBudget(budget.change("enabled" to false))))
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(101L, restored.totals.value.getValue(key).getLong("used"))
    }

    @Test fun warningMathHandlesTheLargestAllowanceAndRespectsDisabledWarnings() {
        val largest = budget.change("limit" to Long.MAX_VALUE, "warn" to 99)
        val threshold = Long.MAX_VALUE - Long.MAX_VALUE / 100
        assertEquals(0, largest.budgetStage(threshold - 1))
        assertEquals(99, largest.budgetStage(threshold))
        assertEquals(100, largest.budgetStage(Long.MAX_VALUE))
        assertEquals(0, largest.change("warn" to 0).budgetStage(Long.MAX_VALUE))
        assertEquals(0, largest.change("enabled" to false).budgetStage(Long.MAX_VALUE))
    }

    @Test fun cyclesUseLocalMidnightAcrossShortMonthsLeapYearsAndBothClockChanges() {
        val zone = ZoneId.of("America/New_York")
        fun at(time: String) = Instant.parse(time).toEpochMilli()
        fun cycle(definition: Doc, start: String, end: String) {
            val expected = at(start) to at(end)
            assertEquals(expected, definition.budgetCycle(expected.first, zone))
            assertEquals(expected, definition.budgetCycle(expected.second - 1, zone))
            assertEquals(expected.second, definition.budgetCycle(expected.second, zone).first)
        }
        cycle(budget, "2023-02-28T05:00:00Z", "2023-03-31T04:00:00Z")
        cycle(budget, "2024-01-31T05:00:00Z", "2024-02-29T05:00:00Z")
        cycle(budget, "2024-02-29T05:00:00Z", "2024-03-31T04:00:00Z")
        cycle(budget.change("period" to "day", "day" to 1), "2024-03-10T05:00:00Z", "2024-03-11T04:00:00Z")
        cycle(budget.change("period" to "week", "day" to 7), "2024-11-03T04:00:00Z", "2024-11-10T05:00:00Z")
    }
}
