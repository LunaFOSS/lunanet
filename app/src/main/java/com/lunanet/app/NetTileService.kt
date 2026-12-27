package com.lunanet.app

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ToggleOn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private const val TITLE = "Luna Net"
private const val PROFILE = "profile"
private const val INSTALL = "Edit Quick Settings and add Luna Net."

// Android reports changes but has no public query for tile membership.
// Keep the last confirmation on this device, independent of VPN profiles.
internal class TileSetup(private val app: NetApplication) {
    enum class State { LOADING, AVAILABLE, REQUESTING, ADDED, MANUAL }
    val state = MutableStateFlow(State.LOADING)
    private val prefs by lazy { app.getSharedPreferences("quick-settings", Context.MODE_PRIVATE) }

    init {
        app.worker.launch {
            val saved = prefs.getBoolean("added", false)
            state.compareAndSet(State.LOADING, if (saved) State.ADDED else State.AVAILABLE)
        }
    }

    fun setAdded(added: Boolean) {
        val next = if (added) State.ADDED else State.AVAILABLE
        if (state.value == next) return
        state.value = next
        app.worker.launch { prefs.edit { putBoolean("added", added) } }
    }

    @RequiresApi(33)
    fun request(context: Context) {
        if (state.value != State.AVAILABLE && state.value != State.MANUAL) return
        state.value = State.REQUESTING
        try {
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context, NetTileService::class.java), TITLE,
                Icon.createWithResource(context, R.drawable.mono), context.mainExecutor,
            ) { result ->
                if (state.value != State.REQUESTING) return@requestAddTileService
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> setAdded(true)
                    else -> state.value = State.MANUAL
                }
            }
        } catch (_: RuntimeException) {
            state.value = State.MANUAL
        }
    }
}

@Composable
internal fun QuickSettingsTile(setup: TileSetup) {
    val context = LocalContext.current
    val state by setup.state.collectAsStateWithLifecycle()
    if (state == TileSetup.State.LOADING || state == TileSetup.State.ADDED) return
    val detail = if (Build.VERSION.SDK_INT < 33 || state == TileSetup.State.MANUAL) INSTALL
        else "Start or stop Luna Net."
    Line("Quick Settings tile", detail, Icons.Outlined.ToggleOn) {
        if (Build.VERSION.SDK_INT >= 33) {
            FilledTonalButton(
                onClick = { setup.request(context) },
                modifier = Modifier.semantics { contentDescription = "Add Luna Net to Quick Settings" },
                enabled = state != TileSetup.State.REQUESTING,
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) { Text("Add") }
        }
    }
}

// Never put the active profile, provider or tailnet on the lock screen.
internal fun Tile.showPhase(phase: Phase) {
    label = TITLE
    state = when (phase) {
        Phase.OFF -> Tile.STATE_INACTIVE
        Phase.ON, Phase.ERROR -> Tile.STATE_ACTIVE
        Phase.STARTING, Phase.STOPPING -> Tile.STATE_UNAVAILABLE
    }
    subtitle = when (phase) {
        Phase.OFF -> "Off"
        Phase.ON -> "On"
        Phase.STARTING -> "Starting…"
        Phase.STOPPING -> "Stopping…"
        // The service is still running and the user must be able to stop it.
        Phase.ERROR -> "On · Error"
    }
    contentDescription = "$TITLE, $subtitle"
    if (Build.VERSION.SDK_INT >= 30) stateDescription = subtitle
}

private fun Context.home() = Intent(this, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

// Re-evaluate automation at tap time and again when VPN consent returns.
private fun NetApplication.tileProfile(): String? {
    val cfg = settings.value ?: return null
    if (cfg.optBoolean("lock") || serviceStarted || importing.value || enrolling.value.isNotEmpty()) return null
    val profile = cfg.startProfile(network())
    return profile.id.takeUnless { profile.awaitingMode() || cfg.planWarning(profile) != null }
}

class NetTileService : TileService() {
    private val app get() = application as NetApplication
    private var listening: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        app.tileSetup.setAdded(true)
    }

    override fun onTileRemoved() {
        super.onTileRemoved()
        app.tileSetup.setAdded(false)
    }

    // Android rebinds this tile whenever it is visible. The VPN service owns
    // the phase, including starts, errors and revocations outside the tile.
    override fun onStartListening() {
        super.onStartListening()
        // A tile already present during an app update gets no new onTileAdded callback.
        if (qsTile != null) app.tileSetup.setAdded(true)
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main.immediate).launch {
            app.phase.collect { phase ->
                qsTile?.apply {
                    showPhase(phase)
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        listening?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val before = app.phase.value
        if (before == Phase.STARTING || before == Phase.STOPPING) return
        if (isLocked) unlockAndRun {
            // Never reverse the user's intent if the service changed while locked.
            if (before == app.phase.value) toggle()
        } else toggle()
    }

    private fun toggle() {
        if (app.settings.value?.optBoolean("lock") != false) return open(home())
        val service = Intent(this, NetService::class.java)
        if (app.serviceStarted) {
            if (app.alwaysOn.value || app.lockdown.value) return open(home())
            try {
                startService(service.setAction(NetService.STOP))
            } catch (_: RuntimeException) {
                open(home())
            }
            return
        }
        val profile = app.tileProfile() ?: return open(home())
        try {
            if (VpnService.prepare(this) == null) {
                startForegroundService(service)
                return
            }
        } catch (_: RuntimeException) {
            // Some systems require the start to come from a visible activity.
        }
        open(Intent(this, TileStartActivity::class.java).putExtra(PROFILE, profile))
    }

    private fun open(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Keep the tile's immutable pending intent separate from the notification.
        TileServiceCompat.startActivityAndCollapse(this,
            PendingIntentActivityWrapper(this, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT, false))
    }
}

// Only the tile can request a start. The exported launcher never accepts
// commands that would let another app start or stop the VPN.
class TileStartActivity : ComponentActivity() {
    private val app get() = application as NetApplication
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startAfterConsent() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            val request = VpnService.prepare(this)
            if (request == null) startAfterConsent() else consent.launch(request)
        } catch (_: RuntimeException) {
            startActivity(home())
            finish()
        }
    }

    private fun startAfterConsent() {
        val id = intent.getStringExtra(PROFILE)
        try {
            if (app.serviceStarted) return
            if (id != null && app.tileProfile() == id && VpnService.prepare(this) == null)
                startForegroundService(Intent(this, NetService::class.java))
            else startActivity(home())
        } catch (_: RuntimeException) {
            app.error.value = "Android couldn’t start Luna Net. Check VPN permissions."
            startActivity(home())
        } finally {
            finish()
        }
    }
}
