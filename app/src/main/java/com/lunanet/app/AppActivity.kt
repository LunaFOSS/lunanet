package com.lunanet.app

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.os.Process
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.system.OsConstants
import java.net.InetSocketAddress
import org.json.JSONArray

internal val NetApplication.usage get() = getSystemService(AppOpsManager::class.java)
    .checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName) == AppOpsManager.MODE_ALLOWED

internal fun NetApplication.screenOn(): Boolean? = try {
    getSystemService(PowerManager::class.java)?.isInteractive
} catch (_: RuntimeException) { null }

internal class DeviceReadings(private val app: NetApplication) {
    private var expires = 0L
    private var power = Doc()

    // Battery properties can require two binder calls. Share one sample during
    // bursts of connections. Screen and lock are independent and read each time.
    @Synchronized private fun battery(): Doc {
        val now = SystemClock.elapsedRealtime()
        if (now < expires) return power
        val manager = app.getSystemService(BatteryManager::class.java)
        fun read(key: Int) = try { manager?.getIntProperty(key) } catch (_: RuntimeException) { null }
        val charging = when (read(BatteryManager.BATTERY_PROPERTY_STATUS)) {
            BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> null
        }
        power = doc("charging" to charging,
            "battery" to read(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 })
        expires = now + 1_000
        return power
    }

    fun sample(): Doc {
        val locked = try { app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked }
        catch (_: RuntimeException) { null }
        return battery().change("screenOn" to app.screenOn(), "locked" to locked)
    }
}

internal fun NetApplication.owner(flow: Doc): Doc {
    // The DNS proxy samples each question separately on a reused socket.
    val state = if (flow.optInt("port") == 53) Doc() else deviceReadings.sample()
    val protocol = if (flow.text("proto") == "tcp") OsConstants.IPPROTO_TCP else OsConstants.IPPROTO_UDP
    val uid = connectivity.getConnectionOwnerUid(protocol,
        InetSocketAddress(flow.text("src"), flow.getInt("sport")), InetSocketAddress(flow.text("dst"), flow.getInt("port")))
    if (uid < 0) return state
    val owner = packageManager.getPackagesForUid(uid)?.singleOrNull().orEmpty()
    val bg = try {
        if (owner.isNotEmpty() && settings.value?.optBoolean("importance") == true && appActivity.available())
            appActivity.background(owner) else null
    } catch (_: SecurityException) {
        appActivity.reset()
        null
    }
    return state.change("app" to owner, "uid" to uid, "background" to bg)
}

internal fun Doc.withTriggerReadings(app: NetApplication, cfg: Doc?): Doc {
    if (cfg == null || !cfg.optBoolean("automatic") || cfg.manualProfile != null) return this
    val actions = cfg.rows(AUTOMATIONS).filter { it.optBoolean("enabled") }
    var env = this
    if (actions.any { it.has("charging") || it.has("screenOn") || it.has("locked") }) {
        val sample = app.deviceReadings.sample()
        for (key in listOf("screenOn", "locked", "charging")) if (actions.any { it.has(key) })
            env = env.change(key to sample.opt(key))
    }
    if (!cfg.optBoolean("importance")) return env
    val apps = (cfg.profiles + actions).map { it.text("foreground") }.filter(String::isNotBlank).distinct()
    if (apps.isEmpty()) return env
    return try {
        if (!app.appActivity.available()) return env
        val readings = apps.associateWith { app.appActivity.background(it) }
        env.change("foreground" to JSONArray(apps.filter { readings[it] == false }),
            "backgroundApps" to JSONArray(apps.filter { readings[it] == true }))
    } catch (_: SecurityException) {
        app.appActivity.reset()
        env
    }
}

private const val USAGE_LOOKBACK_MS = 3_600_000L

// Native owner callbacks can arrive concurrently with automatic profile checks.
internal class AppActivity(private val app: NetApplication) {
    private var sampled = 0L
    private val phases = mutableMapOf<String, Boolean>()

    fun available() = app.usage.also { if (!it) reset() }

    @Synchronized fun reset() {
        sampled = 0L
        phases.clear()
    }

    @Synchronized fun background(packageName: String): Boolean? {
        val now = System.currentTimeMillis()
        // A gap outside our query window can hide a pause or resume.
        if (sampled > now || now - sampled > USAGE_LOOKBACK_MS) reset()
        if (sampled == 0L || now - sampled >= 2000) {
            val events = app.getSystemService(UsageStatsManager::class.java)
                .queryEvents(maxOf(sampled, now - USAGE_LOOKBACK_MS), now) ?: run {
                    reset()
                    return null
                }
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> phases[event.packageName] = false
                    UsageEvents.Event.ACTIVITY_PAUSED -> phases[event.packageName] = true
                }
            }
            sampled = now
        }
        return phases[packageName]
    }
}
