package com.lunanet.app

import android.app.Application
import android.net.ConnectivityManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    val traffic by lazy { TrafficStore(this) }
    val budgetUsage get() = traffic.totals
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
    private val installed = MutableStateFlow<AppliedPolicy?>(null)
    val appliedPolicy = installed.asStateFlow()
    val alwaysOn = MutableStateFlow(false)
    val lockdown = MutableStateFlow(false)
    val systemPolicyKnown = MutableStateFlow(false)
    val signIn = TailnetSignIn(this)
    val importing = MutableStateFlow(false)
    val error = MutableStateFlow("")
    val connectivity get() = getSystemService(ConnectivityManager::class.java)
    val serviceStarted get() = phase.value != Phase.OFF

    fun publishPolicy(cfg: Doc, profile: Doc) {
        if (installed.value?.matches(cfg, profile) != true) installed.value = AppliedPolicy(cfg, profile)
    }

    fun clearPolicy() {
        installed.value = null
        automation.result.value = null
    }

    fun configureEngine(payload: Doc, fd: Int = -1, preview: Doc? = null) {
        // Prepare the mapping on the control worker before flows start.
        val profile = payload.getJSONObject("profile")
        if (profile.rows("rules").any { it.text("countries").isNotBlank() }) {
            ipDatabases.value.database(NetworkDatabase.COUNTRY)
        }
        if (profile.needsOperators()) ipDatabases.value.database(NetworkDatabase.ASN)
        // Configuration can synchronously recheck open connections.
        val previous = deviceReadings.observedApps
        deviceReadings.observedApps = profile.observedApps()
        try {
            Native.request("configure", doc("settings" to payload, "preview" to preview), fd)
        } catch (failure: Exception) {
            deviceReadings.observedApps = previous
            throw failure
        }
        identities.configured(profile.activeIds.toSet())
    }

    fun stopEngine(): Doc = Native.request("stop").also {
        deviceReadings.observedApps = emptyMap()
        identities.configured(emptySet())
    }

    override fun onCreate() {
        super.onCreate()
        Native.app = this
        work {
            databases.discardUnfinishedTransfers()
            val cfg = vault.read("settings")?.let(::Doc) ?: initial()
            check(cfg.opt("version") == SETTINGS_VERSION)
            cfg.profile(Doc())
            cfg.activityViews()
            traffic.load(cfg)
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
        next.checkForSave(current)
        val viewsChanged = next.activityViewsChanged(current)
        if (viewsChanged) next.activityViews()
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
        if (next.opt("profiles") !== current.opt("profiles")) traffic.reconcile(next)
        changes.trySend(Unit)
        identities.retireAfterClose(removed)
        if (onSaved != null) withContext(Dispatchers.Main) { onSaved() }
    }
}
