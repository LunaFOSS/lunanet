package com.lunanet.app

import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import org.json.JSONArray

internal enum class Phase { OFF, STARTING, ON, STOPPING, ERROR }

// Observation windows only select local history. A shallow profile edit preserves
// the exact nested objects used by the router, including rules and permissions.
internal fun Doc.sameNetworkPolicy(other: Doc?): Boolean {
    if (this === other) return true
    if (other == null) return false
    val fields = keys().asSequence().filter { it != "learning" }.toSet()
    return fields.size == other.length() - (if (other.has("learning")) 1 else 0) &&
        fields.all { other.has(it) && opt(it) == other.opt(it) }
}

// Record the cause with the blocking policy. By the time History drains the
// event, the service can already be forwarding through a different profile.
internal enum class ServiceProtection(val reason: String) {
    STARTUP("Startup protection"),
    RECOVERY("VPN recovery"),
    ERROR("Service error");

    fun policy() = doc("protection" to reason,
        "profile" to doc("route" to "block", "dns" to "block", "noDirect" to true))
}

internal class NetService : VpnService() {
    companion object {
        const val STOP = "com.lunanet.app.STOP"
    }
    private val main = Handler(Looper.getMainLooper())
    private var closing = false
    private var destroyed = false
    private val app get() = application as NetApplication
    private val notice by lazy { ServiceNotification(app, ::shutdown) }
    private val updates by lazy { ListUpdates(app) }
    private var loop: Job? = null
    private var listening = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { app.changes.trySend(Unit) }
        override fun onLost(network: Network) { app.changes.trySend(Unit) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { app.changes.trySend(Unit) }
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) { app.changes.trySend(Unit) }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            app.connectivity.registerDefaultNetworkCallback(callback)
            listening = true
        } catch (_: RuntimeException) {
            // The regular service poll still checks the underlying network.
        }
        notice.listen()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (destroyed || closing && loop != null) return START_NOT_STICKY
        // A quick reconnect can reuse the instance before Android unbinds it.
        closing = false
        if (loop?.isActive == true) return START_STICKY
        try {
            startForeground(CONNECTION_NOTICE, notice.starting())
        } catch (_: RuntimeException) {
            // Permission or background-start eligibility can change after the initial check.
            shutdown()
            app.reconnectFailed()
            return START_NOT_STICKY
        }
        app.phase.value = Phase.STARTING
        app.serviceFault.value = ""
        app.systemPolicyKnown.value = false
        app.updateRecovery.started()
        loop = app.control.launch {
            app.login?.cancelAndJoin()
            val monitor = launch(Dispatchers.IO) { app.firewall.monitor() }
            try { Session(coroutineContext.job).run() } finally { monitor.cancelAndJoin() }
        }
        return START_STICKY
    }

    private fun readSystemPolicy() {
        // An unavailable Android setting must never interrupt forwarding.
        try {
            val restart = isAlwaysOn
            val block = isLockdownEnabled
            app.alwaysOn.value = restart
            app.lockdown.value = block
            app.systemPolicyKnown.value = true
        } catch (_: RuntimeException) {
            app.systemPolicyKnown.value = false
        }
    }

    private fun publish(phase: Phase) {
        app.phase.update { if (it == Phase.STOPPING) it else phase }
    }

    // One set of interface and policy state per start, even if Android reuses
    // this Service. All session work runs on the serial control dispatcher.
    private inner class Session(private val running: Job) {
        private val automation = AutomationSession()
        private val ruleRevisions = RuleRevisions()
        private var installed: Doc? = null
        private var lastObservation = ""
        private var lastEnv = ""
        private var installedLinks: JSONArray? = null
        private var appliedSize = 0
        private var polls = 0
        private var established = false
        private var historyStarted = false
        private var revoked = false
        private var protection = ServiceProtection.STARTUP

        suspend fun run() {
            while (running.isActive && !revoked) {
                val wasRunning = installed != null
                try {
                    if (!established) establishBlocked()
                    if (!app.systemPolicyKnown.value || polls % 5 == 0) readSystemPolicy()
                    if (!historyStarted) {
                        writingHistory { app.history.beginSession() }
                        historyStarted = true
                        if (revoked) return
                        if (!established) throw InvalidSettings("Interface unavailable")
                    }
                    applyAndPoll()
                    // Restore the policy immediately after replacing a live interface.
                    // Back off if the replacement also fails during startup.
                    if (installed == null && established && wasRunning) continue
                } catch (e: Exception) {
                    running.ensureActive()
                    protectAfterFailure(e)
                }
                if (!revoked) withTimeoutOrNull(1000) { app.changes.receive() }
            }
        }

        private suspend fun applyAndPoll() {
            val cfg = app.settings.value ?: throw InvalidSettings("Settings unavailable")
            val env = app.network(cfg = cfg)
            val decision = automation.evaluate(cfg, env, android.os.SystemClock.elapsedRealtime())
            val profile = decision.effective
            val size = app.history.state.value.options.captureKiB
            val observation = env.toString()
            if (lastObservation != observation) {
                app.environment.value = env
                lastObservation = observation
            }
            val routing = env.routingEnvironment()
            val fingerprint = if (routing === env) observation else routing.toString()
            val connections = cfg.optJSONArray("connections")
            val protections = cfg.optJSONArray("protections")
            val effective = profile.withProtections(cfg)
            if (lastEnv != fingerprint || !effective.sameNetworkPolicy(installed) || installedLinks !== connections ||
                protections !== app.appliedProtections.value) {
                val revision = ruleRevisions.next(effective)
                val payload = cfg.payload(profile, routing).put("dir", app.identities.directory.absolutePath)
                    .put("ruleRevision", revision)
                running.ensureActive()
                app.configureEngine(payload, preview = doc("limitKiB" to size))
                ruleRevisions.applied(cfg, effective, revision)
                app.firewall.wake()
                lastEnv = fingerprint
                installedLinks = connections
            } else if (size != appliedSize) {
                Native.request("preview", doc("limitKiB" to size))
            }
            appliedSize = size
            installed = effective
            running.ensureActive()
            // The new policy is already forwarding. Publish it before History
            // queues its first alerts or waits on a long batch of writes.
            app.appliedProtections.value = protections
            app.appliedTrustedNetworks.value = cfg.optJSONArray(TRUSTED)
            app.automation.publish(decision)
            app.appliedProfile.value = decision.base
            val result = poll()
            if (installed == null) return // The poll belongs to the lost interface.

            app.serviceFault.value = ""
            val links = result.rows("links")
            app.links.value = links
            publish(Phase.ON)
            val totals = if (app.history.state.value.recordingReady) app.history.totals.value else null
            notice.update(connectionStatus(cfg, profile, env, links), totals)
            if (polls % 60 == 10) updates.check(profile)
            if (++polls % 15 == 0) Native.request("refresh")
        }

        private suspend fun protectAfterFailure(error: Exception) {
            reportFault(if (error is InvalidSettings) error.message.orEmpty() else "Service unavailable")
            try {
                if (established) {
                    if (installed != null || protection != ServiceProtection.ERROR) {
                        app.configureEngine(ServiceProtection.ERROR.policy())
                        protection = ServiceProtection.ERROR
                        installed = null
                    }
                    // A blocked interface can still be revoked or lost.
                    poll()
                } else if (!revoked) checkPermission()
            } catch (_: Exception) {
                running.ensureActive()
                app.serviceFault.value = "Interface unavailable"
            }
            notice.update("Connection error")
        }

        private fun establishBlocked() {
            running.ensureActive()
            // The native bridge closes a new descriptor on configuration errors.
            // Only the built-in policy gets the descriptor. Profiles reuse it.
            app.configureEngine(protection.policy(), interfaceFd())
            established = true
            installed = null
            running.ensureActive()
        }

        private fun reportFault(message: String) {
            app.serviceFault.value = message
            app.links.value = emptyList()
            app.appliedProfile.value = null
            app.automation.result.value = null
            app.appliedProtections.value = null
            app.appliedTrustedNetworks.value = null
            publish(Phase.ERROR)
        }

        private fun checkPermission() {
            running.ensureActive()
            // Luna Net excludes itself. A visible VPN belongs to another
            // app, and calling prepare() could take its slot back.
            val cm = app.connectivity
            val otherVpn = cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            if (otherVpn || prepare(this@NetService) != null) {
                revoked = true
                main.post { if (loop === running) shutdown() }
            }
        }

        private fun replaceLostInterface() {
            established = false
            installed = null
            protection = ServiceProtection.RECOVERY
            app.systemPolicyKnown.value = false
            reportFault("Interface interrupted")
            try {
                checkPermission()
                if (!revoked) establishBlocked()
            } catch (_: Exception) {
                running.ensureActive()
                app.serviceFault.value = "Interface unavailable"
            }
            notice.update("Connection error")
        }

        // Storage can suspend this loop for several pages. The native watcher
        // wakes the same serial controller on interface loss. Check only that
        // status here so History keeps exclusive ownership of the event pages.
        private suspend fun writingHistory(write: suspend () -> Unit) = coroutineScope {
            val watcher = launch {
                var changed = false
                try {
                    while (isActive && established) {
                        app.changes.receive()
                        changed = true
                        if (Native.request("interfaceStatus").optBoolean("interrupted")) replaceLostInterface()
                    }
                } finally {
                    // Replay a pending profile change or an early poll request.
                    if (changed) app.changes.trySend(Unit)
                }
            }
            try {
                write()
            } finally {
                watcher.cancel()
            }
        }

        private suspend fun poll(): Doc {
            val result = Native.request("poll")
            try {
                if (result.optBoolean("interrupted")) replaceLostInterface()
            } finally {
                writingHistory { app.history.drain(result) }
            }
            running.ensureActive()
            return result
        }
    }

    private fun connectionStatus(cfg: Doc, profile: Doc, env: Doc, links: List<Doc>): String {
        if (env.text("network") == "offline") return "Offline"
        when (profile.linkHealth(links)) {
            LinkHealth.ATTENTION -> return "A connection needs attention"
            LinkHealth.CONNECTING -> return "Connecting…"
            LinkHealth.NORMAL -> Unit
        }
        return when (val mode = cfg.modeOf(profile)) {
            NetMode.TAILSCALE -> if (profile.internet == "block") "Tailscale · Other traffic blocked" else "Tailscale connected"
            NetMode.FIREWALL -> "Firewall on · Regular internet"
            NetMode.CUSTOM -> "Custom rules active"
            else -> mode.title + " connected"
        }
    }

    private fun interfaceFd(): Int {
        val builder = Builder().setSession("Luna Net").setMtu(1280)
            .setBlocking(false).addAddress("10.111.0.1", 32).addAddress("fd91:7573:1::1", 128)
            .addRoute("0.0.0.0", 0).addRoute("::", 0)
            .addDnsServer("10.111.0.2").addDnsServer("fd91:7573:1::2")
            .addDisallowedApplication(packageName)
        return requireNotNull(builder.establish()).detachFd()
    }

    override fun onRevoke() {
        if (Looper.myLooper() == Looper.getMainLooper()) shutdown() else main.post { shutdown() }
    }

    // Android can remain bound to the service until the VPN descriptor closes.
    private fun shutdown() {
        if (closing) return
        closing = true
        val cleared = app.updateRecovery.stopped()
        val running = loop
        if (running == null) {
            if (!destroyed) stopSelf()
            return
        }
        app.phase.value = Phase.STOPPING
        running.cancel()
        updates.close()
        app.control.launch {
            try {
                // A poll may still own native pages while its encrypted writes finish.
                // Never let stop consume a page from that poll or end its session early.
                running.join()
                val last = app.stopEngine()
                app.history.drain(last)
            } finally {
                app.links.value = emptyList()
                app.appliedProfile.value = null
                app.automation.reset()
                app.appliedProtections.value = null
                app.appliedTrustedNetworks.value = null
                app.systemPolicyKnown.value = false
                app.history.endSession()
                cleared.join()
                app.serviceFault.value = ""
                main.post {
                    if (!destroyed) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    loop = null
                    app.phase.compareAndSet(Phase.STOPPING, Phase.OFF)
                }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        shutdown()
        notice.close()
        if (listening) try {
            app.connectivity.unregisterNetworkCallback(callback)
        } catch (_: RuntimeException) {
            // Android may already have removed the callback.
        }
        super.onDestroy()
    }
}
