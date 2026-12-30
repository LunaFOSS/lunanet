package com.lunanet.app

import android.Manifest
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun CellularPermissionSettings(app: NetApplication, cfg: Doc) {
    val context = LocalContext.current
    val owner = LocalActivity.current as? LifecycleOwner ?: LocalLifecycleOwner.current
    fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(app, lifecycleOwner = owner) {
        revision++
        onPauseOrDispose {}
    }
    val cells = cfg.optBoolean("readCells")
    val sims = cfg.optBoolean("readSims")
    val precise = remember(revision) { granted(Manifest.permission.ACCESS_FINE_LOCATION) }
    val phone = remember(revision) { granted(Manifest.permission.READ_PHONE_STATE) }
    val access = remember(revision, cells, sims) { app.cellularAccess(cfg) }
    var locationDenied by remember { mutableStateOf(false) }
    var phoneDenied by remember { mutableStateOf(false) }
    fun save(key: String, value: Boolean) = app.save { it.change(key to value) }
    val locationRequest = rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestMultiplePermissions() }) {
        revision++
        locationDenied = it[Manifest.permission.ACCESS_FINE_LOCATION] != true
        if (!locationDenied) save("readCells", true)
    }
    val phoneRequest = rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestPermission() }) {
        revision++
        phoneDenied = !it
        if (it) save("readSims", true)
    }

    Toggle("Cell details", "Show serving and nearby cells in the Cellular analyzer. Android requires precise location while using Luna.", cells) {
        if (it && !precise) locationRequest.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        else save("readCells", it)
    }
    if (!precise && (cells || locationDenied))
        Line("Allow precise location", "Permissions → Location", Icons.Outlined.Settings, { context.openAppSettings() })
    else if (cells && !access.cells)
        Line("Turn on Android Location", "Required to see cells.", Icons.Outlined.Settings,
            { app.openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS) })

    Toggle("SIM details", "Compare active SIMs and see their data networks in the Cellular analyzer. Android requires Phone access.", sims) {
        if (it && !phone) phoneRequest.launch(Manifest.permission.READ_PHONE_STATE)
        else save("readSims", it)
    }
    if (!phone && (sims || phoneDenied))
        Line("Allow Phone access", "Permissions → Phone", Icons.Outlined.Settings, { context.openAppSettings() })
}
