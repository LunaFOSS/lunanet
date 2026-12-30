package com.lunanet.app

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import android.telephony.CellInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h720dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CellularAnalyzerTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Test @Config(sdk = [29], qualifiers = "en-rUS-w720dp-h360dp-land-notnight")
    fun androidTenReadsTheDefaultDataSimEvenWhenAnotherSimHandlesCalls() {
        ui.awaitText("Activity")
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY, true)
        ShadowSubscriptionManager.setDefaultVoiceSubscriptionId(1)
        ShadowSubscriptionManager.setDefaultDataSubscriptionId(4)
        val manager = app.getSystemService(TelephonyManager::class.java)
        shadowOf(manager).apply {
            setTelephonyManagerForSubscriptionId(4, manager)
            setNetworkOperatorName("Example Mobile")
            val lte = CellSignalStrengthLteBuilder.newBuilder().setRsrp(-93).build()
            setSignalStrength(SignalStrengthBuilder.newBuilder().setCellSignalStrengths(listOf(lte)).build())
        }
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Current network").performScrollTo().performClick()
        ui.onNode(hasText("Cellular analyzer") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        ui.awaitText("Default data SIM", substring = true)
        val analyzer = dialogWithText("Measurement time unknown")
        ui.onNode(hasText("-93 dBm") and hasAnyAncestor(analyzer)).assertExists()
        ui.preview("cellular-landscape", analyzer)
    }

    @Test fun cellularAccessIsIndependentOfWifiAndRecheckedOnResume() {
        ui.awaitText("Activity")
        app.installMobileRadio(-89)
        val location = shadowOf(app.getSystemService(LocationManager::class.java))
        location.setLocationEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE)
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder().setId(2).setSimSlotIndex(1).buildSubscriptionInfo(),
            ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder().setId(8).setSimSlotIndex(0)
                .setCarrierName("Another carrier").buildSubscriptionInfo(),
        )
        val manager = shadowOf(app.getSystemService(TelephonyManager::class.java))
        manager.setCallbackCellInfos(listOf(CellInfoLteBuilder.newBuilder().setRegistered(true)
            .setCellIdentity(CellIdentityLteBuilder.newBuilder().setCi(453).setEarfcn(1200).build())
            .setCellSignalStrength(CellSignalStrengthLteBuilder.newBuilder().setRsrp(-89).build()).build()))
        app.settings.value = initial().change("readWifi" to true)
        assertEquals(listOf(2), app.cellularReport()!!.sims.map { it.id })
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Cellular analyzer").performScrollTo().performClick()
        ui.awaitText("-89 dBm")
        ui.onNodeWithText("Cells").performClick()
        ui.onNodeWithText("Optional access").performClick()
        app.vault.useTestKey()
        ui.onNodeWithText("Cell details").performClick()
        ui.waitUntil(5_000) { app.settings.value?.optBoolean("readCells") == true }
        assertEquals(CellularAccess(cells = true), app.cellularAccess(app.settings.value))
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitText("453")
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        location.setLocationEnabled(false)
        app.settings.value = app.settings.value!!.change("readSims" to true)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.awaitText("Optional access")
        ui.onNodeWithText("453").assertDoesNotExist()
        val report = requireNotNull(app.cellularReport())
        assertEquals(CellularAccess(sims = true), report.access)
        assertEquals(listOf(8, 2), report.sims.map { it.id })
        assertEquals(listOf(false, true), report.sims.map { it.dataSim })
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertEquals(listOf(2), app.cellularReport()!!.sims.map { it.id })
        assertEquals(Phase.OFF, app.phase.value)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h720dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CellularScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun comparingSimsKeepsCellsAndHistorySeparate() {
        val survey = CellularSurvey()
        val other = CellularSim(3, false, 0, false, "Coast Mobile", "001 / 08", true,
            "In service", "LTE", listOf(RadioSignal("LTE", -106, androidLevel = 2)))
        for (i in 0..40) {
            val now = 120_000L + 3000 * i
            val lte = RadioSignal("LTE", -91 + i % 7, -18, 0, -67, 8, 3)
            val nr = RadioSignal("5G NR", -101 + i % 4, -11, 12, androidLevel = 2)
            val sim = CellularSim(2, true, 1, true, "Example Mobile", "001 / 02", false,
                "In service", "LTE", listOf(lte, nr), now)
            survey.accept(CellularReport(CellularAccess(true, true), if (i < 20) LinkType.WIFI else LinkType.MOBILE,
                listOf(other, sim)), now, 1_700_000_000_000L + now)
            survey.observations(2).cells = listOf(
                RadioCell(lte.copy(androidLevel = 1), true, CellInfo.CONNECTION_PRIMARY_SERVING, now, "00102",
                    if (i < 28) "256" else "315", 12, 75, 1300, listOf(3), 15_000),
                RadioCell(nr, false, CellInfo.CONNECTION_NONE, now, "00102", null, null, 41, 640000, listOf(78)),
            )
        }
        ui.setContent { LunaTheme(mapOf("theme" to "DARK")) { CellularScreen(survey, {}) {} } }
        fun checkLte() {
            ui.onNode(hasText("-86 dBm") and hasText("Good")).assertExists()
            ui.onNode(hasText("-18 dB") and hasText("Fair")).assertExists()
            ui.onNode(hasText("0 dB") and hasText("Poor")).assertExists()
        }
        checkLte()
        ui.onNodeWithText("Good · 3/4").assertExists()
        ui.onNode(hasText("-101 dBm") and hasText("Poor")).assertExists()
        ui.preview("cellular-signal", isDialog())
        ui.onNodeWithText("Cells").performClick()
        ui.onNodeWithText("315").assertIsDisplayed()
        checkLte()
        ui.onNodeWithText("Poor · 1/4").assertExists()
        ui.preview("cellular-cells", isDialog())
        ui.onNodeWithText("Neighbor", substring = true).performScrollTo().performClick()
        ui.onNodeWithText("640000").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("History").performClick()
        ui.onNodeWithText("Serving cell changed", substring = true).assertExists()
        ui.preview("cellular-history", isDialog())
        ui.onNodeWithText("SIMs").performClick()
        ui.onNodeWithText("eSIM").assertExists()
        ui.preview("cellular-sims", isDialog())
        ui.onAllNodesWithText("View signal")[0].performScrollTo().performClick()
        ui.onNode(hasText("-106 dBm") and hasText("Poor")).assertExists()
        ui.onNodeWithText("Cells").performClick()
        ui.onNodeWithText("315").assertDoesNotExist()
        ui.onNodeWithText("History").performClick()
        ui.onNodeWithText("Serving cell changed", substring = true).assertDoesNotExist()
    }

    @Test fun missingPowerDoesNotTurnRssiOrAndroidBarsIntoAStrengthRating() {
        val signal = RadioSignal("LTE", null, rsrq = -10, rssi = -63, androidLevel = 4)
        val sim = CellularSim(2, true, signals = listOf(signal))
        val survey = CellularSurvey()
        survey.accept(CellularReport(CellularAccess(), LinkType.WIFI, listOf(sim)), 1000, 1000)
        ui.setContent { LunaTheme { CellularScreen(survey, {}) {} } }
        ui.onNodeWithText("Power · RSRP").assertDoesNotExist()
        ui.onNodeWithText("-63 dBm").assertExists()
        ui.onNode(hasText("-10 dB") and hasText("Excellent")).assertExists()
        ui.onNodeWithText("Excellent · 4/4").assertExists()
    }
}
