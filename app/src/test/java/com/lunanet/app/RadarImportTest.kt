package com.lunanet.app

import java.io.File
import java.io.InterruptedIOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RadarImportTest {
    @get:Rule val directory = TemporaryFolder()

    private val path = "tracker-radar-main/domains/US/test.example.json"
    private val row = """
        {
          "domain":"test.example",
          "owner":{"name":"Test Company","displayName":"Test","privacyPolicy":"https://policy.example/legal"},
          "prevalence":0.125, "cookies":0.002, "fingerprinting":2,
          "resources":[{"cookies":1,"fingerprinting":3,"prevalence":1,"types":{"script":10}}],
          "categories":["Advertising","Analytics"]
        }
    """.trimIndent()

    private fun archive(vararg files: Pair<String, String>): File = directory.newFile().apply {
        ZipOutputStream(outputStream()).use { zip ->
            zip.setComment("test revision")
            for ((name, contents) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.encodeToByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test fun importsRegionalDomainMetricsAndIgnoresResourceMetricsOtherRegionsAndIpLiterals() {
        val result = readRadar(archive(
            path.replace("/US/", "/GB/") to row.replace("0.125", "0.7"),
            path to row,
            path.replace("test.example", "192.0.2.1") to row.replace("test.example", "192.0.2.1"),
            "tracker-radar-main/build-data/generated/domain_summary.json" to "{}",
        ), setOf("US")).getValue("US")
        assertEquals(setOf("test.example"), result.keys)
        assertEquals(TrackerInfo(owner = "Test Company", category = "Advertising, Analytics", prevalence = 0.125,
            fingerprinting = 2, cookies = 0.002, privacyPolicy = "https://policy.example/legal"),
            result.getValue("test.example"))
    }

    @Test fun manualZipAllowsBareDomainsFolderAndDropsUnsafePolicyLinks() {
        val edited = row.replace("https://policy.example/legal", "javascript:alert(1)")
            .replace("0.125", "0").replace("0.002", "0")
        val result = readRadar(archive("domains/US/test.example.json" to edited), setOf("US")).getValue("US")
        val record = result.getValue("test.example")
        assertEquals("", record.privacyPolicy)
        assertEquals(0.0, record.prevalence)
        assertEquals(0.0, record.cookies)
    }

    @Test fun keepsSelectedSamplesDistinctAndSkipsInvalidUnselectedRecords() {
        val zip = archive(
            path to "invalid",
            path.replace("/US/", "/GB/") to row,
            path.replace("/US/", "/DE/") to row.replace("0.125", "0.75").replace("Test Company", "German Co"),
            path.replace("/US/test.", "/GB/other.") to row.replace("test.example", "other.example"),
        )
        val updates = mutableListOf<String>()
        val selected = setOf("GB", "DE")
        val data = readRadar(zip, selected) { updates.add(it) }
        assertEquals(selected, data.keys)
        assertEquals(selected.size, updates.size)
        assertEquals(selected, updates.toSet())
        assertEquals(0.125, data.getValue("GB").getValue("test.example").prevalence)
        assertEquals(0.75, data.getValue("DE").getValue("test.example").prevalence)
        assertEquals("German Co", data.getValue("DE").getValue("test.example").owner)
        assertTrue("other.example" in data.getValue("GB"))
        assertFalse("other.example" in data.getValue("DE"))
        assertThrows(Exception::class.java) { readRadar(zip, selected + "US") }
    }

    @Test fun rejectsEmptyUnsupportedMissingOrMixedEditionSelections() {
        val canadian = path.replace("/US/", "/CA/")
        val zip = archive(path to row, path.replace("/US/", "/XX/") to row)
        for (selection in listOf(emptySet(), setOf("XX"), setOf("US", "XX"), setOf("US", "CA"))) {
            assertThrows(IllegalArgumentException::class.java) { readRadar(zip, selection) }
        }
        for (invalid in listOf(
            archive(path to row, canadian.replace("test.example", "192.0.2.1") to row),
            archive(path to row, canadian.replace("tracker-radar-main", "other") to row),
            archive(path to row, canadian to row, canadian.replace("test.example", "TEST.EXAMPLE") to row),
        )) assertThrows(IllegalArgumentException::class.java) { readRadar(invalid, setOf("US", "CA")) }
    }

    @Test fun interruptionStopsImportBeforeReadingMoreRegions() {
        val zip = archive(path to row, path.replace("/US/", "/FR/") to row)
        val progress = mutableListOf<String>()
        try {
            assertThrows(InterruptedIOException::class.java) {
                readRadar(zip, setOf("US", "FR")) {
                    progress.add(it)
                    Thread.currentThread().interrupt()
                }
            }
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, progress.size)
    }

    @Test fun rejectsWrongArchiveContradictoryRecordsAndMalformedOrOversizedJson() {
        for (bad in listOf(
            archive("trackers.json" to row),
            archive(path.replace("/US/", "/CA/") to row),
            archive(path to row, path.replace("test.example", "TEST.EXAMPLE") to row),
            archive(path to row, "other/domains/US/second.example.json" to row.replace("test.example", "second.example")),
            archive(path to row.replace("test.example", "wrong.example")),
            archive(path to row.replace("0.125", "1.25")),
            archive(path to row.replace("0.002", "-1")),
            archive(path to row.replace(":2,", ":4,")),
            archive(path to "{}"),
            archive(path to row.dropLast(1)),
            archive(path to (row + "{}")),
            archive(path to row.replace("Analytics", "a".repeat(1 shl 20))),
            archive(path to row.replace("\"script\":10", "\"script\":" + "[".repeat(70) + "]".repeat(70))),
        )) assertThrows(Exception::class.java) { readRadar(bad, setOf("US")) }
    }

    @Test fun rejectsTruncatedZipBeforeParsing() {
        val file = archive(path to row)
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertThrows(Exception::class.java) { readRadar(file, setOf("US")) }
    }
}
