package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WireChainModelTest {
    private val entry = testWireServer("Entry", 1)
    private val middle = testWireServer("Middle", 2)
    private val exit = testWireServer("Exit", 3)
    private val path = listOf(entry.id, middle.id, exit.id)
    private val id = newId()
    private val cfg = initial().replace("connections", entry).replace("connections", middle).replace("connections", exit)
        .withWireChain(doc("id" to id, "name" to "Work"), path)
    private val chain = cfg.connection(id)!!
    private val profile = cfg.profiles.single().toggleLink(id, true).withDefault(id)
    private val settings = cfg.withProfile(profile)

    @Test fun partialBackupBringsEveryHopAndCopiesUseOnlyTheImportedClients() {
        val catalog = TransferCatalog(settings.replace("connections", testWireServer("Other", 4)))
        val password = "test backup password"
        val bytes = catalog.exportSettings(password, setOf(profile.id))
        val file = TransferCatalog.open(bytes, password)
        assertEquals(path + id, file.links.map { it.id })
        assertEquals(path.toSet(), catalog.required(setOf(id)))
        assertFalse("wireChains" in catalog.selected(setOf(exit.id)).values("backupParts"))
        val imported = settings.restoreSettings(file, file.all, replace = false)
        val copies = imported.connections.takeLast(4)
        assertTrue(copies.none { settings.connection(it.id) != null })
        val copy = imported.profiles.last()
        assertEquals(copies.take(3).map { it.id }, imported.wireChain(copy.internet))
        assertEquals(listOf(copies.last().id), copy.activeIds)
        assertEquals(path, imported.wireChain(imported.profiles.first().internet))
    }

    @Test fun replacingAPinnedIntermediateRemapsBothSidesWithoutTransferringTrust() {
        val local = cfg.replace("connections", testWireServer("Trusted", 5).change("id" to middle.id))
            .replace("protections", doc("id" to newId(), "name" to "Private", "enabled" to true, "requirement" to middle.id))
            .replace("protections", doc("id" to newId(), "name" to "Pinned chain", "enabled" to true, "requirement" to id))
        val file = TransferCatalog(settings)
        val snapshot = planRestore(local, settings.snapshotNetwork(), RestoreTarget(RestoreKind.NETWORK))
        assertTrue(snapshot.blockers.isEmpty())
        for (restored in listOf(snapshot.proposed, local.restoreSettings(file, file.all, replace = true))) {
            val replacement = restored.connections.single { it.name == middle.name }
            assertNotEquals(middle.id, replacement.id)
            assertEquals(listOf(entry.id, replacement.id, exit.id), restored.wireChain(restored.profiles.single().internet))
            assertEquals(setOf(middle.id, id), restored.rows("protections").map { it.text("requirement") }.toSet())
            assertNull(restored.connection(middle.id))
            assertNull(restored.connection(id))
        }
    }

    @Test fun bothOrdersAndStandaloneServersAreSelectableWithoutStartingDormantPaths() {
        val reverse = newId()
        val saved = settings.withWireChain(doc("id" to reverse), path.reversed())
        assertSame(profile, saved.profiles.single())
        assertFalse(chain.has("config"))
        assertTrue(chain.readyForQuickConnect)
        assertEquals(exit.text("endpoint"), chain.text("endpoint"))
        assertEquals(path.toSet(), saved.activeWireHops(profile))
        var current = saved
        for (route in listOf(reverse, exit.id, entry.id, id)) {
            current = current.chooseServer(profile.id, route, keepPrevious = false)
            current.checkWireChains()
            assertEquals(listOf(route), current.profiles.single().activeIds)
        }
        saved.withProfile(profile.toggleLink(entry.id, true)).checkWireChains(saved)
        for (conflict in listOf(middle.id, exit.id, reverse)) {
            val failure = assertThrows(InvalidSettings::class.java) {
                saved.withProfile(profile.toggleLink(conflict, true)).checkWireChains(saved)
            }
            assertTrue(failure.message.orEmpty().contains("can’t run together"))
        }
        assertThrows(InvalidSettings::class.java) { cfg.removeConnection(exit) }
        assertEquals(path, settings.removeConnection(chain).connections.map { it.id })
    }

    @Test fun invalidDormantPathsFailBeforeSaveAndAliasesCannotOverrideChecks() {
        val tail = doc("id" to newId(), "kind" to "tail", "host" to "test", "name" to "Office")
        val off = cfg.replace("connections", tail)
        for (invalid in listOf(chain.change("hops" to false), chain.change("config" to entry.text("config")),
            chain.change("hops" to JSONArray(listOf(entry.id, entry.id, exit.id))),
            chain.change("hops" to JSONArray(listOf(tail.id, exit.id))),
            chain.change("hops" to JSONArray(listOf(newId(), exit.id))),
            chain.change("hops" to JSONArray(listOf(id, exit.id))),
            chain.change("dns" to JSONArray(listOf("192.0.2.7"))))) {
            assertThrows(InvalidSettings::class.java) { off.replace("connections", invalid).checkStructure() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            off.replace("connections", chain.change("Hops" to JSONArray(path.reversed()))).checkStructure()
        }
        val failure = assertThrows(InvalidSettings::class.java) {
            cfg.replace("connections", middle.change("config" to entry.text("config"))).checkWireChains(cfg)
        }
        assertTrue(failure.message.orEmpty().contains("keys"))
        assertFalse(failure.message.orEmpty().contains(entry.text("config")))
    }

    @Test fun sharedFirstHopAffectsBothBackupsAndConflictingListeningPortsAreRejected() {
        fun fixedPort(vpn: Doc) = vpn.change("config" to vpn.text("config").replace("[Peer]", "ListenPort = 51820\n[Peer]"))
        val other = newId()
        val saved = settings.replace("connections", fixedPort(exit)).replace("connections", fixedPort(middle))
            .withWireChain(chain, listOf(entry.id, exit.id))
            .withWireChain(doc("id" to other), listOf(entry.id, middle.id))
        saved.checkWireChains()
        val both = profile.toggleLink(other, true).change("fallback" to other, "dnsFallback" to other)
        assertEquals(2, saved.sharedBackupHops(both, id).size)
        assertTrue(saved.chainDns(both, id, backup = true).contains("Entry → Middle"))
        val failure = assertThrows(InvalidSettings::class.java) { saved.withProfile(both).checkWireChains(saved) }
        assertTrue(failure.message.orEmpty().contains("ListenPort"))
        saved.withProfile(both.toggleLink(id, false)).checkWireChains(saved)
    }

    @Test fun restoringASingleRuleOrProfileCannotSilentlyChangeItsPath() {
        val rule = newRule().change("route" to id, "name" to "Work")
        val source = cfg.withProfile(profile.replace("rules", rule)).snapshotNetwork()
        val now = settings.withWireChain(chain, listOf(entry.id, exit.id))
        val changes = snapshotDifferences(now.snapshotNetwork(), source)
        assertEquals("Entry → Middle → Exit", changes.flatMap { it.fields }.single { it.label == "Hop order" }.after)
        for (target in listOf(RestoreTarget(RestoreKind.RULE, profile.id, rule.id), RestoreTarget(RestoreKind.PROFILE, profile.id))) {
            val result = planRestore(now, source, target)
            assertTrue(result.blockers.any { it.contains("chain") })
            assertSame(now, result.proposed)
        }
        val restored = planRestore(now, source, RestoreTarget(RestoreKind.NETWORK))
        assertEquals(path, restored.proposed.wireChain(id))
        assertTrue(restored.warnings.any { it.contains("WireGuard") })
    }

    @Test fun aHandshakeFromAnotherPathCannotConfirmAChangedRoute() {
        val confirmed = doc("ID" to id, "State" to "Handshake", "Hops" to JSONArray(path.map { doc("ID" to it) }))
        val next = cfg.withWireChain(chain, path.reversed())
        assertEquals(LinkHealth.NORMAL, profile.linkHealth(cfg.currentLinks(listOf(confirmed))))
        assertEquals(LinkHealth.CONNECTING, profile.linkHealth(next.currentLinks(listOf(confirmed))))
        assertEquals(LinkHealth.CONNECTING, profile.linkHealth(cfg.currentLinks(listOf(confirmed.change("Hops" to null)))))
    }

    @Test fun automaticSubscriptionsDistinguishTransportChangesFromCopies() {
        val list = doc("id" to newId(), "name" to "Updates", "enabled" to true, "auto" to true,
            "url" to "https://example.org/list", "via" to id)
        val source = cfg.withProfile(profile.replace("lists", list))
        fun automatic(now: Doc): Boolean {
            val plan = planRestore(now, source.snapshotNetwork(), RestoreTarget(RestoreKind.NETWORK))
            assertTrue(plan.blockers.isEmpty())
            return plan.proposed.profiles.single().rows("lists").single().optBoolean("auto")
        }
        assertTrue(automatic(Doc(source.toString())))
        assertFalse(automatic(source.withWireChain(chain, path.reversed())))
    }
}
