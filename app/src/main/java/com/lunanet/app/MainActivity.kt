package com.lunanet.app

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retainManagedRetainedValuesStore
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalScreenshotPolicy = compositionLocalOf { SecureFlagPolicy.Inherit }

class MainActivity : ComponentActivity() {
    private val app get() = application as NetApplication
    private val navigation by viewModels<NetNavigation>()
    private var away = true
    private var unlocked by mutableStateOf(false)
    private val documents = Documents(this, { navigation.transfer?.document ?: navigation.captures?.document }) {
        app.settings.value?.optBoolean("lock") == true && (away || !unlocked)
    }
    private val unlock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        app.lockGrace.clear()
        away = false
        unlocked = it.resultCode == RESULT_OK
        if (unlocked) documents.resume()
    }

    @Suppress("DEPRECATION")
    private fun authenticate() {
        getSystemService(KeyguardManager::class.java).createConfirmDeviceCredentialIntent("Luna Net", null)
            ?.let { unlock.launch(it) }
    }

    private fun leaving() {
        if (away) return
        away = true
        val cfg = app.settings.value
        if (unlocked && cfg?.optBoolean("lock") == true && cfg.lockTimeoutSeconds > 0) app.lockGrace.leave()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android can send this when focus moves to another visible pane.
        if (!isInMultiWindowMode) leaving()
    }

    override fun onStop() {
        super.onStop()
        leaving()
        // Tearing down the composition during the grace period loses open
        // editors and dialogs. Returning checks elapsed time before onStart.
        if ((app.settings.value?.lockTimeoutSeconds ?: 0) == 0) unlocked = false
    }

    private fun returning() {
        if (!away) return
        away = false
        val cfg = app.settings.value
        unlocked = app.lockGrace.resume(if (cfg?.optBoolean("lock") == true) cfg.lockTimeoutSeconds else 0)
    }

    override fun onStart() {
        // Check before Compose and pending document results become active again.
        returning()
        super.onStart()
    }

    override fun onResume() {
        // A leave hint can be followed by a resume without a full stop.
        returning()
        super.onResume()
        if (unlocked) documents.resume()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        navigation.handle(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) navigation.handle(intent)
        enableEdgeToEdge()
        setContent {
            val settingsNavigation = rememberSettingsNavigation(navigation)
            val unlockedView = retainManagedRetainedValuesStore()
            val state by app.settings.collectAsStateWithLifecycle()
            val cfg = state
            val blockScreenshots = cfg?.optBoolean("blockScreenshots") == true
            LunaTheme(cfg.appearancePreferences()) {
                val light = !MaterialTheme.colorScheme.background.usesLightInk()
                SideEffect {
                    if (cfg != null && !cfg.optBoolean("lock")) {
                        unlocked = false
                        app.lockGrace.clear()
                    }
                    if ((window.attributes.flags and FLAG_SECURE != 0) != blockScreenshots) {
                        window.setFlags(if (blockScreenshots) FLAG_SECURE else 0, FLAG_SECURE)
                    }
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightNavigationBars = light
                        isAppearanceLightStatusBars = light
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    if (cfg == null || cfg.optBoolean("lock") && !unlocked) {
                        Column(
                            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (cfg == null) {
                                val error by app.error.collectAsStateWithLifecycle()
                                if (error.isEmpty()) CircularProgressIndicator()
                                else Text("Couldn’t open your saved settings. Unlock your phone and reopen Luna Net.",
                                    textAlign = TextAlign.Center)
                            } else {
                                Text("Luna Net is locked", Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                                Button(onClick = ::authenticate) { Text("Unlock") }
                            }
                        }
                    } else CompositionLocalProvider(
                        LocalDocuments provides documents,
                        LocalScreenshotPolicy provides if (blockScreenshots) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff
                    ) {
                        ConnectionPermissions(app, cfg)
                        unlockedView.Visit {
                            NetScreen(app, cfg, navigation, settingsNavigation)
                        }
                    }
                }
            }
        }
    }
}
