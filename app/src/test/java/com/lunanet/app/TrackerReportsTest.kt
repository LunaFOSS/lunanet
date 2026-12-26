package com.lunanet.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class TrackerReportsTest {
    @get:Rule val ui = createComposeRule()

    @Test fun replacingARegionRequiresConfirmationAndAnAvailableDownloadRoute() {
        val route = mutableStateOf<DatabaseRoute?>(DatabaseRoute("travel", 1, "Travel"))
        val applied = mutableListOf<Pair<RadarAction, Set<String>>>()
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK", "uiScale" to "1.3")) {
                RadarRegions(RadarPicker.REGIONS, setOf("US", "CA"), route.value, {}) { action, regions ->
                    applied.add(action to regions)
                }
            }
        }
        ui.onNodeWithText(countryLabel("US")).performScrollTo().performClick()
        ui.onNodeWithText(countryLabel("GB")).performScrollTo().performClick()
        ui.onNodeWithText("Download").assertIsDisplayed()
        ui.preview("radar-regions-compact", dialogWithText("Tracker Radar regions"))
        ui.onNodeWithText("Download").performClick()
        ui.awaitText("Continue")
        ui.runOnIdle { route.value = null }
        ui.onNodeWithText("Continue").assertDoesNotExist()
        ui.onNodeWithText("Download").assertDoesNotExist()
        ui.onNodeWithText("Import ZIP").assertIsDisplayed()
        assertEquals(0, applied.size)
        ui.runOnIdle { route.value = DatabaseRoute("home", 2, "Home") }
        ui.onNodeWithText("via Home", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Download").performClick()
        ui.onNodeWithText("Continue").performClick()
        assertEquals(listOf(RadarAction.DOWNLOAD to setOf("CA", "GB")), applied)
    }

    @Test fun switchingSampleKeepsTheDomainOwnerPolicyAndAllMetricsTogether() {
        val ca = TrackerMatch("example.test", TrackerInfo(owner = "Sample Company", category = "Analytics",
            prevalence = 0.08, cookies = 0.0, fingerprinting = 0, privacyPolicy = "https://example.test/privacy"), "CA")
        val gb = TrackerMatch("cdn.example.test", TrackerInfo(owner = "Other Company", category = "Advertising",
            prevalence = 0.125, cookies = 0.03, fingerprinting = 3, privacyPolicy = "https://cdn.example.test/privacy"), "GB")
        val report = mutableStateOf(TrackerReport(DatabaseSource.RADAR, listOf(ca, gb)))
        val opened = mutableListOf<String>()
        val browser = object : UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        ui.setContent {
            LunaTheme(mapOf("theme" to "DARK")) {
                CompositionLocalProvider(LocalUriHandler provides browser) {
                    Surface { Page { TrackerDetails(report.value) } }
                }
            }
        }
        val title = ui.onNodeWithText(DatabaseSource.RADAR.title)
        title.performClick()
        ui.onNodeWithText(countryLabel("CA")).assertIsDisplayed()
        ui.onNodeWithText("8%").assertExists()
        ui.onNodeWithText("None observed (0/3)").assertExists()
        ui.onNodeWithText("Website sample").performClick()
        ui.onNodeWithText(countryLabel("US")).assertDoesNotExist()
        ui.onNodeWithText(countryLabel("GB")).performClick()
        ui.awaitDialogsClosed()
        ui.onNodeWithText(ca.info.owner).assertDoesNotExist()
        ui.onNodeWithText(ca.info.privacyPolicy).assertDoesNotExist()
        for (value in listOf(gb.host, gb.info.owner, gb.info.category, "12.5%", "3%", "Very likely (3/3)")) {
            ui.onNodeWithText(value).assertExists()
        }
        ui.preview("regional-tracker-report")
        ui.onNodeWithText("Privacy policy").performScrollTo().performClick()
        assertEquals(listOf(gb.info.privacyPolicy), opened)
        title.performScrollTo().performClick()
        title.performClick()
        ui.onNodeWithText(countryLabel("GB")).assertIsDisplayed()
        ui.runOnIdle { report.value = TrackerReport(DatabaseSource.RADAR, listOf(ca)) }
        ui.onNodeWithText(countryLabel("CA")).assertIsDisplayed()
        ui.onNodeWithText("Website sample").assertHasNoClickAction()
        ui.onNodeWithText(gb.host).assertDoesNotExist()
        ui.onNodeWithText(ca.info.privacyPolicy).assertExists()
    }
}
