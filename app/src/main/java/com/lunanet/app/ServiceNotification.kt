package com.lunanet.app

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

internal const val CONNECTION_NOTICE = 42
private const val DISMISSED = "com.lunanet.app.NOTICE_DISMISSED"
private const val STOP = "com.lunanet.app.NOTICE_STOP"

private fun Context.openApp() = PendingIntent.getActivity(
    this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

internal fun Context.connectionNotice(ongoing: Boolean, screen: PendingIntent = openApp()) =
    Notification.Builder(this, CONNECTION_CHANNEL).setSmallIcon(R.drawable.mono)
        .setContentIntent(screen).setCategory(Notification.CATEGORY_SERVICE).setShowWhen(false)
        .setOngoing(ongoing).setAutoCancel(!ongoing).setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)

internal class ServiceNotification(private val app: NetApplication, private val stop: () -> Unit) : BroadcastReceiver() {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val screen by lazy { app.openApp() }
    private data class Actions(val dismiss: PendingIntent, val stop: Notification.Action)
    @Volatile private var actions: Actions? = null
    private val dismissed = AtomicBoolean()
    private data class Traffic(val down: Long, val up: Long, val downSpeed: Long, val upSpeed: Long)
    private data class Status(val title: String, val totals: Traffic?, val canStop: Boolean)
    private var shown: Status? = null
    private var nextSample = 0L

    // Only the current service can receive these actions. Neither can start a stopped VPN.
    private fun callback(action: String) = PendingIntent.getBroadcast(app, 0,
        Intent(action).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)

    fun listen() {
        if (actions != null) return
        try {
            val stopAction = Notification.Action.Builder(null, "Stop Luna Net", callback(STOP)).apply {
                if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
            }.build()
            val dismiss = callback(DISMISSED)
            val filter = IntentFilter(DISMISSED).apply { addAction(STOP) }
            ContextCompat.registerReceiver(app, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            actions = Actions(dismiss, stopAction)
        } catch (_: RuntimeException) {
            // The foreground notification can still show live stats without the optional actions.
        }
    }

    fun close() {
        if (actions == null) return
        actions = null
        try { app.unregisterReceiver(this) } catch (_: RuntimeException) {
            // A lost receiver must not interrupt VPN cleanup.
        }
    }

    private fun canStop() = app.settings.value?.optBoolean("lock") == false &&
        !app.alwaysOn.value && !app.lockdown.value && (app.phase.value == Phase.ON || app.phase.value == Phase.ERROR)

    override fun onReceive(context: Context, intent: Intent) {
        if (actions == null) return
        when (intent.action) {
            DISMISSED -> dismissed.set(true)
            STOP -> if (canStop() && !app.getSystemService(KeyguardManager::class.java).isDeviceLocked) stop()
        }
    }

    fun starting(): Notification {
        shown = null
        manager.createNotificationChannel(NotificationChannel(CONNECTION_CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW))
        return build(Status("Starting Luna Net…", null, false))
    }

    private fun build(status: Status): Notification {
        val builder = app.connectionNotice(ongoing = true, screen = screen).setContentTitle(status.title)
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        actions?.let {
            builder.setDeleteIntent(it.dismiss)
            if (status.canStop) builder.addAction(it.stop)
        }
        status.totals?.let { totals ->
            val down = "${trafficBytes(totals.downSpeed)}/s"
            val up = "${trafficBytes(totals.upSpeed)}/s"
            builder.setContentText("↓ $down    ↑ $up")
                .setStyle(Notification.BigTextStyle().bigText(
                    "↓ ${trafficBytes(totals.down)} downloaded · $down\n↑ ${trafficBytes(totals.up)} uploaded · $up"))
        }
        return builder.build()
    }

    // Piggyback on the service poll. A swipe invalidates the cache even when traffic is idle.
    @SuppressLint("MissingPermission")
    fun update(message: String, totals: TrafficTotals? = null) {
        if (app.phase.value != Phase.ON && app.phase.value != Phase.ERROR) return
        val title = if (app.captureFiles.live.value?.done == false) "Recording PCAP · $message" else message
        val canStop = actions != null && canStop()
        val now = SystemClock.elapsedRealtime()
        if (now < nextSample && shown?.title == title && shown?.canStop == canStop && !dismissed.get()) return
        try {
            if (!app.connectionNotificationsEnabled()) {
                shown = null
                return
            }
            val status = Status(title, totals?.let { Traffic(it.down, it.up, it.downSpeed, it.upSpeed) }, canStop)
            if (!dismissed.getAndSet(false) && shown == status &&
                (actions != null || manager.activeNotifications.any { it.id == CONNECTION_NOTICE })) return
            manager.notify(CONNECTION_NOTICE, build(status))
            shown = status
            nextSample = now + 1000
        } catch (_: RuntimeException) {
            // A notification failure must never change routing or interrupt a VPN.
            shown = null
        }
    }
}
