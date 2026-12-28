package com.lunanet.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h740dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WireChainsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication

    @Test fun savingReversingAndRemovingAChainPreservesTheStandaloneDefault() {
        ui.awaitText("Activity")
        app.vault.useTestKey()
        val entry = testWireServer("Amsterdam", 1)
        val exit = testWireServer("Bern", 2)
        val cfg = initial().change("connections" to JSONArray(listOf(entry, exit)), "uiScale" to "1.2")
        val p = cfg.profiles.single().withDefault(exit.id).toggleLink(exit.id, true)
        app.settings.value = cfg.withProfile(p)
        ui.onNode(hasText("Network") and hasClickAction()).performClick()
        ui.onNodeWithText("WireGuard chains").performScrollTo().performClick()
        ui.onNodeWithText("Add chain").performClick()
        fun pick(label: String, server: Doc, hop: Int) {
            ui.onNodeWithText(label).performScrollTo().performClick()
            ui.onNode(hasText(server.name) and hasAnyAncestor(dialogWithText("Choose VPN for hop $hop"))).performClick()
        }
        pick("Choose entry VPN", entry, 1)
        pick("Choose exit VPN", exit, 2)
        ui.preview("wireguard-chain", dialogWithText("Hop order"))
        ui.onNodeWithText("Save chain").performScrollTo().performClick()
        ui.waitUntil(5000) { app.settings.value!!.connections.size == 3 }
        fun saved() = Doc(requireNotNull(app.vault.read("settings")))
        val chain = saved().connections.single { it.isChain }
        assertEquals("Amsterdam → Bern", chain.name)
        assertEquals(listOf(entry.id, exit.id), chain.values("hops"))
        assertEquals(listOf(exit.id), saved().profiles.single().activeIds)
        fun openChain() {
            ui.onNode(hasText(saved().connection(chain.id)!!.name) and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        }
        openChain()
        ui.onNodeWithText("Reverse order").performScrollTo().performClick()
        ui.onNodeWithText("Save changes").performScrollTo().performClick()
        ui.waitUntil(5000) { app.settings.value!!.wireChain(chain.id).first() == exit.id }
        openChain()
        ui.onNodeWithText("Remove chain").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.waitUntil(5000) { app.settings.value!!.connections.size == 2 }
        assertEquals(exit.id, saved().profiles.single().internet)
        assertEquals(listOf(exit.id), saved().profiles.single().activeIds)
        assertEquals(Phase.OFF, app.phase.value)
    }
}
