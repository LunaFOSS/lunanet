package com.lunanet.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Router
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun Context.localNetworkDenied() = Build.VERSION.SDK_INT >= 37 &&
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

// Other profiles can also use the Home shortcut for direct routes. Private
// addresses inside a VPN don't by themselves need this permission.
internal fun Doc.usesLocalNetwork(): Boolean {
    if (optBoolean("noDirect")) return false
    fun Doc.direct() = listOf("route", "dns", "fallback", "dnsFallback").any {
        val route = text(it)
        route == "direct" || route == "lan"
    }
    return direct() || rows("rules").any { it.optBoolean("enabled") && it.direct() }
}

// Keep prompt history on this installation, separate from profiles and backups.
private val Context.prompts get() = getSharedPreferences("permissions", Context.MODE_PRIVATE)
private fun Activity.promptDue(permission: String) = !prompts.getBoolean(permission, false) &&
    checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED &&
    !shouldShowRequestPermissionRationale(permission)

private fun Activity.takeFirstPrompt(permission: String): Boolean {
    if (prompts.getBoolean(permission, false)) return false
    // Respect a later revocation even if the permission was already granted on upgrade.
    val due = promptDue(permission)
    prompts.edit { putBoolean(permission, true) }
    return due
}

@Composable
internal fun localNetworkPromptDue(): Boolean {
    if (Build.VERSION.SDK_INT < 37) return false
    val activity = LocalActivity.current ?: return false
    var due by remember { mutableStateOf(false) }
    LifecycleResumeEffect(activity) {
        due = activity.promptDue(Manifest.permission.ACCESS_LOCAL_NETWORK)
        onPauseOrDispose {}
    }
    return due
}

@Composable
internal fun ConnectionPermissions(app: NetApplication, cfg: Doc) {
    if (Build.VERSION.SDK_INT < 33) return
    val activity = LocalActivity.current ?: return
    val phase by app.phase.collectAsStateWithLifecycle()
    val profile by app.appliedProfile.collectAsStateWithLifecycle()
    val firewall = phase == Phase.ON && profile?.let {
        !it.optBoolean("noDirect") && cfg.modeOf(it) == NetMode.FIREWALL
    } == true
    var requesting by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requesting = false
        app.changes.trySend(Unit)
    }
    // Wait for VPN consent and service startup. A mode preview must never prompt.
    // Only one Android permission dialog can be open at a time.
    LifecycleResumeEffect(firewall, requesting) {
        if (!requesting) {
            val permission = when {
                activity.takeFirstPrompt(Manifest.permission.POST_NOTIFICATIONS) -> Manifest.permission.POST_NOTIFICATIONS
                firewall && Build.VERSION.SDK_INT >= 37 && activity.takeFirstPrompt(Manifest.permission.ACCESS_LOCAL_NETWORK) ->
                    Manifest.permission.ACCESS_LOCAL_NETWORK
                else -> null
            }
            if (permission != null) {
                requesting = true
                launcher.launch(permission)
            }
        }
        onPauseOrDispose {}
    }
}

@Composable
internal fun LocalNetworkAccess(app: NetApplication, inSettings: Boolean = false) {
    if (Build.VERSION.SDK_INT < 37) return
    val activity = LocalActivity.current ?: return
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    val environment by app.environment.collectAsStateWithLifecycle()
    var revision by remember { mutableIntStateOf(0) }
    fun refresh() {
        revision++
        app.changes.trySend(Unit)
    }
    LifecycleResumeEffect(activity) {
        refresh()
        onPauseOrDispose {}
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    val denied = remember(revision, environment.optBoolean("localAccessDenied")) { activity.localNetworkDenied() }
    if (denied) {
        val prompt = !activity.prompts.getBoolean(permission, false) || activity.shouldShowRequestPermissionRationale(permission)
        Line("Allow local network access",
            if (prompt) "Nearby devices lets apps reach your router and home servers."
            else "Permissions → Nearby devices → Allow",
            Icons.Outlined.Router, {
                if (prompt) {
                    activity.prompts.edit { putBoolean(permission, true) }
                    launcher.launch(permission)
                } else {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        ("package:" + activity.packageName).toUri()))
                }
            })
    } else if (inSettings) {
        Line("Local network access", "Allowed · Nearby devices", Icons.Outlined.Router)
    }
}
