package com.lunanet.app

import android.app.KeyguardManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

internal class FirewallQueue(val requests: List<Doc> = emptyList(), val temporary: List<Doc> = emptyList())

// Wake independently of history writes. The native engine owns all deadlines, including
// when Android cannot post a notification or the user has left the app.
internal class InteractiveFirewall(private val app: NetApplication) {
    val queue = MutableStateFlow(FirewallQueue())
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    private val replies = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())

    fun wake() { refresh.trySend(Unit) }

    suspend fun monitor() {
        val notices = FirewallNotices(app)
        try {
            combine(app.appliedProfile, app.phase) { profile, phase ->
                profile?.takeIf { phase == Phase.ON && it.interactive.asksForTraffic }?.id
            }.distinctUntilChanged().collectLatest { profile ->
                queue.value = FirewallQueue()
                notices.clear()
                if (profile == null) return@collectLatest
                var previous = ""
                while (currentCoroutineContext().isActive) {
                    var retry = false
                    try {
                        val snapshot = Native.request("requests")
                        val key = snapshot.toString()
                        if (previous != key) {
                            queue.value = FirewallQueue(snapshot.rows("requests").filter { it.text("profile") == profile },
                                snapshot.rows("temporary").filter { it.text("profile") == profile })
                            previous = key
                        }
                        notices.update(queue.value.requests)
                    } catch (_: InvalidSettings) {
                        currentCoroutineContext().ensureActive()
                        retry = true
                    }
                    val current = queue.value
                    val expiry = current.temporary.minOfOrNull { it.optLong("expires") }
                    when {
                        retry || current.requests.isNotEmpty() -> withTimeoutOrNull(450L) { refresh.receive() }
                        expiry != null -> withTimeoutOrNull((expiry - System.currentTimeMillis()).coerceIn(250L, 60_000L)) {
                            refresh.receive()
                        }
                        else -> refresh.receive()
                    }
                }
            }
        } finally {
            queue.value = FirewallQueue()
            notices.clear()
        }
    }

    private fun current(profile: Doc, id: String) {
        val request = queue.value.requests.find { it.id == id && it.text("profile") == profile.id }
        val cfg = app.settings.value
        if (app.phase.value != Phase.ON || !profile.sameNetworkPolicy(app.appliedProfile.value) ||
            cfg == null || app.currentProfile(cfg, app.environment.value) !== profile ||
            cfg.optJSONArray("protections") !== app.appliedProtections.value ||
            cfg.optJSONArray(TRUSTED) !== app.appliedTrustedNetworks.value ||
            request == null || request.firewallCountdown(System.currentTimeMillis()) == 0)
            throw InvalidSettings("This request is no longer waiting.")
    }

    private fun answer(profile: Doc, id: String, action: String, seconds: Int, scope: Doc?) {
        current(profile, id)
        Native.request("respond", doc("id" to id, "action" to action, "seconds" to seconds, "scope" to scope))
        refresh.trySend(Unit)
    }

    fun respond(profile: Doc, id: String, action: String, seconds: Int, scope: Doc?,
        done: () -> Unit, error: (String) -> Unit) {
        if (seconds < 0) {
            // Validate before releasing this request. If it has expired or the
            // network changed, abort the save instead of authorizing future traffic.
            app.save(onSaved = done, onError = error, beforeWrite = {
                answer(profile, id, action, 0, requireNotNull(scope).firewallScope())
            }) { cfg ->
                cfg.editFirewall(profile) { it.withGrant(requireNotNull(scope), action, newId()) }
            }
        } else replies.launch {
            try {
                answer(profile, id, action, seconds, scope?.firewallScope())
                withContext(Dispatchers.Main) { done() }
            } catch (e: InvalidSettings) {
                withContext(Dispatchers.Main) { error(e.message.orEmpty()) }
            }
        }
    }

    fun revoke(id: String) = replies.launch {
        try {
            Native.request("revoke", doc("id" to id))
            refresh.trySend(Unit)
        } catch (_: InvalidSettings) {
            app.error.value = "This decision has already ended."
        }
    }

    fun quickReply(id: String, action: String) = replies.launch {
        val profile = app.appliedProfile.value ?: return@launch
        if (app.settings.value?.optBoolean("lock") != false ||
            app.getSystemService(KeyguardManager::class.java).isDeviceLocked) return@launch
        try {
            answer(profile, id, action, 0, null)
        } catch (_: InvalidSettings) { /* The request expired before the tap arrived. */ }
    }
}
