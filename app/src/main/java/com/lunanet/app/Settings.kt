package com.lunanet.app

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.net.toUri
import androidx.compose.ui.platform.LocalFocusManager

// Only the return destination goes in saved state. Transfers stay in task memory
// while a file picker is in front or the user needs to unlock Luna Net.
internal class SettingsNavigation(
    menu: MenuState<Boolean>, notification: MutableState<Boolean>, editor: MenuState<TransferVisit?>,
    query: MenuState<String?>,
) {
    var search by query
    var transfer by editor
    private var open by menu
    private var awaitingReturn by notification
    private var ignoreBackUntil = 0L
    val visible get() = open || search != null

    fun show() { open = true }
    fun close() {
        search = null
        transfer = null
        open = false
        awaitingReturn = false
        ignoreBackUntil = 0L
    }

    fun openingNotifications() {
        awaitingReturn = true
        ignoreBackUntil = SystemClock.uptimeMillis() + ViewConfiguration.getDoubleTapTimeout()
    }

    fun resumed() {
        if (!awaitingReturn) return
        awaitingReturn = false
        // A second Back from the system window can arrive as Luna regains focus.
        ignoreBackUntil = SystemClock.uptimeMillis() + ViewConfiguration.getDoubleTapTimeout()
    }

    fun back() {
        when {
            SystemClock.uptimeMillis() < ignoreBackUntil -> ignoreBackUntil = 0L
            search != null -> search = null
            else -> close()
        }
    }
}

@Composable
internal fun rememberSettingsNavigation(task: NetNavigation): SettingsNavigation {
    val notification = rememberSaveable { mutableStateOf(false) }
    val menu = rememberMenuState(false, initial = notification.value || task.transfer != null)
    val editor = rememberMenuState<TransferVisit?>(null, initial = task.transfer)
    val query = rememberMenuState<String?>(null)
    val navigation = remember(menu, notification, editor, query) { SettingsNavigation(menu, notification, editor, query) }
    val transfer = navigation.transfer
    SideEffect { task.transfer = transfer }
    LifecycleResumeEffect(navigation) {
        navigation.resumed()
        onPauseOrDispose {}
    }
    return navigation
}

@Composable
internal fun SettingsScreen(
    app: NetApplication, cfg: Doc, p: Doc, navigation: SettingsNavigation,
    features: List<FeatureLink>, launch: (FeatureLink) -> Unit,
) {
    val history by app.history.state.collectAsStateWithLifecycle()
    var page by rememberMenuState<SettingsPage?>(null)
    val focus = LocalFocusManager.current
    var target by retain { mutableStateOf<String?>(null) }
    fun open(destination: SettingsPage, label: String? = null) {
        focus.clearFocus()
        target = label
        if (destination == SettingsPage.TRANSFER) navigation.transfer = TransferVisit()
        else page = destination
    }
    @Composable fun link(destination: SettingsPage, detail: String = "") {
        Line(destination.title, detail, destination.icon, { open(destination) })
    }
    val search = navigation.search
    if (search != null) {
        val tile by app.tileSetup.state.collectAsStateWithLifecycle()
        SettingsResults(search, features, history, cfg.text("theme") == "CUSTOM", ::open,
            launch = { focus.clearFocus(); launch(it) },
            notification = { ConnectionNotification(app, navigation::openingNotifications) },
            tile = if (tile == TileSetup.State.ADDED || tile == TileSetup.State.LOADING) null
                else ({ QuickSettingsTile(app.tileSetup) }))
    } else Page {
        PageColumns(first = {
            Section("Connections")
            Panel {
                link(SettingsPage.PROFILES, p.name + when {
                    cfg.manualProfile != null -> " · Automation paused"
                    cfg.optBoolean("automatic") -> " · Automatic"
                    else -> ""
                })
                link(SettingsPage.TRUST, "Recognize home or work Wi-Fi")
                link(SettingsPage.PROTECTION, "Always-on VPN and kill switch")
            }
        }, second = {
            Section("Privacy")
            Panel {
                link(SettingsPage.HISTORY, when {
                    history.unsupportedVersion -> "Unsupported history format"
                    history.error != null -> "Check activity storage"
                    else -> history.options.savingSummary()
                })
                link(SettingsPage.PERMISSIONS, "Screenshots and device access")
            }
            Section("Backups")
            Panel {
                link(SettingsPage.SNAPSHOTS, "Compare and restore snapshots")
                link(SettingsPage.TRANSFER, "Encrypted settings files")
            }
        }, belowFirst = {
            Section("App")
            Panel {
                link(SettingsPage.APPEARANCE, "Theme, colors and interface size")
                ConnectionNotification(app, navigation::openingNotifications)
                QuickSettingsTile(app.tileSetup)
                link(SettingsPage.ABOUT)
            }
        })
    }
    val close = { page = null }
    SettingsDestination(target) {
        navigation.transfer?.let { visit -> TransferSheet(app, cfg, visit) { navigation.transfer = null } }
        when (val destination = page) {
            null, SettingsPage.TRANSFER -> Unit
            SettingsPage.TRUST -> TrustedNetworksSheet(app, cfg, close)
            SettingsPage.PROFILES -> Sheet(destination.title, close) { Profiles(app, cfg, p) }
            SettingsPage.AUTOMATIONS -> AutomationSheet(app, cfg, p, close)
            SettingsPage.AUTOMATION_HISTORY -> AutomationHistory(app, close)
            SettingsPage.GLOBAL -> key(p.id) { GlobalProtections(app, cfg, p, close = close) }
            SettingsPage.HISTORY -> Sheet(destination.title, close) { HistorySettings(app.history) }
            SettingsPage.PERMISSIONS -> PermissionsSheet(app, cfg, close)
            SettingsPage.PROTECTION -> Sheet(destination.title, close) { ProtectionSettings(app, cfg, p) }
            SettingsPage.APPEARANCE -> AppearanceSheet(app, cfg, close)
            SettingsPage.SNAPSHOTS -> ConfigurationHistory(app, cfg, close)
            SettingsPage.ABOUT -> AboutSheet(close)
        }
    }
}

