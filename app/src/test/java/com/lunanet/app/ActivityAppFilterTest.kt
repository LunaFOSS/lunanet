package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ActivityAppFilterTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Before fun openActivity() {
        val app = ui.activity.application as NetApplication
        ui.awaitText("Activity")
        ui.waitUntil(10_000) { app.history.state.value.ready }
        val reader = app.installSample("Reader", android.R.drawable.ic_menu_agenda, "#366C60", pkg = "example.books")
        val music = app.installSample("Music", android.R.drawable.ic_media_play, "#614C92", pkg = "example.sound")
        val weather = app.installSample("Weather", android.R.drawable.ic_menu_compass, "#305385", pkg = "example.forecast")
        app.installSample("Maps", android.R.drawable.ic_menu_mapmode, "#32694C", pkg = "example.map")
        val now = System.currentTimeMillis()
        val row = HistoryEntry("books", now, app = reader, domain = "books.example", visibility = "tls",
            network = "mobile", protocol = "tcp", destPort = 443, status = "closed", down = 4096)
        val events = listOf(row,
            row.copy(id = "sound", time = now - 1000, app = music, domain = "radio.example", down = 84132),
            row.copy(id = "forecast", time = now - 2000, app = weather, domain = "weather.example"),
            row.copy(id = "wifi", time = now - 3000, network = "wifi", domain = "library.example"),
            row.copy(id = "unknown", time = now - 4000, app = "", domain = "", ip = "192.0.2.7"))
        val daily = events.take(3).mapIndexed { i, event ->
            HistoryEntry("day-$i", now, app = event.app, status = "total", down = 4096L shr i)
        }
        app.history.testState.value = HistoryState(events = events, daily = daily, ready = true)
        ui.onNodeWithText("Activity").performClick()
        ui.awaitText("Reader")
    }

    private fun choice(name: String) = ui.onNode(hasText(name) and isToggleable() and
        hasAnyAncestor(dialogWithText("Filter by app")))

    private fun filterChip(name: String) = ui.onNode(hasText(name) and hasContentDescription("Remove filter"))

    private fun openApps() {
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected().performClick()
        ui.onNodeWithText("All apps").performScrollTo().performClick()
    }

    private fun closeFilters() {
        ui.onNodeWithText("Close filters").assertDoesNotExist()
        ui.onNodeWithContentDescription("Close filters").assertIsDisplayed().assertIsSelected().performClick()
        ui.onNodeWithContentDescription("Close filters").assertDoesNotExist()
        ui.onNodeWithContentDescription("Filters and sort").assertIsDisplayed().assertIsNotSelected()
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    fun compactActivityActionsHaveLabelsAndFullTouchTargets() {
        val app = ui.activity.application as NetApplication
        app.settings.value = initial().change("uiScale" to "1.2", "theme" to "DARK")
        val history = app.history.testState
        val events = history.value.events.mapIndexed { i, e ->
            e.copy(status = when (i) { 1 -> "blocked"; 2 -> "failed"; else -> "closed" },
                blocked = if (i == 1) 1 else 0, failed = if (i == 2) 1 else 0,
                up = 220_345L, down = 21_234_567L)
        }
        history.value = history.value.copy(events = events)
        ui.awaitText("1 failed", substring = true)
        for (label in listOf("Search activity", "Filters and sort", "Saved views", "Activity actions", "Network reports")) {
            ui.onNodeWithContentDescription(label).assertIsDisplayed()
                .assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        }
        val count = ui.onNodeWithText("5 events").fetchSemanticsNode().boundsInRoot
        val totals = ui.onNodeWithText("1 failed").fetchSemanticsNode().boundsInRoot
        check(totals.top >= count.bottom) { "Traffic totals should have their own line" }
        ui.preview("activity-compact")
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected().performClick()
        ui.onNodeWithText("Status").performClick()
        ui.onNode(hasText("Blocked") and isSelectable()).performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.onNodeWithText("radio.example").assertIsDisplayed()
        val buttons = listOf("Search activity", "Close filters", "Saved views", "Activity actions")
        check(buttons.map { ui.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot.top }
            .distinct().size == 1) { "Toolbar actions should fit on one line" }
        ui.preview("activity-filters-compact")
        closeFilters()
        filterChip("Blocked").assertIsDisplayed()
        ui.onNodeWithText("1 event").assertIsDisplayed()
        ui.onNodeWithText("radio.example").assertIsDisplayed()
        ui.onNodeWithText("books.example").assertDoesNotExist()
        ui.onNodeWithContentDescription("Filters and sort").performTouchInput { longClick() }
        ui.onNodeWithText("Filters and sort").assertIsDisplayed()
        ui.onNodeWithText("Apply").assertDoesNotExist()
    }

    private fun back() {
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }

    @Test fun findAnInlineFilterByValueFromDeepInHistory() {
        val history = (ui.activity.application as NetApplication).history.testState
        val rows = history.value.events
        history.value = history.value.copy(events = rows + List(100) { i ->
            rows.first().copy(id = "event-$i", domain = "more-$i.example", time = rows.last().time - i - 1)
        })
        ui.awaitText("105 events")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(70)
        ui.onNodeWithText("library.example").assertDoesNotExist()
        ui.onNodeWithContentDescription("Filters and sort").assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription("All filter categories").assertIsDisplayed().performClick()
        ui.onNodeWithText("Search filters").performTextInput("Wi-Fi")
        ui.onNode(hasText("Networks") and hasAnyAncestor(dialogWithText("Filter categories"))).performClick()
        ui.awaitDialogsClosed()
        ui.onNode(hasText("Wi-Fi") and isSelectable()).performClick()
        ui.awaitText("1 event")
        ui.onNodeWithText("library.example").assertIsDisplayed()
        closeFilters()
        back()
        ui.awaitText("105 events")
    }

    @Test fun watchCurrentResultsSavesTheFiltersWithoutChangingTheOpenView() {
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        ui.onNodeWithContentDescription("Search activity").performClick()
        ui.onNodeWithText("Search activity").performTextInput("library")
        ui.awaitText("1 event")
        ui.onNodeWithContentDescription("Activity actions").performClick()
        ui.preview("activity-actions", dialogWithText("Activity actions"))
        ui.onNodeWithText("Watch traffic").performScrollTo().performClick()
        ui.onNodeWithText("Save view and alert").assertIsNotEnabled()
        ui.onNodeWithText("Saved view name").performTextInput("Reading")
        ui.onNodeWithText("Save view and alert").performScrollTo().performClick()
        ui.waitUntil(10_000) { app.settings.value!!.activityViews().isNotEmpty() }
        val watch = app.settings.value!!.activityViews().single()
        check(watch.source == HistorySource.EVENTS && watch.query.search == "library")
        check(watch.name == "Reading" && watch.alert?.enabled == true)
        ui.awaitDialogsClosed()
        ui.onNodeWithText("library.example").assertIsDisplayed()
        ui.onNodeWithText("books.example").assertDoesNotExist()
    }

    @Test fun inlineFiltersUndoNewestFirstEvenAfterCollapsingTheControls() {
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected().performClick()
        ui.onNode(isDialog()).assertDoesNotExist()
        ui.onNodeWithText("Apply").assertDoesNotExist()
        ui.onNode(hasText("Reader") and isSelectable()).performScrollTo().performClick()
        ui.awaitText("2 events")
        ui.onNodeWithText("books.example").assertIsDisplayed()
        ui.onNodeWithText("radio.example").assertDoesNotExist()
        ui.preview("activity-inline-apps")
        ui.onNodeWithText("Networks").performScrollTo().performClick()
        ui.onNodeWithText("Wi-Fi").performClick().assertIsSelected()
        ui.awaitText("1 event")
        ui.onNodeWithText("library.example").assertIsDisplayed()
        ui.onNodeWithText("books.example").assertDoesNotExist()
        ui.onNodeWithText("Mobile data").performClick().assertIsSelected()
        ui.awaitText("2 events")
        ui.onNodeWithText("books.example").assertIsDisplayed()
        back()
        ui.awaitText("1 event")
        ui.onNodeWithText("Wi-Fi").assertIsSelected()
        ui.onNodeWithText("Mobile data").assertIsNotSelected()
        ui.onNodeWithText("library.example").assertIsDisplayed()
        closeFilters()
        back()
        ui.awaitText("2 events")
        filterChip("Reader").assertIsDisplayed()
        back()
        ui.awaitText("5 events")
        back()
        ui.onNodeWithText("Home").assertIsSelected()
    }

    @Test fun filtersAreStagedAndApplyTogetherWhileBackCancelsDraftEdits() {
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("IP version").performScrollTo().performClick()
        ui.onNodeWithText("All filters").assertIsDisplayed().performClick()
        val dialog = dialogWithText("All filters")
        fun inPage(text: String) = ui.onNode(hasText(text) and hasAnyAncestor(dialog))
        inPage("Wi-Fi").performScrollTo().performClick()
        inPage("TCP").performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.preview("all-filters-technical", dialog)
        back()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("5 events").assertIsDisplayed()
        ui.onNodeWithText("All filters").performClick()
        inPage("Apps").performClick()
        choice("Reader").performClick()
        ui.onNodeWithText("Done").performClick()
        inPage("Wi-Fi").performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.preview("all-filters", dialog)
        inPage("Match specific values").performScrollTo().performClick()
        ui.onNodeWithText("Search fields").performTextInput("port")
        ui.onNodeWithText("Port").performClick()
        ui.awaitText("443")
        ui.onNodeWithText("443").performClick()
        inPage("Apply").performClick()
        ui.awaitDialogsClosed()
        ui.awaitText("1 event")
        ui.onNodeWithText("library.example").assertIsDisplayed()
        ui.onNodeWithText("books.example").assertDoesNotExist()
        back()
        ui.awaitText("5 events")
        ui.onNodeWithText("radio.example").assertIsDisplayed()
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    fun fullEditorOnSmallUsageScreenHasPinnedActionsAndValidatesDates() {
        val app = ui.activity.application as NetApplication
        app.settings.value = initial().change("uiScale" to "1.2", "theme" to "DARK")
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("All filters").assertIsDisplayed().performClick()
        val dialog = dialogWithText("All filters")
        fun inPage(text: String) = ui.onNode(hasText(text) and hasAnyAncestor(dialog))
        inPage("Country").assertDoesNotExist()
        inPage("DNS lookups").assertDoesNotExist()
        inPage("Listed in").assertDoesNotExist()
        inPage("Time period").performScrollTo().performClick()
        ui.onNodeWithText("Date range").performScrollTo().performClick()
        inPage("From (YYYY-MM-DD)").performScrollTo().performTextReplacement("broken")
        inPage("Apply").assertIsNotEnabled()
        inPage("Reset").assertIsDisplayed().performClick()
        inPage("Sort by").performScrollTo()
        inPage("Apply").assertIsDisplayed().assertIsEnabled()
        ui.preview("all-filters-compact", dialog)
        back()
        ui.awaitDialogsClosed()
        ui.onNodeWithText("Data usage").assertIsSelected()
    }

    @Test fun installedDatabasesAddFiltersAndPickingAValueUsesLocalMetadata() {
        val app = ui.activity.application as NetApplication
        val radar = DatabaseSource.RADAR
        radar.trackerIndex(app.noBackupFilesDir).install(mapOf("books.example" to TrackerInfo(
            owner = "Reader labs", fingerprinting = 3, cookies = 0.2, category = "Analytics, Advertising"))) {}
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("All filters").performClick()
        val dialog = dialogWithText("All filters")
        fun inPage(text: String) = ui.onNode(hasText(text) and hasAnyAncestor(dialog))
        ui.awaitText(radar.title)
        inPage(radar.title).performScrollTo().performClick()
        ui.awaitText("1 event")
        ui.preview("all-filters-domains", dialog)
        inPage("Match specific values").performScrollTo().performClick()
        ui.onNodeWithText("Search fields").performTextInput("tracker")
        ui.onNodeWithText("Tracker Radar category").performClick()
        ui.awaitText("Advertising")
        ui.onNodeWithText("Advertising").performClick()
        inPage("Apply").performClick()
        ui.awaitDialogsClosed()
        ui.awaitText("1 event")
        ui.onNodeWithText("books.example").assertIsDisplayed()
        ui.onNodeWithText("library.example").assertDoesNotExist()
        app.databases.remove(radar)
        ui.awaitText("No matches")
        back()
        ui.awaitText("5 events")
    }

    @Test fun groupedViewKeepsTheOpenFiltersWhenBackReturnsFromAnApp() {
        ui.onNodeWithContentDescription("Filters and sort").assertIsNotSelected().performClick()
        ui.onNodeWithText("Group by").performScrollTo().performClick()
        ui.onNodeWithText("App").performScrollTo().performClick()
        ui.awaitText(trafficBytes(8192))
        ui.onNode(hasText("Reader") and hasText(trafficBytes(8192))).performClick()
        ui.awaitText("books.example")
        ui.onNodeWithContentDescription("Close filters").assertDoesNotExist()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.awaitText(trafficBytes(8192))
        ui.onNodeWithContentDescription("Close filters").assertIsDisplayed().assertIsSelected()
        ui.onNodeWithText("Group by").assertIsDisplayed().assertIsSelected()
        ui.onNodeWithText("App").assertIsDisplayed().assertIsSelected()
    }

    @Test fun inlineGroupSelectionAndTheFullPickerShareMembershipAndExclusions() {
        val app = ui.activity.application as NetApplication
        val cfg = initial()
        val media = doc("id" to newId(), "name" to "Media", "apps" to "example.books, example.sound")
        val profile = cfg.profiles.single().replace("appGroups", media)
        app.settings.value = cfg.withProfile(profile)
        ui.onNodeWithContentDescription("Filters and sort").performClick()
        ui.onNodeWithText("App groups").performScrollTo().performClick()
        ui.awaitText("Media")
        ui.onNodeWithText("Media").performClick()
        ui.awaitText("3 events")
        ui.onNodeWithText("weather.example").assertDoesNotExist()
        ui.onNode(hasText("Weather") and isSelectable()).performScrollTo().performClick()
        ui.awaitText("4 events")
        ui.onNodeWithText("All filters").performClick()
        val full = dialogWithText("All filters")
        ui.onNode(hasText("Apps") and hasAnyAncestor(full)).performClick()
        choice("Reader").assertIsOn().assertIsNotEnabled()
        choice("Weather").assertIsOn().performClick()
        ui.onNodeWithText("Hide").performClick()
        ui.preview("activity-app-group-picker", dialogWithText("Filter by app"))
        ui.onNodeWithText("Done").performClick()
        ui.onNode(hasText("Apply") and hasAnyAncestor(full)).performClick()
        ui.awaitText("2 events")
        ui.onNodeWithText("weather.example").assertIsDisplayed()
        ui.onNodeWithText("books.example").assertDoesNotExist()
        app.settings.value = cfg.withProfile(profile.replace("appGroups", media.change("apps" to "example.books")))
        ui.awaitText("3 events")
        ui.onNodeWithText("radio.example").assertIsDisplayed()
        back()
        ui.awaitText("3 events")
        ui.onNodeWithText("radio.example").assertDoesNotExist()
        ui.onNodeWithText("books.example").assertIsDisplayed()
    }

    @Test fun multipleAppsCombineWithNetworkAndBackCancelsPickerChanges() {
        openApps()
        val search = ui.onNodeWithText("Search apps")
        search.performTextInput("EXAMPLE.BOOKS")
        choice("Reader").performClick().assertIsOn()
        choice("Music").assertDoesNotExist()
        ui.onNodeWithContentDescription("Clear app search").performClick()
        choice("Music").performClick().assertIsOn()
        ui.preview("filter-apps", dialogWithText("Filter by app"))
        ui.onNodeWithText("Done").performClick()

        ui.onNodeWithText("All apps").performScrollTo().performClick()
        choice("Reader").assertIsOn()
        ui.onNodeWithText("Clear").performClick()
        choice("Reader").assertIsOff()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Filter by app").assertDoesNotExist()
        ui.onNodeWithText("Networks").performScrollTo().performClick()
        ui.onNodeWithText("Mobile data").performScrollTo().performClick()
        ui.awaitText("books.example")
        ui.preview("activity-filters")
        closeFilters()
        ui.onNodeWithText("radio.example").assertIsDisplayed()
        ui.onNodeWithText("library.example").assertDoesNotExist()
        ui.onNodeWithText("weather.example").assertDoesNotExist()
        ui.onNodeWithText("192.0.2.7").assertDoesNotExist()
        ui.preview("filtered-history")
        filterChip("Reader").performClick()
        ui.awaitText("radio.example")
        ui.onNodeWithText("books.example").assertDoesNotExist()
        filterChip("Music").performClick()
        ui.awaitText("weather.example")
        ui.onNodeWithText("library.example").assertDoesNotExist()
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
    fun usagePeriodShortcutChangesOnlyTheTimeWindowAndSupportsBack() {
        val history = (ui.activity.application as NetApplication).history.testState
        val totals = history.value.daily.mapIndexed { index, row ->
            row.copy(network = if (index == 2) "wifi" else "mobile",
                time = if (index == 1) row.time - 86_400_000L else row.time)
        }
        history.value = history.value.copy(daily = totals)
        ui.onNodeWithText("Data usage").performClick()
        ui.onNodeWithText("Mobile data").performClick()
        ui.awaitText("Music")
        ui.onNodeWithContentDescription("Usage period").performClick()
        ui.onNodeWithText("Today").performScrollTo().performClick()
        ui.awaitText("Reader")
        ui.onNodeWithText("Music").assertDoesNotExist()
        ui.onNodeWithText("Weather").assertDoesNotExist()
        back()
        ui.awaitText("Music")
        ui.onNodeWithText("Weather").assertDoesNotExist()
        back()
        ui.onNodeWithText("Mobile data").assertIsSelected()
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp")
    fun hiddenAppsAffectUsageTotalsIndependentlyFromHistory() {
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText(trafficBytes(7168))
        openApps()
        ui.onNodeWithText("Hide").performClick()
        ui.onNodeWithText("Search apps").performTextInput("Rea")
        choice("Reader").performClick()
        ui.onNodeWithText("Done").performClick()
        ui.awaitText(trafficBytes(3072))
        closeFilters()
        filterChip("Hide  ·  Reader").assertIsDisplayed()
        ui.onNodeWithText(trafficBytes(3072)).assertIsDisplayed()
        ui.onNode(hasText("Reader") and hasText(trafficBytes(4096))).assertDoesNotExist()
        ui.onNodeWithText("History").performClick()
        ui.awaitText("books.example")
        ui.onNodeWithText("Data usage").performClick()
        ui.awaitText(trafficBytes(3072))
        ui.onNodeWithText("Reset view").performClick()
        ui.awaitText(trafficBytes(7168))
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
    fun longAppListKeepsActionsAvailableOnSmallScreens() {
        val app = ui.activity.application as NetApplication
        val history = app.history.testState
        val extra = (1..30).map { i ->
            HistoryEntry("row-$i", System.currentTimeMillis() - 60_000, app = "sample.client$i", ip = "192.0.2.$i")
        }
        history.value = history.value.copy(events = history.value.events + extra)
        openApps()
        val dialog = dialogWithText("Filter by app")
        val list = ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(dialog))
        choice("Music").performClick()
        list.performScrollToNode(hasText("Maps"))
        choice("Maps").performClick()
        ui.onNodeWithText("2 selected").assertIsDisplayed()
        ui.onNodeWithText("Done").assertIsDisplayed().performClick()
        closeFilters()
        ui.awaitText("Maps")
        filterChip("Maps").performScrollTo().assertIsDisplayed()
        filterChip("Music").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("weather.example").assertDoesNotExist()
    }

    @Test fun unknownTrafficAndAppsWithoutRecordsCanBeSelected() {
        ui.onNodeWithText("Unknown app").assertIsDisplayed()
        ui.preview("activity-apps")
        openApps()
        choice("Unknown app").performClick()
        ui.onNodeWithText("Done").performClick()
        closeFilters()
        ui.awaitText("192.0.2.7")
        ui.onNodeWithText("books.example").assertDoesNotExist()

        val app = ui.activity.application as NetApplication
        app.phase.value = Phase.ON
        val history = app.history.testState
        history.value = HistoryState(ready = true)
        ui.awaitText("No matches")
        ui.onNodeWithText("Clear filters").performClick()
        ui.awaitText("Waiting for network activity…")
        openApps()
        ui.onNodeWithText("Search apps").performTextInput("Maps")
        ui.awaitText("example.map")
        choice("Maps").performClick()
        ui.onNodeWithText("Done").performClick()
        closeFilters()
        ui.awaitText("Maps")
        filterChip("Maps").performScrollTo().assertIsDisplayed()
        val first = HistoryEntry("first", System.currentTimeMillis(), app = "example.map", ip = "192.0.2.1")
        history.value = HistoryState(events = listOf(first, first.copy(id = "other", app = "example.maps", ip = "192.0.2.2")), ready = true)
        ui.awaitText("192.0.2.1")
        ui.onNodeWithText("192.0.2.2").assertDoesNotExist()
    }
}
