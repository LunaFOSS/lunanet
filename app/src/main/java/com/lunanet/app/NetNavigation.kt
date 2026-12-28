package com.lunanet.app

import android.content.Intent
import android.service.quicksettings.TileService
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

internal enum class Screen(val label: String, val icon: ImageVector) {
    Home("Home", Icons.Outlined.Home),
    Network("Network", Icons.Outlined.Hub),
    Rules("Rules", Icons.Outlined.Tune),
    Activity("Activity", Icons.Outlined.Insights),
    Tools("Tools", Icons.Outlined.Build)
}

@Composable
private fun TabLabel(screen: Screen) {
    Text(screen.label, maxLines = 1, autoSize = TextAutoSize.StepBased(10.sp, 12.sp),
        overflow = TextOverflow.Ellipsis)
}

@Composable
private fun SideTabs(tab: Screen, navigate: (Screen) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxHeight().systemBarsPadding(), contentAlignment = Alignment.Center) {
        // Fit all destinations when the interface is enlarged. Keep system-sized
        // tap targets and allow scrolling in unusually short split windows.
        val current = LocalDensity.current
        val system = LocalUnscaledDensity.current ?: current
        val pixels = constraints.maxHeight / Screen.entries.size
        val scale = minOf(current.density, maxOf(system.density, pixels / 56f))
        val density = Density(scale, current.fontScale)
        CompositionLocalProvider(LocalDensity provides density) {
            val height = with(density) { pixels.toDp().coerceIn(52.dp, 80.dp) }
            Column(Modifier.width(80.dp).verticalScroll(rememberScrollState()).selectableGroup(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                for (screen in Screen.entries) {
                    NavigationRailItem(tab == screen, { navigate(screen) }, { Icon(screen.icon, null) },
                        modifier = Modifier.height(height), label = { TabLabel(screen) })
                }
            }
        }
    }
}

@Composable
internal fun NetFrame(
    tab: Screen, settings: Boolean, navigate: (Screen) -> Unit, snackbar: SnackbarHostState,
    topBar: @Composable () -> Unit, content: @Composable (PaddingValues) -> Unit,
) {
    val side = landscapeWindow() && !settings
    Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        if (side) Surface(color = MaterialTheme.colorScheme.surfaceContainer) { SideTabs(tab, navigate) }
        Scaffold(Modifier.weight(1f), snackbarHost = { SnackbarHost(snackbar) }, topBar = topBar, bottomBar = {
            if (!settings && !side) NavigationBar {
                for (screen in Screen.entries) {
                    NavigationBarItem(tab == screen, { navigate(screen) }, { Icon(screen.icon, null) },
                        label = { TabLabel(screen) })
                }
            }
        }, content = content)
    }
}

// If Android evicts the process while another app is in front, only the tab
// names survive. Searches, drafts and inspected records stay in task memory.
internal class NetNavigation(private val saved: SavedStateHandle) : ViewModel() {
    private val visits = (saved.get<Any>("tabs") as? List<*>).orEmpty()
        .mapNotNull { name -> Screen.entries.find { it.name == name } }.distinct()
        .ifEmpty { listOf(Screen.Home) }.toMutableStateList()
    private fun saveTabs() { saved["tabs"] = visits.mapTo(ArrayList()) { it.name } }
    val tab get() = visits.last()
    val canGoBack get() = visits.size > 1
    private val activityTab = HistoryNavigation()
    private var session by mutableStateOf<HistoryNavigation?>(null)
    val history get() = session ?: activityTab
    val servers = ServerFilters()
    val rules = mutableMapOf<String, RuleView>()
    var toolRequest by mutableStateOf<NetworkTool?>(null)
    var lookup by mutableStateOf<LookupVisit?>(null)
    var databases by mutableStateOf<DatabaseVisit?>(null)
    var captures by mutableStateOf<CaptureWorkspace?>(null)
        private set
    fun openCaptures(app: NetApplication) {
        if (captures == null) captures = CaptureWorkspace(app)
    }
    fun closeCaptures() {
        captures?.close()
        captures = null
    }
    override fun onCleared() = closeCaptures()

    var transfer: TransferVisit? = null
    var homeRequest by mutableIntStateOf(0)
    var budgetRequest by mutableStateOf(false)
    var alertRequest by mutableStateOf<String?>(null)
    var firewallRequest by mutableStateOf<String?>(null)
    var handledHomeRequest by mutableIntStateOf(0)

    // The dashboard opens a fresh session view. Leaving it restores the
    // Activity tab's own filters, details and scroll position.
    fun openSession() {
        navigate(Screen.Activity)
        session = HistoryNavigation().apply {
            path.last().reset(HistoryQuery(period = HistoryPeriod.SESSION))
        }
    }

    fun navigate(next: Screen) {
        session = null
        if (tab == next) return
        closeCaptures()
        toolRequest = null
        lookup = null
        databases = null
        // Keep one visit per tab. Revisiting a tab moves it to the top.
        visits.remove(next)
        visits.add(next)
        saveTabs()
    }

    fun back(from: Screen) {
        if (!canGoBack || tab != from) return
        closeCaptures()
        session = null
        visits.removeAt(visits.lastIndex)
        saveTabs()
    }

    // A launcher tap simply resumes the current visit. An explicit Android
    // destination supersedes any prompt or pending alert, even while locked.
    fun handle(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val home = intent.action == TileService.ACTION_QS_TILE_PREFERENCES
        val alert = intent.alertToken()
        val firewall = intent.firewallToken()
        val budgets = intent.action == OPEN_BUDGETS
        if (!home && alert == null && firewall == null && !budgets) return
        budgetRequest = budgets
        alertRequest = alert
        firewallRequest = firewall
        if (home) homeRequest++ else handledHomeRequest = homeRequest
    }
}
