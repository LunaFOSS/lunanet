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

// Multiple rules can need the same observation for different lengths of time.
internal fun Doc.observedApps(): Map<String, Long> = buildMap {
    for (rule in rows("rules")) {
        val pkg = rule.text("observedApp")
        if (!rule.optBoolean("enabled") || pkg.isEmpty()) continue
        val until = rule.optLong("expires").takeUnless { it == 0L } ?: Long.MAX_VALUE
        put(pkg, maxOf(get(pkg) ?: 0L, until))
    }
}

internal class DeviceReadings(private val app: NetApplication) {
    private var expires = 0L
    private var power = Doc()
    @Volatile var observedApps: Map<String, Long> = emptyMap()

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

    fun sample(apps: Map<String, Long> = observedApps, owner: String = ""): Doc {
        val locked = try { app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked }
        catch (_: RuntimeException) { null }
        val state = battery().change("screenOn" to app.screenOn(), "locked" to locked)
        if (owner.isNotEmpty() || apps.isNotEmpty()) app.appActivity.addReadings(state, owner, apps)
        return state
    }
}

internal fun NetApplication.owner(flow: Doc): Doc {
    val protocol = if (flow.text("proto") == "tcp") OsConstants.IPPROTO_TCP else OsConstants.IPPROTO_UDP
    val uid = connectivity.getConnectionOwnerUid(protocol,
        InetSocketAddress(flow.text("src"), flow.getInt("sport")), InetSocketAddress(flow.text("dst"), flow.getInt("port")))
    val owner = if (uid < 0) "" else packageManager.getPackagesForUid(uid)?.singleOrNull().orEmpty()
    // The DNS proxy samples each question separately on a reused socket.
    val state = if (flow.optInt("port") == 53) Doc().also { appActivity.addReadings(it, owner, emptyMap()) }
        else deviceReadings.sample(owner = owner)
    if (uid >= 0) state.put("app", owner).put("uid", uid)
    return state
}

internal fun Doc.withTriggerReadings(app: NetApplication, cfg: Doc?): Doc {
    if (cfg == null || !cfg.optBoolean("automatic") || cfg.manualProfile != null) return this
    val actions = cfg.rows(AUTOMATIONS).filter { it.optBoolean("enabled") }
    var env = this
    if (actions.any { it.has("charging") || it.has("screenOn") || it.has("locked") }) {
        val sample = app.deviceReadings.sample(emptyMap())
        for (key in listOf("screenOn", "locked", "charging")) if (actions.any { it.has(key) })
            env = env.change(key to sample.opt(key))
    }
    if (!cfg.optBoolean("importance")) return env
    val apps = (cfg.profiles + actions).map { it.text("foreground") }.filter(String::isNotBlank).distinct()
    if (apps.isEmpty()) return env
    val readings = app.appActivity.foreground(apps)
    if (readings.isEmpty()) return env
    return env.change("foreground" to JSONArray(apps.filter { readings[it] == true }),
        "backgroundApps" to JSONArray(apps.filter { readings[it] == false }))
}

private const val USAGE_LOOKBACK_MS = 3_600_000L

// Native owner callbacks can arrive concurrently with automatic profile checks.
internal class AppActivity(private val app: NetApplication) {
    private var sampled = 0L
    private val inForeground = mutableMapOf<String, Boolean>()

    @Synchronized fun reset() {
        sampled = 0L
        inForeground.clear()
    }

    // Read the owner and selected apps from one sample. A missing event
    // leaves both foreground and background unconfirmed.
    @Synchronized fun addReadings(state: Doc, owner: String, apps: Map<String, Long>) {
        if (app.settings.value?.optBoolean("importance") != true) return
        val now = System.currentTimeMillis()
        if (owner.isEmpty() && apps.values.none { it > now }) return
        if (!refresh()) return
        if (owner.isNotEmpty()) state.put("background", inForeground[owner]?.not())
        if (apps.isEmpty()) return
        val readings = Doc()
        for ((pkg, until) in apps) {
            if (until > now) inForeground[pkg]?.let { readings.put(pkg, it) }
        }
        if (readings.length() > 0) state.put("appForeground", readings)
    }

    @Synchronized fun foreground(packages: Collection<String>): Map<String, Boolean> {
        if (!refresh()) return emptyMap()
        return buildMap { for (pkg in packages) inForeground[pkg]?.let { put(pkg, it) } }
    }

    private fun refresh(): Boolean = try {
        if (app.usage) readEvents() else {
            reset()
            false
        }
    } catch (_: RuntimeException) {
        reset()
        false
    }

    private fun readEvents(): Boolean {
        val now = System.currentTimeMillis()
        // A gap outside our query window can hide a pause or resume.
        if (sampled > now || now - sampled > USAGE_LOOKBACK_MS) reset()
        if (sampled == 0L || now - sampled >= 2000) {
            val events = app.getSystemService(UsageStatsManager::class.java)
                .queryEvents(maxOf(sampled, now - USAGE_LOOKBACK_MS), now) ?: run {
                    reset()
                    return false
                }
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> inForeground[event.packageName] = true
                    UsageEvents.Event.ACTIVITY_PAUSED -> inForeground[event.packageName] = false
                }
            }
            sampled = now
        }
        return true
    }
}
