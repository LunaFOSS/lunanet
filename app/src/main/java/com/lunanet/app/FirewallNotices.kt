package com.lunanet.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

internal const val FIREWALL_CHANNEL = "firewall_requests"
private const val FIREWALL_NOTICE = 44
private const val REVIEW = "com.lunanet.app.FIREWALL."
private val token = Regex("[0-9a-f]{32}")

internal fun Intent.firewallToken() = action?.takeIf { it.startsWith(REVIEW) }
    ?.removePrefix(REVIEW)?.takeIf { it.matches(token) }

internal class FirewallReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action.orEmpty()
        val choice = action.substringBefore('.')
        if (choice != "allow" && choice != "block") return
        val id = action.substringAfter('.').takeIf { it.matches(token) } ?: return
        val app = context.applicationContext as NetApplication
        val pending = goAsync()
        app.firewall.quickReply(id, choice).invokeOnCompletion { pending.finish() }
    }
}

// Show the oldest pending request and a count. A burst of lookups shares one
// notification slot. Each action stays bound to the exact request on screen.
internal class FirewallNotices(private val app: NetApplication) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var posted = ""
    private var lastId = ""

    fun clear() {
        try {
            manager.cancel(FIREWALL_NOTICE)
        } catch (_: RuntimeException) { /* Android also expires each notification. */ }
        posted = ""
        lastId = ""
    }

    @SuppressLint("MissingPermission")
    fun update(requests: List<Doc>) {
        val first = requests.minByOrNull { it.optLong("expires") }
        if (first == null) {
            if (posted.isNotEmpty()) clear()
            return
        }
        val locked = app.settings.value?.optBoolean("lock") != false
        val id = first.id
        val key = "$id/$locked/${requests.size}"
        if (key == posted) return
        val remaining = first.optLong("expires") - System.currentTimeMillis()
        if (remaining <= 0) return
        try {
            if (!app.notificationsAllowed()) return
            manager.createNotificationChannel(NotificationChannel(FIREWALL_CHANNEL, "Firewall requests",
                NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java)
                .setAction(REVIEW + id), PendingIntent.FLAG_IMMUTABLE)
            val title = if (locked) "Firewall request" else {
                val pkg = first.text("app")
                val label = if (pkg == "?") "Unknown app" else runCatching {
                    app.packageManager.getApplicationInfo(pkg, 0).loadLabel(app.packageManager).toString()
                }.getOrDefault(pkg)
                "$label wants to connect"
            }
            val count = if (requests.size > 1) "${requests.size} waiting" else ""
            val detail = if (locked) joinFields("Unlock Luna Net to review", count) else
                joinFields(first.firewallTarget(), first.firewallService(), first.firewallRoute(app.settings.value), count)
            val builder = Notification.Builder(app, FIREWALL_CHANNEL)
                .setSmallIcon(R.drawable.mono).setContentTitle(title).setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText(detail)).setContentIntent(open)
                .setTimeoutAfter(remaining).setLocalOnly(true).setOnlyAlertOnce(lastId == id)
                .setVisibility(Notification.VISIBILITY_SECRET).setCategory(Notification.CATEGORY_EVENT)
                .setWhen(first.optLong("expires")).setUsesChronometer(true).setChronometerCountDown(true)
            if (!locked) {
                builder.addAction(reply(id, "allow", "Allow once"))
                builder.addAction(reply(id, "block", "Block once"))
            }
            manager.notify(FIREWALL_NOTICE, builder.build())
            lastId = id
            posted = key
        } catch (_: RuntimeException) { /* The in-app inbox remains available. */ }
    }

    private fun reply(id: String, action: String, title: String): Notification.Action {
        val intent = Intent(app, FirewallReplyReceiver::class.java).setAction("$action.$id")
        val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Action.Builder(null, title, pending)
        if (Build.VERSION.SDK_INT >= 31) builder.setAuthenticationRequired(true)
        return builder.build()
    }
}
