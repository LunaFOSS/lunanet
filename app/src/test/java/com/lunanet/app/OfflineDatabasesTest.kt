package com.lunanet.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OfflineDatabasesTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as NetApplication
    private val radar = DatabaseSource.RADAR
    private val via = DatabaseRoute("travel", 5L, "Travel")
    private val sample = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            for (region in listOf("CA", "GB")) {
                zip.putNextEntry(ZipEntry("tracker-radar-main/domains/$region/example.test.json"))
                zip.write("""{"domain":"example.test","owner":{"name":"$region owner"},
                    "prevalence":0.2,"cookies":0,"fingerprinting":0}""".encodeToByteArray())
                zip.closeEntry()
            }
            for (domain in listOf("example.test", "a.example.test", "z.example.test")) {
                zip.putNextEntry(ZipEntry("tracker-radar-main/domains/US/$domain.json"))
                zip.write("""{"domain":"$domain","owner":{"name":"Owner of $domain"},
                    "prevalence":0.1,"cookies":0.25,"fingerprinting":2}""".encodeToByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun OfflineDatabases.done() = runBlocking {
        withTimeout(10_000) { progress.first { it?.active == false }!! }
    }

    @Test fun onlyEligibleActiveRoutesCanBePreselected() {
        val profile = doc("route" to "travel", "enabled" to JSONArray(listOf("travel", "private")))
        val menu = doc("Epoch" to 5L, "Default" to "travel", "Routes" to JSONArray(listOf(
            doc("ID" to "direct", "Name" to "Direct", "Registration" to true),
            doc("ID" to "other", "Name" to "Inactive", "Registration" to true),
            doc("ID" to "travel", "Name" to "Travel", "Registration" to true),
            doc("ID" to "private", "Name" to "Private devices", "Registration" to false))))
        assertEquals(DownloadChoices(5L, mapOf("travel" to "Travel"), "travel"),
            downloadChoices(menu, profile.change("noDirect" to true)))
        val changed = downloadChoices(menu, profile.change("enabled" to JSONArray()))
        assertEquals(setOf("direct"), changed.names.keys)
        assertEquals("", changed.preferred)
        assertEquals("", downloadChoices(menu.change("Default" to "direct"), profile).preferred)

        val publishers = PublisherRoutes(mapOf(
            DatabaseSource.COUNTRY.host to DownloadChoices(7L, emptyMap(), ""),
            DatabaseSource.MAC.host to DownloadChoices(8L, mapOf("travel" to "Travel"), "travel"),
            DatabaseSource.RADAR.host to DownloadChoices(8L, mapOf("direct" to "Direct"), ""),
        ))
        assertEquals(setOf("travel", "direct"), publishers.names.keys)
        assertEquals("travel", publishers.preferred)
        assertEquals(8L, publishers.route(DatabaseSource.MAC, "travel")?.epoch)
        assertNull(publishers.route(DatabaseSource.COUNTRY, "travel"))
        assertNull(publishers.route(DatabaseSource.RADAR, "travel"))
    }

    @Test fun incompletePublisherUpdateKeepsImportedVendorFilesAndRemovalClearsThem() {
        val header = "Registry,Assignment,Organization Name,Organization Address\n"
        val large = header + "MA-L,001122,Example,"
        val small = header + "MA-S,001122ABC,Example Labs,"
        val db = OfflineDatabases(app) { _, _, _, file, _ ->
            file.writeText(large)
            ""
        }
        val source = DatabaseSource.MAC
        db.importVendorFiles(listOf(large, small).map { text -> { text.byteInputStream() } })
        assertFalse(db.done().failed)
        assertTrue(db.inspect(source).installed)
        db.download(source, via)
        assertTrue(db.done().failed)
        db.importFile(source) { (header + "MA-M,xxxxxxx,Bad,").byteInputStream() }
        assertTrue(db.done().failed)
        val index = MacVendorIndex(source.file(app.noBackupFilesDir))
        assertEquals("Example Labs", index.lookup("001122ABCDEF")?.organization)
        db.remove(source)
        assertFalse(db.done().failed)
        assertFalse(db.inspect(source).installed)
    }

    @Test fun vendorLookupFollowsEditsWithoutAConnection() {
        ui.awaitText("Tools")
        val csv = "Registry,Assignment,Organization Name,Organization Address\nMA-L,001122,Example Labs,"
        app.databases.importFile(DatabaseSource.MAC) { csv.byteInputStream() }
        assertFalse(app.databases.done().failed)
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("MAC vendor lookup").performScrollTo().performClick()
        val field = ui.onNodeWithText("MAC address or prefix")
        field.performTextReplacement("00:11:22:33:44:55")
        ui.awaitText("Example Labs")
        ui.preview("mac-vendor", isDialog())
        field.performTextReplacement("02:11:22:33:44:55")
        ui.onNodeWithText("Example Labs").assertDoesNotExist()
        ui.awaitText("Locally administered", substring = true)
        ui.onNodeWithText("Open offline databases").performScrollTo().performClick()
        ui.awaitText("MAC vendors")
    }

    @Test fun downloadAndImportValidateBeforeReplacingAndDeleteSourceZip() {
        val versions = mutableListOf<String>()
        val db = OfflineDatabases(app) { route, source, token, file, version ->
            versions.add(version)
            assertEquals(via, route)
            assertEquals(radar, source)
            assertTrue(token.isNotBlank())
            file.writeBytes(sample)
            "a".repeat(64)
        }
        db.download(radar, via)
        assertFalse(db.done().failed)
        assertTrue(db.inspect(radar).installed)
        db.download(radar, via)
        assertFalse(db.done().failed)
        assertEquals(listOf("", "a".repeat(64)), versions)
        val index = radar.trackerIndex(app.noBackupFilesDir)
        assertEquals(3, index.edition().count)
        assertEquals("z.example.test", index.lookup("sub.Z.EXAMPLE.test.")?.first)
        assertEquals("a.example.test", index.lookup("sub.a.example.test")?.first)
        assertEquals("example.test", index.lookup("sub.example.test")?.first)
        assertNull(index.lookup("badexample.test"))
        db.importFile(radar) { byteArrayOf(1, 2, 3).inputStream() }
        assertTrue(db.done().failed)
        assertEquals(3, index.edition().count)
        assertFalse(File(app.cacheDir, "database-transfer.part").exists())
        db.remove(radar)
        assertFalse(db.done().failed)
        assertNull(index.lookup("example.test"))
    }

    @Test fun updatesKeepRegionalSelectionAndFetchUnchangedArchivesForNewRegions() {
        val versions = mutableListOf<String>()
        val version = "a".repeat(64)
        val db = OfflineDatabases(app) { _, _, _, file, previous ->
            versions.add(previous)
            file.writeBytes(sample)
            version
        }
        db.download(radar, via)
        assertFalse(db.done().failed)
        assertEquals(setOf("US"), db.inspect(radar).regions)
        val selected = setOf("GB", "CA")
        db.download(radar, via, selected)
        assertFalse(db.done().failed)
        db.download(radar, via)
        assertFalse(db.done().failed)
        val index = radar.trackerIndex(app.noBackupFilesDir)
        assertEquals(selected, db.inspect(radar).regions)
        assertEquals(1, index.edition().count)
        assertEquals("GB owner", index.radarMatches("sub.example.test").getValue("GB").second.owner)
        db.importFile(radar, setOf("US", "DE")) { sample.inputStream() }
        val rejected = db.done()
        assertTrue(rejected.failed && rejected.message.contains("Germany"))
        assertEquals(selected, db.inspect(radar).regions)
        assertEquals(version, index.edition().version)
        db.keepRadarRegions(setOf("CA"))
        assertFalse(db.done().failed)
        assertEquals(setOf("CA"), db.inspect(radar).regions)
        db.download(radar, via)
        assertFalse(db.done().failed)
        assertEquals(listOf("", "", version, version), versions)
        assertEquals(setOf("CA"), index.radarMatches("example.test").keys)
    }

    @Test fun pickSamplesForManualImportAndRemoveOneOffline() {
        ui.awaitText("Tools")
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Offline databases").performScrollTo().performClick()
        ui.awaitText("Choose regions")
        ui.onNodeWithContentDescription("Manage ${radar.title}").performScrollTo().performClick()
        ui.onNodeWithText("Import file").performClick()
        ui.awaitText("Tracker Radar regions")
        fun sampleRow(code: String) = ui.onNode(hasText(countryLabel(code)) and isToggleable())
        sampleRow("US").assertIsOn()
        ui.onNodeWithText("Select all").performClick()
        for (code in radarRegions) sampleRow(code).assertIsOn()
        ui.onNodeWithText("Clear all").performClick()
        ui.onNodeWithText("Choose ZIP").assertIsNotEnabled()
        sampleRow("CA").performScrollTo().performClick()
        sampleRow("GB").performScrollTo().performClick()
        ui.onNodeWithText("Choose ZIP").performClick()
        val request = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
        val uri = Uri.parse("content://test/regions.zip")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { sample.inputStream() }
        ui.runOnUiThread {
            assertTrue(ui.activity.activityResultRegistry.dispatchResult(request.requestCode,
                Activity.RESULT_OK, Intent().setData(uri)))
        }
        ui.awaitText("Website samples")
        assertEquals(setOf("GB", "CA"), app.databases.inspect(radar).regions)
        ui.onNodeWithText("Website samples").performScrollTo().performClick()
        ui.awaitText("Tracker Radar regions")
        sampleRow("US").assertIsOff()
        sampleRow("CA").assertIsOn()
        sampleRow("GB").assertIsOn()
        ui.preview("radar-regions", dialogWithText("Tracker Radar regions"))
        sampleRow("GB").performScrollTo().performClick()
        ui.onNodeWithText("Remove unselected regions").performClick()
        ui.awaitText("Remove website samples for United Kingdom?")
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(setOf("GB", "CA"), app.databases.inspect(radar).regions)
        ui.onNodeWithText("Remove unselected regions").performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.awaitText("Regions updated")
        ui.awaitText(countryLabel("CA"))
        assertEquals(setOf("CA"), app.databases.inspect(radar).regions)
    }

    @Test fun cancelBeforeOrDuringFetchLeavesInstalledDataAndAllowsTheNextJob() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val db = OfflineDatabases(app) { _, _, _, file, _ ->
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            file.writeBytes(sample)
            ""
        }
        db.download(radar, via)
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        db.cancel()
        release.countDown()
        assertEquals("Canceled", db.done().message)
        assertFalse(db.inspect(radar).installed)
        repeat(4) {
            db.download(radar, via)
            db.cancel()
            db.done()
        }
        db.importFile(radar) { sample.inputStream() }
        assertFalse(db.done().failed)
        assertEquals(3, radar.trackerIndex(app.noBackupFilesDir).edition().count)
    }

    @Test fun importAddsAnOfflineReportAndRemovalRequiresConfirmation() {
        ui.awaitText("Tools")
        app.databases.importFile(radar) { sample.inputStream() }
        assertFalse(app.databases.done().failed)
        ui.onNodeWithText("Tools").performClick()
        ui.onNodeWithText("Domain & IP lookup").performClick()
        ui.onNodeWithText("Overview").performClick()
        ui.onNodeWithText("Domain or IP address").performTextInput("sub.z.example.test")
        ui.awaitText(radar.title)
        ui.onNodeWithText(radar.title).performScrollTo().performClick()
        ui.onNodeWithText("Possible (2/3)").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("10%").assertExists()
        ui.onNodeWithText("25%").assertExists()
        ui.preview("tracker-radar", isDialog())
        ui.onNodeWithContentDescription("Close").performClick()
        ui.onNodeWithText("Offline databases").performScrollTo().performClick()
        ui.awaitText("3 domains", substring = true)
        ui.onNodeWithContentDescription("Manage ${radar.title}").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.awaitText("Remove ${radar.title}?")
        ui.onNodeWithText("Cancel").performClick()
        assertTrue(app.databases.inspect(radar).installed)
        ui.onNodeWithContentDescription("Manage ${radar.title}").performScrollTo().performClick()
        ui.onNodeWithText("Remove").performClick()
        ui.awaitText("Remove ${radar.title}?")
        ui.onNodeWithText("Remove").performClick()
        ui.awaitText("Removed")
        assertFalse(app.databases.inspect(radar).installed)
    }
}
