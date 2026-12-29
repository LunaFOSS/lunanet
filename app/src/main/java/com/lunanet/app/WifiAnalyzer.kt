package com.lunanet.app

import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

private enum class WifiPage(val title: String) {
    CHANNELS("Channels"), NEARBY("Nearby"), HISTORY("History")
}

@Composable
internal fun WifiAnalyzer(app: NetApplication, cfg: Doc, close: () -> Unit) {
    val enabled = cfg.optBoolean("readWifi")
    val survey = retain(enabled) { WifiSurvey() }
    val owner = LocalActivity.current as? LifecycleOwner ?: LocalLifecycleOwner.current
    LaunchedEffect(owner, survey) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { survey.observe(app, enabled) }
    }
    var page by retain { mutableStateOf(WifiPage.CHANNELS) }
    var permissions by rememberMenuState(false)
    val allowed = survey.scan?.restricted == false
    var detail by rememberTransientMenuState<WifiAccessPoint?>(null, allowed)
    val nearby = remember(allowed) { NearbyOptions() }
    SheetFrame(NetworkTool.WIFI.title, close, titleAction = {
        HelpButton("About Wi-Fi scans") {
            Text("Android shares cached readings. Scan now asks for a fresh scan. Auto scan repeats the request about every 35 seconds while this tool is in the foreground. Android may limit requests.")
            Spacer(Modifier.height(12.dp))
            Text("Nearby shows every reading with its age. Channels uses only the last two minutes. A signal closer to 0 dBm is stronger.")
            Spacer(Modifier.height(12.dp))
            Text("Android requires precise location for nearby networks. Access while using the app is enough. Luna keeps these readings in memory only for this visit.")
        }
    }) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (item in WifiPage.entries) FilterChip(page == item, { page = item }, { Text(item.title) })
        }
        val header = @Composable { SurveyStatus(app, survey) { permissions = true } }
        val state = rememberSaveableStateHolder()
        // Recheck access before showing identifiers again after a pause.
        if (survey.network == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@SheetFrame
        }
        state.SaveableStateProvider(page) {
            when (page) {
                WifiPage.CHANNELS -> Page {
                    header()
                    if (survey.scan?.available == true && survey.points.isNotEmpty()) {
                        val recent = survey.points.filter { survey.nowMs - it.seenMs <= CHANNEL_WINDOW }
                        if (recent.size != survey.points.size) Caption("Channels excludes readings over two minutes old. See all results in Nearby.")
                        if (recent.isNotEmpty()) WifiChannels(recent, survey.network?.wifi?.bssid) { detail = it }
                    }
                }
                WifiPage.NEARBY -> NearbyNetworks(survey, nearby, header) { detail = it }
                WifiPage.HISTORY -> Page {
                    header()
                    WifiHistoryContent(survey.history, survey.nowMs, survey.selected, survey::toggle) {
                        page = WifiPage.NEARBY
                    }
                }
            }
        }
    }
    if (survey.network != null) detail?.let { point ->
        val live = survey.points.find { it.bssid == point.bssid }
        AccessPointDetails(survey, live ?: point, live != null, close = { detail = null }) {
            survey.toggle(live ?: point)
            detail = null
            page = WifiPage.HISTORY
        }
    }
    if (permissions) PermissionsSheet(app, cfg) { permissions = false }
}

@Composable
private fun SurveyStatus(app: NetApplication, survey: WifiSurvey, permissions: () -> Unit) {
    val scan = survey.scan ?: return
    Panel {
        val radio = survey.network?.wifi
        if (radio != null) {
            val band = if (radio.frequency > 0) wifiBand(radio.frequency).title else ""
            val channel = wifiChannel(radio.frequency)?.let { "Ch $it" }.orEmpty()
            Line(radio.ssid.ifBlank { "Connected Wi-Fi" },
                joinFields(band, channel, radio.level?.let { "$it dBm" }.orEmpty()), Icons.Outlined.Wifi)
            HorizontalDivider()
        }
        when {
            scan.access == WifiAccess.LOCATION -> Line("Turn on Android Location", "Required to see nearby networks.",
                Icons.Outlined.LocationOn, { app.openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS) })
            scan.access != null -> Line("Wi-Fi name access", "Enable Wi-Fi names and allow precise location while using Luna to see nearby networks.",
                Icons.Outlined.Settings, permissions)
            scan.availability == ScanAvailability.DENIED -> Line("Check Wi-Fi permissions", scan.availability.hint, Icons.Outlined.Settings, permissions)
            scan.availability == ScanAvailability.DISABLED -> Line("Wi-Fi settings", scan.availability.hint,
                Icons.Outlined.WifiOff, { app.openSettings(Settings.ACTION_WIFI_SETTINGS) })
            !scan.available -> Line(scan.availability.hint)
            else -> ScanControls(survey)
        }
    }
}

@Composable
private fun ScanControls(survey: WifiSurvey) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(survey::request, enabled = !survey.waiting) {
            Text(if (survey.waiting) "Scanning…" else "Scan now")
        }
        FilterChip(survey.automatic, { survey.autoScan(!survey.automatic) },
            { Text(if (survey.automatic) "Auto · 35 s" else "Auto scan") },
            leadingIcon = if (survey.automatic) ({ Icon(Icons.Outlined.Check, null) }) else null)
    }
    val count = survey.points.size
    val newest = survey.points.maxOfOrNull { it.seenMs }
    Caption(if (newest == null) "No access points reported yet."
        else joinFields(if (count == 1) "1 access point" else "$count access points", "Newest ${seenAgo(survey.nowMs, newest)}"))
    if (survey.message.isNotEmpty()) Caption(survey.message)
}

internal fun seenAgo(now: Long, seen: Long) = if (now - seen < 1_000) "just now" else "${historyDuration(now - seen)} ago"
