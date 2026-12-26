package com.lunanet.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent

internal const val ALERT_CHANNEL = "activity_alerts"
private const val ALERT_NOTICE = 43
private const val ACTION = "com.lunanet.app.ALERT."
private val tokenPattern = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")

internal fun Intent.alertToken(): String? = action?.takeIf { it.startsWith(ACTION) }
    ?.removePrefix(ACTION)?.takeIf { it.matches(tokenPattern) }

// Each view owns one replaceable notification. No app, destination, query or
// event ID goes into an Intent. Resolve the random token after app unlock.
internal class AlertNotices(private val app: NetApplication) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val posted = mutableMapOf<String, String>()

    fun restore() {
        try {
            for (notice in manager.activeNotifications) {
                if (notice.id == ALERT_NOTICE && notice.tag != null)
                    posted[notice.tag] = notice.notification.extras.getString("alertToken").orEmpty()
            }
        } catch (_: RuntimeException) { /* Android notification service unavailable */ }
    }

    fun retain(records: List<AlertRecord>, views: List<SavedActivityView>) {
        if (posted.isEmpty()) return
        val enabled = views.filter { it.alert?.enabled == true }.mapTo(mutableSetOf()) { it.id }
        val tokens = records.mapTo(mutableSetOf()) { it.token }
        posted.entries.removeAll { (id, token) ->
            if (id in enabled && token in tokens) false
            else try {
                manager.cancel(id, ALERT_NOTICE)
                true
            } catch (_: RuntimeException) { false }
        }
    }

    @SuppressLint("MissingPermission")
    fun show(view: SavedActivityView, latest: AlertRecord, count: Int) {
        try {
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Activity alerts",
                NotificationManager.IMPORTANCE_DEFAULT))
            val intent = Intent(app, MainActivity::class.java).setAction(ACTION + latest.token)
            val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            val title = if (app.settings.value?.optBoolean("lock") == true) "Activity alert" else view.name
            val suffix = if (count == 1) "" else " · $count matches"
            val notice = Notification.Builder(app, ALERT_CHANNEL)
                .setContentTitle(title).setContentText(latest.kind.title + suffix)
                .setSmallIcon(R.drawable.mono).setContentIntent(open).setAutoCancel(true)
                .setWhen(latest.time).setShowWhen(true).setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setCategory(Notification.CATEGORY_EVENT)
                .addExtras(android.os.Bundle().apply { putString("alertToken", latest.token) }).build()
            manager.notify(view.id, ALERT_NOTICE, notice)
            posted[view.id] = latest.token
        } catch (_: RuntimeException) { /* The event remains available in Alert history. */ }
    }
}
