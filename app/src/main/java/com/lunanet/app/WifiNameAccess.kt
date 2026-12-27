package com.lunanet.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner

private data class WifiPermissions(val missing: WifiAccess?, val background: Boolean)

@Composable
private fun wifiPermissions(app: NetApplication, enabled: Boolean): WifiPermissions {
    fun read() = WifiPermissions(app.wifiNameAccess(true),
        app.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)
    var permissions by remember(app, enabled) { mutableStateOf(read()) }
    // A dialog can stay resumed while Android's permission screen covers the activity.
    val owner = LocalActivity.current as? LifecycleOwner ?: LocalLifecycleOwner.current
    LifecycleResumeEffect(app, enabled, lifecycleOwner = owner) {
        permissions = read()
        onPauseOrDispose {}
    }
    return permissions
}

// Keep the shortcut visible even when the editor can see the name but
// switching to another app could hide it from the VPN.
@Composable
internal fun WifiNameAccess(app: NetApplication, cfg: Doc, env: Doc? = null) {
    val enabled = cfg.optBoolean("readWifi")
    val permissions = wifiPermissions(app, enabled)
    var open by rememberMenuState(false)
    val hint = when {
        !enabled -> "Turn on to match network names."
        permissions.missing != null -> permissions.missing.hint
        !permissions.background -> "Android can hide the name while you use other apps."
        env?.text("network") == "wifi" && env.text("ssid").isBlank() -> "Android hasn’t provided a name."
        else -> null
    }
    if (hint != null) Line("Wi-Fi name access", hint, Icons.Outlined.Settings, { open = true })
    if (open) PermissionsSheet(app, cfg) { open = false }
}

private fun Context.backgroundLocationLabel(): String {
    val label = if (Build.VERSION.SDK_INT >= 30) packageManager.backgroundPermissionOptionLabel else null
    return label?.takeIf { it.isNotBlank() }?.toString() ?: "Allow all the time"
}

@Composable
internal fun WifiPermissionSettings(app: NetApplication, enabled: Boolean, setEnabled: (Boolean) -> Unit) {
    val context = LocalContext.current
    val permissions = wifiPermissions(app, enabled)
    var denied by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestMultiplePermissions() }) { grants ->
        denied = grants[Manifest.permission.ACCESS_FINE_LOCATION] != true
        if (!denied) setEnabled(true)
    }
    Toggle("Wi-Fi name access", "Android requires precise location to read Wi-Fi names. Luna doesn’t request your coordinates.", enabled) {
        if (it && permissions.missing == WifiAccess.PERMISSION)
            request.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        else setEnabled(it)
    }
    if (permissions.missing == WifiAccess.PERMISSION && (enabled || denied)) {
        val steps = if (Build.VERSION.SDK_INT >= 31) "Permissions → Location → Use precise location" else "Permissions → Location"
        Line("Allow precise location", steps, Icons.Outlined.Settings, { context.openAppSettings() })
    }
    if (!enabled || permissions.missing == WifiAccess.PERMISSION) return
    if (permissions.missing == WifiAccess.LOCATION) {
        Line("Turn on Android Location", "Wi-Fi names are hidden while it’s off.", Icons.Outlined.Settings, {
            app.openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        })
    }
    val detail = if (permissions.background) "Allowed · Rules, profiles and saved devices can match Wi-Fi names while you use other apps."
        else "To match names while using other apps, choose Permissions → Location → ${context.backgroundLocationLabel()}."
    Line("Wi-Fi names in the background", detail, Icons.Outlined.Wifi, { context.openAppSettings() })
}
