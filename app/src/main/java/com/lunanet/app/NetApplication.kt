package com.lunanet.app

import android.app.Application
import android.net.ConnectivityManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray

internal class NetApplication : Application() {
    // Vault edits and native lifecycle changes each run in order on their own dispatcher.
    val worker = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())
    val control = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())
    val changes = Channel<Unit>(Channel.CONFLATED)
    val serviceFault = MutableStateFlow("")
    val automation = AutomationMonitor()
    val appActivity = AppActivity(this)
    val deviceReadings = DeviceReadings(this)
    val vault by lazy { Vault(this) }
    val snapshots by lazy { SnapshotStore(vault) }
    val identities by lazy { TailnetIdentities(this) }
    val updateRecovery by lazy { UpdateRecovery(this) }
    val tileSetup by lazy { TileSetup(this) }
    val ipDatabases = MutableStateFlow(IpDatabases(this))
    val databases by lazy { OfflineDatabases(this) }
    val captureFiles by lazy { CaptureFiles(this) }
    val alerts by lazy { ActivityAlerts(this) }
    val firewall by lazy { InteractiveFirewall(this) }
    val history by lazy {
        History(HistoryStore(vault), alerts, packageManager::installedRelease,
            archive = { HistoryStore.bookmarks(vault) }) { changes.trySend(Unit) }
    }
    val settings = MutableStateFlow<Doc?>(null)
    val lockGrace = AppLockGrace()
    val environment = MutableStateFlow(Doc())
    val links = MutableStateFlow<List<Doc>>(emptyList())
    val phase = MutableStateFlow(Phase.OFF)
    val appliedProfile = MutableStateFlow<Doc?>(null)
    val appliedProtections = MutableStateFlow<JSONArray?>(null)
    val appliedTrustedNetworks = MutableStateFlow<JSONArray?>(null)
    val alwaysOn = MutableStateFlow(false)
    val lockdown = MutableStateFlow(false)
    val systemPolicyKnown = MutableStateFlow(false)
    val registered = MutableStateFlow("")
    val importing = MutableStateFlow(false)
    val enrolling = MutableStateFlow("")
    val signInIssue = MutableStateFlow<Pair<String, String>?>(null)
    var login: Job? = null
    val serviceStarted get() = phase.value != Phase.OFF

    fun configureEngine(payload: Doc, fd: Int = -1, preview: Doc? = null) {
        // Prepare the mapping on the control worker before flows start.
        val profile = payload.getJSONObject("profile")
        if (profile.rows("rules").any { it.text("countries").isNotBlank() }) {
            ipDatabases.value.database(NetworkDatabase.COUNTRY)
        }
        if (profile.needsOperators()) ipDatabases.value.database(NetworkDatabase.ASN)
        Native.request("configure", doc("settings" to payload, "preview" to preview), fd)
        identities.configured(profile.activeIds.toSet())
    }

    fun stopEngine(): Doc = Native.request("stop").also { identities.configured(emptySet()) }

    fun register(c: Doc) {
        if (serviceStarted || login?.isCompleted == false) return
        login = control.launch {
            if (serviceStarted || settings.value?.connection(c.id)?.isTail != true) return@launch
            registered.value = ""
            signInIssue.value = null
            enrolling.value = c.id
            try {
                val single = doc("connections" to JSONArray(listOf(c)),
                    "profile" to doc("enabled" to JSONArray(listOf(c.id)), "route" to "block"),
                    "env" to network(), "dir" to identities.directory.absolutePath)
                configureEngine(single)
                repeat(300) {
                    val current = Native.request("poll").rows("links")
                    links.value = current
                    if (current.firstOrNull()?.text("State") == "Running") {
                        registered.value = c.id
                        return@launch
                    }
                    delay(1000)
                }
                signInIssue.value = c.id to "Sign-in timed out. Try signing in again."
            } catch (e: Exception) {
                ensureActive()
                signInIssue.value = c.id to "Couldn’t reach Tailscale. Check your internet connection and try again."
            } finally {
                stopEngine()
                links.value = emptyList()
                enrolling.value = ""
            }
        }
    }

    val error = MutableStateFlow("")
    val connectivity get() = getSystemService(ConnectivityManager::class.java)

    override fun onCreate() {
        super.onCreate()
        Native.app = this
        work {
            databases.discardUnfinishedTransfers()
            val cfg = vault.read("settings")?.let(::Doc) ?: initial()
            check(cfg.opt("version") == SETTINGS_VERSION)
            cfg.profile(Doc())
            cfg.activityViews()
            settings.value = cfg
            if (serviceStarted) changes.trySend(Unit)
            identities.recover(cfg)
            environment.value = network()
            history.trim()
        }
    }

    fun work(
        onError: ((String) -> Unit)? = null,
        failureMessage: String = "Couldn’t finish. Check the file or try again.",
        task: suspend () -> Unit,
    ) = worker.launch {
        try { task() } catch (e: Exception) {
            ensureActive()
            val message = if (e is InvalidSettings) e.message.orEmpty() else failureMessage
            if (onError != null) withContext(Dispatchers.Main) { onError(message) } else error.value = message
        }
    }

    fun saveSnapshot(ref: SnapshotRef?, title: String, description: String) {
        val current = requireNotNull(settings.value)
        // A fresh install generates its first profile in memory. Persist that
        // ID so reopening an untouched setup compares against the same profile.
        if (ref == null && vault.size("settings") == 0L) vault.write("settings", current.toString())
        snapshots.saveNamed(current, ref, title, description)
    }

    fun save(onSaved: (() -> Unit)? = null, onError: ((String) -> Unit)? = null, beforeWrite: (() -> Unit)? = null,
        restoring: Boolean = false, edit: (Doc) -> Doc) = work(onError) {
        val current = requireNotNull(settings.value)
        val next = edit(current)
        if (current === next) return@work
        check(next.opt("version") == SETTINGS_VERSION)
        next.checkTrustedNetworks()
        next.checkAutomations()
        next.checkOnDemand()
        next.profile(Doc())
        val viewsChanged = next.activityViewsChanged(current)
        if (viewsChanged) next.activityViews()
        for (p in next.profiles) {
            Native.request("validate", doc("settings" to doc("profile" to p.withProtections(next))))
            require(p.text("hours").validHours())
        }
        val serialized = next.toString()
        if (serialized.length > 12_000_000) throw InvalidSettings("Configuration too large")
        var removed = emptySet<String>()
        snapshots.commit(current, next, restoring, { error.value = it }) {
            beforeWrite?.invoke()
            removed = identities.prepareRemoval(current, next)
            vault.write("settings", serialized)
            settings.value = next
            if (current.optBoolean("importance") && !next.optBoolean("importance")) appActivity.reset()
        }
        if (viewsChanged) history.refreshAlerts()
        changes.trySend(Unit)
        identities.retireAfterClose(removed)
        if (onSaved != null) withContext(Dispatchers.Main) { onSaved() }
    }
}
