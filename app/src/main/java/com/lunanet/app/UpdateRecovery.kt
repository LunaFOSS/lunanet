package com.lunanet.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The operating system delivers this protected broadcast to the newly installed app.
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as NetApplication
        val pending = goAsync()
        app.updateRecovery.afterUpdate { pending?.finish() }
    }
}

private const val SESSION = "update-session"

// Separate from profiles and backups. Android kills the old process during an update,
// so record the running service in advance. Serialize changes even during a quick Stop.
internal class UpdateRecovery(private val app: NetApplication) {
    private val io = Dispatchers.IO.limitedParallelism(1)
    // A start or stop in this process takes precedence over the previous install.
    @Volatile private var serviceCommand = false

    private fun boot() = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun started() {
        serviceCommand = true
        app.worker.launch(io) {
            try {
                val boot = boot()
                if (boot < 0) return@launch app.vault.delete(SESSION)
                val session = doc("boot" to boot, "pid" to Process.myPid(), "since" to System.currentTimeMillis())
                app.vault.write(SESSION, session.toString())
            } catch (_: Exception) {
                // A failed write must never interrupt a running VPN or reuse an older session.
                app.vault.delete(SESSION)
            }
        }
    }

    fun stopped(): Job {
        serviceCommand = true
        return app.worker.launch(io) { app.vault.delete(SESSION) }
    }

    // Android's foreground-service task manager can stop the whole app without callbacks.
    // Before Android 14, user stops and app updates could share the same exit reason.
    private fun userStopped(session: Doc): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val manager = app.getSystemService(ActivityManager::class.java)
        val exit = manager.getHistoricalProcessExitReasons(app.packageName, session.getInt("pid"), 1)
            .firstOrNull() ?: return false
        return exit.timestamp >= session.getLong("since") && exit.reason in listOf(
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED)
    }

    private fun takeRunningSession(): Boolean = try {
        // Consume once, even when permission has since been withdrawn or startup fails.
        val saved = try { app.vault.read(SESSION) } finally { app.vault.delete(SESSION) }
        if (saved == null) false else {
            val session = Doc(saved)
            val boot = boot()
            boot >= 0 && session.getInt("boot") == boot && session.getInt("pid") > 0 &&
                session.getLong("since") > 0 && !userStopped(session)
        }
    } catch (_: Exception) {
        false
    }

    fun afterUpdate(finish: () -> Unit) = app.worker.launch(io) {
        try {
            if (serviceCommand || app.serviceStarted || !takeRunningSession()) return@launch
            withContext(Dispatchers.Main.immediate) {
                // Don't race a manual command or Android's Always-on startup.
                if (!serviceCommand && !app.serviceStarted) restartIfAllowed()
            }
        } finally {
            finish()
        }
    }

    private fun restartIfAllowed() {
        try {
            // prepare() can reclaim an authorized VPN slot. Leave another VPN alone.
            val cm = app.connectivity
            if (cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                return
            if (VpnService.prepare(app) != null) {
                app.reconnectFailed()
                return
            }
            app.startForegroundService(Intent(app, NetService::class.java))
        } catch (_: RuntimeException) {
            app.reconnectFailed()
        }
    }
}

@SuppressLint("MissingPermission")
internal fun NetApplication.reconnectFailed() {
    val message = "Luna Net couldn’t start. Open the app to reconnect."
    error.value = message
    try {
        if (connectionNotificationsEnabled()) getSystemService(NotificationManager::class.java)
            .notify(CONNECTION_NOTICE, connectionNotice(ongoing = false)
                .setContentTitle("Luna Net").setContentText(message).build())
    } catch (_: RuntimeException) {
        // Android may also have disabled the notification channel or permission.
    }
}