internal data class AndroidVpnProtection(val verified: Boolean, val alwaysOn: Boolean, val lockdown: Boolean) {
    fun status(value: Boolean) = if (!verified) "Unknown" else if (value) "On" else "Off"
}

@Composable
internal fun androidVpnProtection(app: NetApplication, phase: Phase): AndroidVpnProtection {
    val known by app.systemPolicyKnown.collectAsStateWithLifecycle()
    val alwaysOn by app.alwaysOn.collectAsStateWithLifecycle()
    val lockdown by app.lockdown.collectAsStateWithLifecycle()
    LifecycleResumeEffect(app) {
        app.systemPolicyKnown.value = false
        app.changes.trySend(Unit)
        onPauseOrDispose {}
    }
    val verified = known && (phase == Phase.ON || phase == Phase.ERROR)
    return AndroidVpnProtection(verified, alwaysOn, lockdown)
}

@Composable
private fun ProtectionSettings(app: NetApplication, cfg: Doc, p: Doc) {
    val phase by app.phase.collectAsStateWithLifecycle()
    val applied by app.appliedProfile.collectAsStateWithLifecycle()
    val protections by app.appliedProtections.collectAsStateWithLifecycle()
    val trusted by app.appliedTrustedNetworks.collectAsStateWithLifecycle()
    val policy = androidVpnProtection(app, phase)
    val (verified, alwaysOn, lockdown) = policy
    var audit by rememberMenuState(false, p.id)
    Section("Android")
    Panel {
        Line("Always-on VPN", "Restarts Luna Net automatically.") { Text(policy.status(alwaysOn)) }
        HorizontalDivider()
        Line("Block connections without VPN", when {
            !verified -> "When on, Android blocks apps while Luna Net is off."
            lockdown -> "Keeps apps offline while Luna Net is off."
            else -> "Apps can go online while Luna Net is off."
        }) {
            Text(policy.status(lockdown))
        }
    }
    if (!verified) Caption(when (phase) {
        Phase.OFF, Phase.STARTING, Phase.STOPPING -> "Luna Net can only check these settings while its VPN service is running."
        Phase.ON, Phase.ERROR -> "Android hasn’t reported these settings yet."
    })
    MainButton("Open Android VPN settings") { app.openSettings(Settings.ACTION_VPN_SETTINGS) }
    Section("Luna Net")
    Panel {
        GlobalProtectionLink(app, cfg, p)
        HorizontalDivider()
        Line("Protection audit", "Traffic outside the VPN, DNS and backups", Icons.Outlined.Security, { audit = true })
    }
    if (audit) ProtectionAudit(app, cfg, p, policy) { audit = false }

    val progress = when (phase) {
        Phase.OFF -> return
        Phase.STARTING -> "Starting Luna Net…"
        Phase.STOPPING -> "Stopping Luna Net…"
        Phase.ERROR -> "Connection error. Retrying…"
        Phase.ON -> "Applying changes…"
    }
    val profile = applied?.takeIf {
        phase == Phase.ON && it in cfg.profiles && protections === cfg.optJSONArray("protections") &&
            trusted === cfg.optJSONArray(TRUSTED)
    }?.let { app.liveProfile(cfg, it) }
    if (profile == null) {
        Caption(progress)
    } else {
        Panel {
            Line("Default connection", cfg.defaultDescription(profile, includeFailure = false))
            if (profile.internet != "block") Line("If it fails", cfg.defaultFailure(profile))
        }
        Caption(when {
            profile.optBoolean("noDirect") -> "This profile blocks direct and local access."
            cfg.rows("protections").any { it.optBoolean("enabled") } ->
                "Global protections can block these routes. Check Protection audit for details."
            else -> "Direct routes still use regular internet, even when Android requires Luna Net."
        })
    }
}

