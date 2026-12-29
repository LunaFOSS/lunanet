package com.lunanet.app

import android.Manifest
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Suppress("DEPRECATION")
private fun observation(id: String, at: Long, strength: Int, name: String = "Workshop") = ScanResult().apply {
    BSSID = "02:11:22:33:44:$id"
    SSID = name
    frequency = if (id == "02") 2437 else 2412
    level = strength
    channelWidth = ScanResult.CHANNEL_WIDTH_20MHZ
    capabilities = "[RSN-PSK-CCMP][ESS]"
    timestamp = at * 1_000
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
internal class WifiScanTest {
    @Test fun oldAndroidUsesCapabilitiesAndOnlyRealUniqueObservations() {
        val points = wifiAccessPoints(listOf(
            observation("01", 100, -40),
            observation("01", 200, -70),
            observation("02", 190, -50, ""),
            observation("03", 210, -52, UNKNOWN_WIFI_NAME),
            observation("04", 0, -56),
            observation("05", 201, -127),
            observation("06", 300, -55),
            observation("07", 180, -55).apply { BSSID = "02:00:00:00:00:00" },
        ), 250)
        assertEquals(listOf(210L, 200L, 190L), points.map { it.seenMs })
        assertEquals(-70, points[1].level)
        assertTrue(points[1].security.contains("Personal"))
        val results = NearbyOptions().networks(points)
        assertEquals(3, results.size)
        assertEquals(2, results.count { it.single().name == "Hidden network" })
    }

    @Test fun cachedResultsCannotCompleteARefreshAndRevocationPurgesIdentifiers() {
        val point = wifiAccessPoints(listOf(observation("01", 100, -50)), 500).single()
        val active = CurrentNetwork(LinkType.WIFI, wifi = WifiLink(point.ssid, point.bssid, 2412, -60))
        val survey = WifiSurvey()
        val cached = WifiScan(null, points = listOf(point))
        survey.accept(500, active, cached)
        survey.toggle(point)
        survey.accept(1_000, null, cached.copy(requested = true))
        survey.accept(3_000, active, cached)
        assertTrue(survey.waiting)
        survey.accept(17_000, active, cached)
        assertFalse(survey.waiting)
        assertTrue(survey.message.isNotEmpty())
        assertEquals(listOf(100L), survey.history.readings(0, point.bssid).map { it.at })
        survey.accept(20_000, active, cached.copy(points = listOf(point.copy(seenMs = 19_990))))
        assertTrue(survey.message.isEmpty())
        survey.accept(21_000, CurrentNetwork(LinkType.OFFLINE), WifiScan(null, ScanAvailability.DISABLED))
        survey.accept(22_000, active, WifiScan(WifiAccess.LOCATION))
        assertTrue(survey.points.isEmpty())
        assertTrue(survey.selected.isEmpty())
        assertTrue(survey.history.readings(0, point.bssid).isEmpty())
        assertTrue(survey.history.changes(0).isEmpty())
        assertNull(survey.network?.wifi?.bssid)
    }

    @Test fun missingSplitChannelDataDoesNotInventOverlappingNeighbors() {
        val result = observation("01", 100, -51).apply {
            frequency = 5180
            channelWidth = ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ
            centerFreq0 = 5210
            centerFreq1 = 0
            capabilities = "[OWE_TRANSITION][ESS]"
        }
        val signal = WifiSignal(wifiAccessPoints(listOf(result), 110).single())
        assertEquals("Open / Enhanced Open (OWE)", signal.point.security)
        assertTrue(signal.incomplete)
        assertEquals(listOf(WifiChannelBlock(5210, 80)), signal.blocks)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w380dp-h820dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WifiAnalyzerTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Test fun compareAnIndividualAccessPointOnASharedNetworkWithTheVpnOff() {
        ui.awaitText("Activity")
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        val now = SystemClock.elapsedRealtime()
        shadowOf(app.getSystemService(WifiManager::class.java)).apply {
            setWifiState(WifiManager.WIFI_STATE_ENABLED)
            setStartScanSucceeds(false)
            setScanResults(listOf(observation("01", now, -46), observation("02", now, -77),
                observation("03", now, -68, "Garden")))
        }
        assertEquals(WifiAccess.OFF, runBlocking { app.wifiScan(false, true, true).access })
        app.settings.value = initial().change("readWifi" to true, "theme" to "DARK")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Wi-Fi analyzer").performScrollTo().performClick()
        ui.awaitText("Signal by channel (dBm)")
        ui.onNodeWithText("Android declined", substring = true).assertDoesNotExist()
        ui.preview("wifi-channels", dialogWithText("Wi-Fi analyzer"))
        ui.onNodeWithText("Scan now").performClick()
        ui.awaitText("Android declined", substring = true)
        ui.onNodeWithText("Nearby").performClick()
        ui.onNodeWithText("2 access points", substring = true).performClick()
        ui.onNodeWithText("02:11:22:33:44:02").assertIsDisplayed()
        ui.preview("wifi-nearby", dialogWithText("Wi-Fi analyzer"))
        ui.onNodeWithText("Name, BSSID or security").performTextReplacement("44:02")
        ui.onNodeWithText("Garden").assertDoesNotExist()
        ui.onNodeWithText("Workshop").performClick()
        ui.onNodeWithText("02:11:22:33:44:02").assertIsDisplayed()
        ui.onNodeWithText("Compare in History").performClick()
        ui.awaitText("Network changes")
        ui.onNodeWithText("-77 dBm", substring = true).assertExists()
        ui.preview("wifi-compare", dialogWithText("Wi-Fi analyzer"))
        ui.onNodeWithText("Auto scan").performClick()
        ui.onNodeWithText("Auto · 35 s").assertIsSelected()
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Auto scan")
        ui.onNodeWithText("Auto scan").assertIsNotSelected()
        ui.onNodeWithText("Workshop").assertExists()
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(false)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Turn on Android Location")
        ui.onNodeWithText("Workshop").assertDoesNotExist()
        assertEquals(Phase.OFF, app.phase.value)
    }
}
