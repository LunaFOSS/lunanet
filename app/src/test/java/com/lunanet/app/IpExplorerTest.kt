package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class IpExplorerTest {
    @get:Rule val ui = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as NetApplication

    @Test fun normalizedInputAndRuleDraftUseTheSameTarget() = runBlocking {
        val asn = requireNotNull(explorerTarget(" as 0004000000001 "))
        assertEquals(asn, explorerTarget("4000000001"))
        assertEquals("4000000001", asn.query.reportRule(emptyList(), emptyMap())?.text("asns"))
        assertEquals("2001:db8::5", explorerTarget("2001:0db8::5")?.value)
        assertEquals(HistoryField.OPERATOR, explorerTarget("Example Networks")?.field)
        for (invalid in listOf("", "AS0", "4294967296", "2001::db8::5", "300.1.2.3")) {
            assertNull(invalid, explorerTarget(invalid))
        }
    }

    @Test fun bundledDatabaseAgreesAcrossPrefixSearchOperatorAndActivity() {
        val databases = app.ipDatabases.value
        val db = requireNotNull(databases.database(NetworkDatabase.ASN))
        val connection = HistoryEntry("connection", 1000, ip = "1.1.1.1", app = "example.test", domain = "one.example", down = 100)
        val ip = db.explore(requireNotNull(explorerTarget(connection.ip)), false) {}
        val asn = ip.related.single { it.field == HistoryField.ASN }
        val networks = db.explore(asn, false) {}
        assertTrue(networks.ipv4.count > 0)
        assertTrue(networks.related.contains(ip.related.single { it.field == HistoryField.OPERATOR }))
        val rows = listOf(connection, connection.copy(id = "dns", dns = true),
            connection.copy(id = "unrelated", ip = "192.0.2.1"))
        val scan = HistoryScan(2000, ZoneOffset.UTC, lookups = ActivityLookups(databases, ActivityTrackers { app.noBackupFilesDir }))
        val activity = asn.explorerActivity(rows, scan) {}
        assertEquals(100L, activity.total.down)
        val names = activity.groups.associate { it.field to it.top.single().name }
        assertEquals(connection.domain, names[HistoryField.DOMAIN])
        assertEquals(connection.ip, names[HistoryField.IP])
        assertEquals(connection.app, names[HistoryField.APP])
    }

    @Test fun exploresConnectionsAndClearsOldResultsOnEdit() {
        ui.waitUntil(10_000) { app.history.state.value.ready }
        app.settings.value = initial()
        val connection = HistoryEntry("sample", System.currentTimeMillis(), ip = "1.1.1.1", app = "sample.app",
            domain = "sample.example", status = "closed", down = 1024, up = 512)
        app.history.testState.value = HistoryState(ready = true, events = listOf(connection))
        ui.setContent { LunaTheme(mapOf("theme" to "DARK")) { IpExplorer(connection.ip) {} } }
        ui.awaitText("ASN database prefix")
        ui.awaitText("Country")
        ui.awaitText("View connections")
        ui.preview("ip-explorer", dialogWithText("IP and ASN explorer"))
        ui.onNodeWithText("Domains").performScrollTo().performClick()
        ui.onNodeWithText("≈ sample.example").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("IP address, ASN or operator").performScrollTo().performTextReplacement("AS0")
        ui.onNodeWithText("View connections").assertDoesNotExist()
        ui.onNodeWithText("Search").performClick()
        ui.awaitText("Enter an IPv4 or IPv6 address", substring = true)
    }
}
