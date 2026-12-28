package com.lunanet.app

import android.content.Intent
import android.net.VpnService
import kotlinx.coroutines.flow.first
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class Shortcut { PROFILES, DEFAULTS }

@Composable
internal fun NetScreen(app: NetApplication, cfg: Doc, navigation: NetNavigation, settingsNavigation: SettingsNavigation) {
    val links by app.links.collectAsStateWithLifecycle()
    val exits = remember(cfg) { cfg.connections.filter { it.isTail && it.text("exit").isNotBlank() } }
    val labels = remember(exits, links) {
        exits.associate { it.id to it.exitDescription(links.status(it.id)) }
    }
    CompositionLocalProvider(LocalExitLabels provides labels) {
        NetContent(app, cfg, links, navigation, settingsNavigation)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NetContent(app: NetApplication, cfg: Doc, reported: List<Doc>, navigation: NetNavigation,
    settingsNavigation: SettingsNavigation) {
    val tab = navigation.tab
    val scrollPositions = rememberSaveableStateHolder()
    val activity = navigation.history
    val servers = navigation.servers
    val settings = settingsNavigation.visible
    var shortcut by retain { mutableStateOf<Shortcut?>(null) }
    var editRule by retain { mutableStateOf<RuleDraft?>(null) }
    var editLink by retain { mutableStateOf<Doc?>(null) }
    var modeNetwork by retain { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var warn by remember { mutableStateOf<String?>(null) }
    var stop by remember { mutableStateOf(false) }
    val env by app.environment.collectAsStateWithLifecycle()
    val applied by app.appliedPolicy.collectAsStateWithLifecycle()
    val p = remember(cfg, env, applied) {
        cfg.currentProfile(env, applied?.profile)
    }
    val links = remember(reported, cfg.opt("connections")) { cfg.currentLinks(reported) }
    val planKey = remember(p) { p.routingChoices().toString() }
    var draft by retain(p.id, planKey, p.has("customPlan")) { mutableStateOf<ModeChoice?>(null) }
    var confirmMode by remember(p.id) { mutableStateOf<ModeRequest?>(null) }
    val phase by app.phase.collectAsStateWithLifecycle()
    val on = phase != Phase.OFF
    val automaticDefault = "default" in app.automationControls(p)
    var switching by remember(cfg, p, phase, automaticDefault) { mutableStateOf(false) }
    val switchVpn: (() -> Unit)? = if (!automaticDefault && !applying && (phase == Phase.ON || phase == Phase.OFF) &&
        cfg.hasVpnAlternatives(p)) ({ switching = true }) else null
    var serverChoice by remember(cfg, p, on) { mutableStateOf<ServerChoice?>(null) }
    var disable by remember(cfg, p, on) { mutableStateOf<Doc?>(null) }
    val error by app.error.collectAsStateWithLifecycle()
    val busy by app.importing.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val service = remember { Intent(context, NetService::class.java) }
    val documents = LocalDocuments.current
    LaunchedEffect(error) {
        if (error.isNotEmpty()) {
            snackbar.showSnackbar(error)
            app.error.compareAndSet(error, "")
        }
    }
    fun navigate(next: Screen) {
        navigation.navigate(next)
        settingsNavigation.close()
        shortcut = null
    }
    fun openFromAndroid(next: Screen) {
        navigate(next)
        editRule = null
        editLink = null
        modeNetwork = false
        draft = null
        confirmMode = null
        warn = null
        stop = false
        switching = false
        serverChoice = null
        disable = null
    }
    val homeRequest = navigation.homeRequest
    LaunchedEffect(homeRequest) {
        if (homeRequest == navigation.handledHomeRequest) return@LaunchedEffect
        navigation.handledHomeRequest = homeRequest
        openFromAndroid(Screen.Home)
    }
    // An explicit tile destination must take effect before recreating any
    // dialogs that were open when Luna locked.
    if (homeRequest != navigation.handledHomeRequest) return
    var alertVisit by retain { mutableIntStateOf(0) }
    LaunchedEffect(navigation.budgetRequest) {
        if (!navigation.budgetRequest) return@LaunchedEffect
        navigation.budgetRequest = false
        openFromAndroid(Screen.Activity)
        alertVisit++
        navigation.history.open(ActivityDestination.BUDGETS)
    }
    LaunchedEffect(navigation.alertRequest) {
        val token = navigation.alertRequest ?: return@LaunchedEffect
        val state = app.history.state.first { it.ready || it.error != null }
        if (state.ready) app.alerts.ready.first { it }
        if (navigation.alertRequest != token) return@LaunchedEffect
        val record = app.alerts.records.value.firstOrNull { it.token == token }
        navigation.alertRequest = null
        if (record != null) {
            openFromAndroid(Screen.Activity)
            alertVisit++
            navigation.history.openEvent(record.eventId)
        } else app.error.value = "This alert is no longer available."
    }
    fun start() {
        if ((context as? android.app.Activity)?.isDestroyed == true || app.serviceStarted) return
        fun launch() {
            if (app.serviceStarted) return
            val saved = app.settings.value ?: return
            try {
                val currentNetwork = app.network()
                if (saved.profile(currentNetwork).id != p.id) {
                    app.environment.value = currentNetwork
                    app.error.value = "The active profile changed. Review it before starting."
                    return
                }
                context.startForegroundService(service)
                navigate(Screen.Home)
            } catch (_: RuntimeException) {
                app.error.value = "Android couldn’t start Luna Net. Open the app and try again."
            }
        }
        try {
            val request = VpnService.prepare(context)
            if (request == null) launch() else documents.prepare(request, { app.error.value = "VPN permission declined. Nothing connected." }, ::launch)
        } catch (_: RuntimeException) {
            app.error.value = "Check VPN permissions in Android settings."
        }
    }
    fun requestStart() {
        val warning = cfg.planWarning(cfg.startProfile(app.network()))
        if (warning != null) warn = warning else start()
    }
    fun commit(request: ModeRequest) {
        if (applying) return
        applying = true
        app.save(onSaved = {
            applying = false
            draft = null
            if (!request.live && !app.serviceStarted) start()
        }, onError = { message -> applying = false; app.error.value = message }) { current ->
            val envNow = app.network()
            if (request.live != app.serviceStarted || app.currentProfile(current, envNow) !== request.profile ||
                current.connections != request.config.connections) {
                app.environment.value = envNow
                throw InvalidSettings("Your connections changed. Review the mode and try again.")
            }
            current.commitMode(request.profile, request.choice)
        }
    }
    fun applyMode(choice: ModeChoice) {
        if (applying) return
        try {
            val request = ModeRequest(cfg, p, choice, on)
            if (request.needsReview) confirmMode = request else commit(request)
        } catch (e: InvalidSettings) {
            draft = null
            app.error.value = e.message.orEmpty()
        }
    }
    fun choose(choice: ServerChoice, keep: Boolean) {
        val server = choice.server
        app.save(onSaved = {
            if (choice.connect) {
                navigate(Screen.Home)
                if (!app.serviceStarted) start()
            }
        }) { current ->
            if (app.currentProfile(current, app.network()) !== p || current.connections != cfg.connections)
                throw InvalidSettings("Connections changed. Choose the server again.")
            current.chooseServer(p.id, server.id, keep)
        }
    }
    fun swap(c: Doc, keep: Boolean) {
        val choice = ServerChoice(c, connect = false, keepPrevious = keep)
        if (cfg.needsSwitchReview(p, c) || keep && c.conflictsWithWireRoute(cfg.connection(p.internet))) serverChoice = choice
        else {
            switching = false
            choose(choice, keep)
        }
    }
    fun select(c: Doc, connect: Boolean) {
        val choice = ServerChoice(c, connect)
        val next = cfg.chooseServer(p.id, c.id, true).profiles.first { it.id == p.id }
        if (!connect || on || !p.untouched() || cfg.planWarning(next) != null) serverChoice = choice
        else choose(choice, true)
    }
    fun importFiles(forMode: Boolean) {
        val choice = draft ?: cfg.homeChoice(p)
        documents.import { uris ->
            app.importServers(uris, p.id) { added ->
                if (forMode) {
                    val file = added.singleOrNull()
                    draft = choice.copy(vpnId = file?.id.orEmpty())
                    navigate(Screen.Home)
                } else if (added.size > 1 || app.settings.value?.profile(env)?.awaitingMode() == true) navigate(Screen.Network)
                else if (!on) navigate(Screen.Home)
            }
        }
    }
    fun addTail(forMode: Boolean) {
        modeNetwork = forMode
        val n = cfg.connections.count { it.isTail } + 1
        editLink = doc("id" to newId(), "kind" to "tail", "name" to if (n == 1) "Tailscale" else "Tailscale $n",
            "host" to if (n == 1) "luna-net" else "luna-net-$n")
    }
    fun toggle(c: Doc, enable: Boolean, confirmed: Boolean = false) {
        if (!enable && !confirmed && cfg.disconnectWarning(p, c, on) != null) disable = c
        else app.save { current ->
            if (app.currentProfile(current, app.network()) !== p || current.connections != cfg.connections)
                throw InvalidSettings("Connections changed. Try again.")
            current.updateProfile(p.id) { profile -> profile.toggleLink(c.id, enable) }
        }
    }

    BackHandler(enabled = settings || navigation.canGoBack || (draft != null && tab == Screen.Home)) {
        when {
            settings -> settingsNavigation.back()
            tab == Screen.Tools && navigation.lookup != null -> navigation.lookup = null
            tab == Screen.Tools && navigation.databases != null -> navigation.databases = null
            tab == Screen.Home && draft != null -> draft = null
            else -> navigation.back(tab)
        }
    }
    NetFrame(tab, settings, ::navigate, snackbar, topBar = {
        val query = settingsNavigation.search
        if (query != null) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(end = 12.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                CompactAction("Close search", Icons.AutoMirrored.Outlined.ArrowBack) { settingsNavigation.search = null }
                SettingsSearchField(query) { settingsNavigation.search = it }
            }
        } else TopAppBar(expandedHeight = if (landscapeWindow()) 52.dp else TopAppBarDefaults.TopAppBarExpandedHeight, title = {
            Text(when {
                settings -> "Settings"
                tab == Screen.Home -> "Luna Net"
                else -> tab.label
            }, style = MaterialTheme.typography.titleLarge, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }, navigationIcon = {
            if (settings) CompactAction("Close settings", Icons.Outlined.Close, onClick = settingsNavigation::close)
        }, actions = {
            FirewallBadge(app) { navigation.firewallRequest = "" }
            if (!settings && tab != Screen.Activity) ProfileButton(cfg, p) { shortcut = Shortcut.PROFILES }
            if (settings || tab == Screen.Home) {
                CompactAction("Search Luna Net", Icons.Outlined.Search) { settingsNavigation.search = "" }
            }
            if (!settings) {
                CompactAction("Settings", Icons.Outlined.Settings, onClick = settingsNavigation::show)
            }
        })
    }) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize().imePadding()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (settings) {
                val features = if (settingsNavigation.search == null) emptyList() else remember(cfg, p, switchVpn) {
                    featureLinks(cfg, p, { editLink = it }, switchVpn)
                }
                SettingsScreen(app, cfg, p, settingsNavigation, features) { result ->
                    navigate(result.tab)
                    result.launch(navigation)
                }
            } else scrollPositions.SaveableStateProvider(tab.name) {
                when (tab) {
                    Screen.Home -> key(homeRequest) {
                        Dashboard(app, cfg, p, env, phase, links, draft, { draft = it?.takeUnless { pick -> pick == cfg.homeChoice(p) } },
                            { importFiles(true) }, { addTail(true) }, { editLink = it }, { shortcut = Shortcut.DEFAULTS },
                            navigation::openSession, { stop = true }, { applyMode(it) }, applying,
                            { navigate(Screen.Network) }, switchVpn)
                    }
                    Screen.Network -> Servers(app, cfg, p, phase, links, servers, { importFiles(false) }, { addTail(false) }, { editLink = it },
                        { c -> app.save { old ->
                            val saved = old.connection(c.id) ?: return@save old
                            old.replace("connections", saved.change("favorite" to !saved.optBoolean("favorite")))
                        } }, { c, connect -> select(c, connect) }, { c, enabled -> toggle(c, enabled) }, { shortcut = Shortcut.DEFAULTS }, { requestStart() },
                        { c -> editRule = RuleDraft(newRule().change("task" to "route", "route" to c.id)) },
                        switchVpn, { swap(it, keep = false) })
                    Screen.Rules -> Policies(app, cfg, p, navigation.rules.getOrPut(p.id) { RuleView() })
                    Screen.Tools -> NetworkTools(app, cfg, p, env, phase == Phase.ON, navigation) { navigate(Screen.Home) }
                    Screen.Activity -> key(alertVisit, activity) {
                        HistoryScreen(app.history, phase == Phase.ON || phase == Phase.STARTING, activity, { navigate(Screen.Home) }, p) {
                            editRule = it
                        }
                    }
                }
            }
        }
    }

    // Keep the active tab underneath the picker when the profile changes.
    when (shortcut) {
        Shortcut.PROFILES -> ProfileSwitcher(app, cfg, p) { shortcut = null }
        Shortcut.DEFAULTS -> key(p.id) { AccessSettings(app, cfg, p) { shortcut = null } }
        null -> Unit
    }
    confirmMode?.let { request ->
        ModeReview(request, { confirmMode = null }) { confirmMode = null; commit(request) }
    }
    warn?.let { detail ->
        DecisionDialog("Start with these limits?", detail, "Start anyway", { warn = null }) {
            warn = null
            start()
        }
    }
    if (stop && on) StopDialog(app, { stop = false }) {
        stop = false
        try {
            context.startService(Intent(service).setAction(NetService.STOP))
            navigate(Screen.Home)
        } catch (_: RuntimeException) {
            app.error.value = "Couldn’t stop Luna Net. Disconnect it in Android VPN settings."
        }
    }
    LaunchedEffect(phase) { if (!on) stop = false }
    disable?.let { c ->
        val detail = cfg.disconnectWarning(p, c, on) ?: "This turns off ${c.name} for this profile."
        val hop = cfg.isWireHop(c.id)
        val title = when {
            hop -> "Turn off standalone use of ${c.name}?"
            on -> "Disconnect ${c.name}?"
            else -> "Turn off ${c.name} on start?"
        }
        DecisionDialog(title, detail, if (on && !hop) "Disconnect" else "Turn off", { disable = null }) {
            disable = null
            toggle(c, false, confirmed = true)
        }
    }
    if (switching) VpnSwitchPicker(cfg, p, on, { switching = false }, ::swap)
    serverChoice?.let { choice -> SwitchServer(cfg, p, on, choice, { serverChoice = null }) { keep ->
        serverChoice = null
        switching = false
        choose(choice, keep)
    } }
    editLink?.let { c ->
        val added: ((String) -> Unit)? = if (!modeNetwork) null else { id ->
            val selected = draft ?: cfg.homeChoice(p)
            draft = selected.copy(tails = (selected.tails + id).distinct())
        }
        ConnectionEditor(app, cfg, p, c, links.status(c.id), { requestStart() }, added) {
            modeNetwork = false
            editLink = null
        }
    }
    editRule?.let { draft -> RuleEditor(app, cfg, p, draft.rule, sourceId = draft.sourceId) { editRule = null } }
    navigation.firewallRequest?.let { request ->
        key(request) { FirewallInbox(app, cfg, p, request) { navigation.firewallRequest = null } }
    }
}
