package com.lunanet.app

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

internal sealed class SignInState(val id: String) {
    class Waiting(id: String) : SignInState(id)
    class Registered(id: String) : SignInState(id)
    class Failed(id: String, val message: String) : SignInState(id)
}

// Offline registration borrows the native router until stopEngine completes.
// A service start must wait for cleanup even if the user already canceled.
internal class TailnetSignIn(private val app: NetApplication) {
    private val current = MutableStateFlow<SignInState?>(null)
    val state = current.asStateFlow()
    private class Attempt(val id: String, val job: Job)
    @Volatile private var attempt: Attempt? = null
    val busy get() = attempt?.job?.isCompleted == false

    @Synchronized fun start(id: String, authenticate: suspend (Doc) -> Boolean): Job? {
        if (app.serviceStarted || busy) return null
        val job = app.control.launch(start = CoroutineStart.LAZY) {
            if (app.serviceStarted) return@launch
            val network = app.settings.value?.connection(id)?.takeIf { it.isTail } ?: return@launch
            current.value = SignInState.Waiting(id)
            var result: SignInState? = null
            try {
                result = if (authenticate(network)) SignInState.Registered(id)
                    else SignInState.Failed(id, "Sign-in timed out. Try signing in again.")
            } catch (_: Exception) {
                ensureActive()
                result = SignInState.Failed(id, "Couldn’t reach Tailscale. Check your internet connection and try again.")
            } finally {
                try {
                    app.stopEngine()
                } finally {
                    app.links.value = emptyList()
                    current.value = result
                }
            }
        }
        attempt = Attempt(id, job)
        job.start()
        return job
    }

    fun cancel(id: String) {
        attempt?.takeIf { it.id == id }?.job?.cancel()
    }

    suspend fun cancelAndJoin() {
        attempt?.job?.cancelAndJoin()
    }

    suspend fun forget(ids: Set<String>) {
        attempt?.takeIf { it.id in ids }?.job?.cancelAndJoin()
        if (current.value?.id in ids) current.value = null
    }
}

internal fun NetApplication.registerTailnet(id: String) = signIn.start(id) { client ->
    val single = doc("connections" to JSONArray(listOf(client)),
        "profile" to doc("enabled" to JSONArray(listOf(id)), "route" to "block"),
        "env" to network(), "dir" to identities.directory.absolutePath)
    configureEngine(single)
    repeat(300) {
        val current = Native.request("poll").rows("links")
        links.value = current
        if (current.firstOrNull()?.text("State") == "Running") return@start true
        delay(1000)
    }
    false
}
