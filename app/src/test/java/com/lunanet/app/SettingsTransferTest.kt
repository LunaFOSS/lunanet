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

    @Test fun anActiveRuleMustHaveAVisiblePlaceInItsProfile() {
        val source = initial()
        val rule = newRule().withRuleGroup("Unknown").change("ips" to "192.0.2.1")
        val profile = source.profiles.single().createRuleFolder("Office").replace("rules", rule)
        val backup = TransferCatalog(source.withProfile(profile)).exportSettings(password)
        assertThrows(IllegalArgumentException::class.java) { initial().restore(backup) }
    }
}