internal const val CONNECTION_CHANNEL = "connection"

internal fun Context.notificationsAllowed() =
    (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
        getSystemService(NotificationManager::class.java).areNotificationsEnabled()

internal fun Context.connectionNotificationsEnabled(): Boolean = notificationsAllowed() &&
    getSystemService(NotificationManager::class.java).getNotificationChannel(CONNECTION_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

@Composable
private fun ConnectionNotification(app: NetApplication, openingNotifications: () -> Unit) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.connectionNotificationsEnabled()) }
    LifecycleResumeEffect(Unit) {
        allowed = context.connectionNotificationsEnabled()
        app.changes.trySend(Unit)
        onPauseOrDispose {}
    }
    Line("Connection notification",
        if (allowed) "On" else "Off in Android settings",
        Icons.Outlined.Notifications, {
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CONNECTION_CHANNEL)
            val settings = if (context.notificationsAllowed() && channel != null)
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, CONNECTION_CHANNEL)
            else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            try {
                context.startActivity(settings.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ("package:" + context.packageName).toUri()))
            }
            openingNotifications()
        })
}

internal fun NetApplication.openSettings(action: String) {
    try { startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    catch (_: Exception) { error.value = "Open Android settings on your phone." }
}

@Composable
internal fun PermissionsSheet(app: NetApplication, cfg: Doc, close: () -> Unit) {
    Sheet("Permissions and app lock", close) {
        Permissions(app, cfg) { key, value -> app.save { it.change(key to value) } }
    }
}

@Composable
private fun Permissions(app: NetApplication, cfg: Doc, save: (String, Any) -> Unit) {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        revision++
        onPauseOrDispose {}
    }
    val usage = remember(revision) { app.usage }
    Section("Protect this app")
    Panel {
        if (context.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            val locked = cfg.optBoolean("lock")
            Toggle("Require screen lock", "Use your phone’s screen lock to open Luna Net.", locked) { save("lock", it) }
            AppLockTimeout(cfg.lockTimeoutSeconds, locked) { save("lockTimeoutSeconds", it) }
            HorizontalDivider()
        } else Caption("Set a phone screen lock to use app lock.")
        Toggle("Block screenshots", "Hides Luna Net in recordings and recent apps.", cfg.optBoolean("blockScreenshots")) {
            save("blockScreenshots", it)
        }
    }
    Section("Optional access")
    Panel {
        if (Build.VERSION.SDK_INT >= 37) LocalNetworkAccess(app, inSettings = true)
        WifiPermissionSettings(app, cfg.optBoolean("readWifi")) { save("readWifi", it) }
        Toggle("App state access", "Uses Android usage access for background rules and logs.", cfg.optBoolean("importance")) {
            save("importance", it)
            if (it && !usage) app.openSettings(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        }
        if (cfg.optBoolean("importance") && !usage) Line("Allow usage access", onClick = {
            app.openSettings(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        })
    }
    TextButton(onClick = { context.openAppSettings() }) { Text("Open Android app settings") }
}

internal fun Context.openAppSettings() {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ("package:" + packageName).toUri()))
}
