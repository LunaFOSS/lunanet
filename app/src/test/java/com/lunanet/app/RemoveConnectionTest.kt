package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RemoveConnectionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app by lazy { ui.activity.application as NetApplication }
    private val vpn = doc("id" to newId(), "name" to "Zürich", "kind" to "wg", "provider" to "Example",
        "addresses" to JSONArray(listOf("10.0.0.2/32")), "allowed" to JSONArray(listOf("0.0.0.0/0")),
        "dns" to JSONArray(listOf("10.0.0.1")))
    private val other = vpn.change("id" to newId(), "name" to "London")
    private val tail = doc("id" to newId(), "kind" to "tail", "name" to "Personal network", "host" to "phone")
    private val cfg = initial().change("connections" to JSONArray(listOf(vpn, other, tail)))
    private val profile = cfg.profiles.single().change("route" to vpn.id, "tailRoutes" to true,
        "enabled" to JSONArray(listOf(vpn.id, other.id, tail.id)), "fallback" to other.id,
        "lastVpn" to vpn.id, "lastTails" to JSONArray(listOf(tail.id)))
        .replace("rules", newRule().change("ips" to "local", "route" to tail.id))
    private val work = profile.change("name" to "Work", "id" to newId(), "dns" to vpn.id,
        "customPlan" to profile.routingChoices())
    private val library = cfg.withProfile(profile).withProfile(work)

    @Before fun setup() {
        ui.awaitText("Rules")
        app.vault.useTestKey()
        app.settings.value = library
        app.applyTestProfile(profile)
        app.phase.value = Phase.ON
        app.links.value = listOf(vpn, other, tail).map {
            doc("ID" to it.id, "State" to if (it.isTail) "Running" else "Handshake")
        }
    }

    private fun open(c: Doc, button: String) {
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText(c.name).performScrollTo().performClick()
        ui.onNodeWithText(button).performScrollTo().assertIsEnabled().performClick()
        ui.onNodeWithText("Remove ${c.name}?").assertIsDisplayed()
    }

    private fun confirm(expectedPhase: Phase = Phase.ON): Doc {
        ui.onNodeWithText("Remove").performClick()
        ui.awaitDialogsClosed()
        assertEquals(expectedPhase, app.phase.value)
        return Doc(requireNotNull(app.vault.read("settings")))
    }

    @Test fun activeVpnCanBeRemovedInOneConfirmationOrCancelled() {
        open(vpn, "Remove VPN")
        ui.onNodeWithText("will try London", substring = true).assertIsDisplayed()
        ui.preview("remove-vpn", dialogWithText("Remove Zürich?"))
        ui.onNodeWithText("Cancel").performClick()
        assertSame(library, app.settings.value)
        ui.onNodeWithText("Remove VPN").performClick()
        val saved = confirm()
        assertEquals(listOf(other.id, tail.id), saved.connections.map { it.id })
        for (p in saved.profiles) {
            assertEquals(listOf(other.id, tail.id), p.activeIds)
            assertEquals(vpn.id, p.internet)
            assertEquals(other.id, p.text("fallback"))
            assertFalse(p.has("lastVpn"))
            assertEquals(listOf(tail.id), p.values("lastTails"))
        }
        val copy = saved.profiles.last()
        assertEquals(vpn.id, copy.text("dns"))
        assertEquals(listOf(other.id, tail.id), copy.getJSONObject("customPlan").activeIds)
        assertEquals("Try London", saved.defaultFailure(copy))
        assertThrows(InvalidSettings::class.java) { saved.removeConnection(vpn) }
    }

    @Test fun activeTailnetCleansLocalStateOnlyAfterRetirementAndLateWritesCannotRecreateIt() {
        val id = tail.id
        val key = "node$id"
        val write = doc("op" to "write", "id" to id, "key" to "sample", "data" to "saved")
        app.identities.access(write)
        val dir = File(app.noBackupFilesDir, "nodes/$id").apply { mkdirs() }
        File(dir, "sample").writeText("test")
        // Supply just the enabled IDs. This exercises the native configure barrier
        // without opening a real tunnel or contacting a Tailscale control server.
        app.configureEngine(doc("profile" to profile))
        try {
            open(tail, "Remove Tailscale network")
            val saved = confirm()
            runBlocking { withTimeout(5_000) { app.control.launch {}.join() } }
            assertNotNull(app.vault.read(key))
            assertTrue(dir.exists())
            assertTrue(requireNotNull(app.vault.read("retiring")).contains(id))
            for (p in saved.profiles) {
                assertTrue(p.optBoolean("tailRoutes"))
                assertTrue(p.values("lastTails").isEmpty())
                assertEquals(id, p.rows("rules").single().text("route"))
                assertEquals(listOf(vpn.id, other.id), p.activeIds)
            }
            assertFalse(id in saved.profiles.last().getJSONObject("customPlan").activeIds)
            app.configureEngine(doc("profile" to saved.profiles.first()))
            ui.waitUntil(5_000) { app.vault.read("retiring") == null }
            assertFalse(dir.exists())
            assertNull(app.vault.read(key))
            app.identities.access(write)
            assertNull(app.vault.read(key))
        } finally {
            app.stopEngine()
        }
    }

    @Test fun interruptedRemovalRespectsTheCommittedLibraryAndDoesNotWaitForKeptClients() {
        val removed = newId()
        app.vault.write("node$removed", "orphaned")
        app.vault.write("node${tail.id}", "kept")
        // One removal committed, the other was journaled just before a crash.
        app.vault.write("retiring", JSONArray(listOf(removed, tail.id)).toString())
        app.identities.configured(setOf(tail.id))
        try {
            app.work { app.identities.recover(library) }
            ui.waitUntil(5_000) { app.vault.read("retiring") == null }
            assertNull(app.vault.read("node$removed"))
            assertEquals("kept", app.vault.read("node${tail.id}"))
        } finally {
            app.identities.configured(emptySet())
        }
    }

    @Test fun removalDuringOfflineSignInCancelsOnlyThatLoginAndWaitsForStop() {
        app.phase.value = Phase.OFF
        app.clearPolicy()
        app.links.value = listOf(doc("ID" to tail.id, "State" to "Starting"))
        val file = "node" + tail.id
        app.vault.write(file, "local state")
        val started = CompletableDeferred<Unit>()
        val login = requireNotNull(app.signIn.start(tail.id) {
            app.configureEngine(doc("profile" to profile))
            started.complete(Unit)
            awaitCancellation()
        })
        try {
            ui.waitUntil(5_000) { started.isCompleted }
            runBlocking { app.signIn.forget(setOf(newId())) }
            assertTrue(login.isActive)
            assertEquals(tail.id, app.signIn.state.value?.id)
            open(tail, "Remove Tailscale network")
            ui.onNodeWithText("Cancel sign-in and remove", substring = true).assertIsDisplayed()
            confirm(Phase.OFF)
            ui.waitUntil(5_000) { login.isCompleted && app.vault.read(file) == null }
            assertTrue(login.isCancelled)
            assertNull(app.signIn.state.value)
        } finally {
            runBlocking { login.cancelAndJoin() }
        }
    }
}
