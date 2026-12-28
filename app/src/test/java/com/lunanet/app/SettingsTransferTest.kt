package com.lunanet.app

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class SettingsTransferTest {
    private val password = "test export password"

    private fun Doc.restore(bytes: ByteArray): Doc {
        val file = TransferCatalog.open(bytes, password)
        return restoreSettings(file, file.all, replace = true)
    }

    @Test fun unknownVersionAndMissingSelectionCannotReplaceTheReceivingLibrary() {
        val catalog = TransferCatalog(initial())
        val data = catalog.selected(catalog.all)
        // A narrowing integer conversion would turn this version into the current one.
        val unsupported = data.change("version" to (4_294_967_296L + SETTINGS_VERSION))
        for (file in listOf(unsupported, data.change("backupParts" to null))) {
            val backup = Backup.export(file.toString(), password)
            assertThrows(InvalidSettings::class.java) { initial().restore(backup) }
        }
    }

    @Test fun restoringProfilesKeepsOnlyTheReceivingPhonesAccessControls() {
        val source = initial().change("lock" to true, "lockTimeoutSeconds" to 600).createAndSwitch("Work", null)
        val backup = TransferCatalog(source).exportSettings(password)
        val exported = Doc(Backup.restore(backup, password))
        assertFalse(exported.getBoolean("lock"))
        assertEquals(0, exported.getInt("lockTimeoutSeconds"))
        val destination = initial().change("blockScreenshots" to true, "lockTimeoutSeconds" to 45)
        val restored = destination.restore(backup)
        assertEquals("Work", restored.profile(doc()).name)
        assertTrue(restored.getBoolean("blockScreenshots"))
        assertFalse(restored.optBoolean("lock"))
        assertEquals(45, restored.getInt("lockTimeoutSeconds"))
        assertEquals(0, initial().restore(backup).lockTimeoutSeconds)
    }

    @Test fun aDuplicateIdentityCannotSilentlyChangeTheRouteOnRestore() {
        val id = newId()
        val first = doc("id" to id, "kind" to "tail", "name" to "Office")
        val other = first.change("name" to "Home")
        val source = initial().change("connections" to JSONArray(listOf(first, other)))
        val backup = TransferCatalog(source.withProfile(source.profiles.single().toggleLink(id, true))).exportSettings(password)
        assertThrows(IllegalArgumentException::class.java) { initial().restore(backup) }
    }

    @Test fun restoringAPreferenceOnlyChangePreservesItsScopeAndMakesItVisibleInHistory() {
        val base = initial()
        val selection = ServerSelection("reliability", "destination", 42)
        val source = base.withProfile(selection.applyTo(base.profiles.single()))
        val restored = base.restore(TransferCatalog(source).exportSettings(password))
        assertEquals(selection, restored.profiles.single().serverSelection)
        val edit = snapshotDifferences(base.snapshotNetwork(), restored.snapshotNetwork()).single()
        assertEquals(RestoreTarget(RestoreKind.PROFILE, base.profiles.single().id), edit.target)
        val field = edit.fields.single()
        assertTrue(field.after.contains("Per destination") && field.after.contains("42 min"))
        assertEquals(ServerSelection().summary, field.before)
    }

    @Test fun restoredServerChoicesCannotHideInvalidOrAmbiguousPreferences() {
        val base = initial()
        val profile = base.profiles.single()
        for (invalid in listOf(doc("stick" to "unknown"), doc("Strategy" to "latency"), doc("minutes" to 4_294_967_326L))) {
            val cfg = base.withProfile(profile.change("serverSelection" to invalid))
            assertThrows(IllegalArgumentException::class.java) { cfg.checkStructure() }
        }
    }

    @Test fun backupCannotDisplayABlockWhileInstallingADifferentRoute() {
        val cfg = initial()
        val p = cfg.profiles.single()
        val rule = newRule().change("domains" to "example.test")
        val conflicts = listOf(
            p.change("Route" to "direct"),
            p.replace("rules", rule.change("Route" to "direct")),
            p.replace("rules", rule.change("Domains" to "other.test")),
        )
        for (candidate in conflicts) {
            val backup = TransferCatalog(cfg.withProfile(candidate)).exportSettings(password)
            assertThrows(IllegalArgumentException::class.java) { TransferCatalog.open(backup, password) }
        }
    }

    @Test fun anActiveRuleMustHaveAVisiblePlaceInItsProfile() {
        val source = initial()
        val rule = newRule().withRuleGroup("Unknown").change("ips" to "192.0.2.1")
        val profile = source.profiles.single().createRuleFolder("Office").replace("rules", rule)
        val backup = TransferCatalog(source.withProfile(profile)).exportSettings(password)
        assertThrows(IllegalArgumentException::class.java) { initial().restore(backup) }
    }
}
