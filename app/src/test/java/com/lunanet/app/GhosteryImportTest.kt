package com.lunanet.app

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GhosteryImportTest {
    @get:Rule val folder = TemporaryFolder()

    private val pattern = """
        name: Example Service
        category: ads
        organization: publisher
        --- domains
        Stats.Example.
        metrics.example
        --- domains
        --- filters
        ||other.example/collect
        only-filter.example
        --- filters
    """.trimIndent()

    private val company = """
        name: Example Labs
        privacy_policy_url: https://publisher.example/privacy
        description: Reports
        | traffic.
        --- notes
        Former name: Other Labs
        --- notes
    """.trimIndent()

    private fun archive(vararg members: Pair<String, String>): File = folder.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { stream ->
            for ((path, source) in members) {
                stream.putNextEntry(ZipEntry("trackerdb-main/db/$path.eno"))
                stream.write(source.encodeToByteArray())
                stream.closeEntry()
            }
        }
    }

    private fun sample(service: String = pattern, owner: String = company) = archive(
        "patterns/test" to service, "organizations/publisher" to owner, "categories/ads" to "name: Advertising",
    )

    @Test fun literalDomainsJoinOwnersAndCategoriesIndependentOfZipOrder() {
        val results = readGhostery(sample())
        assertEquals(setOf("stats.example", "metrics.example"), results.keys)
        val info = TrackerInfo("Example Service", "Example Labs", "Advertising", "Reports traffic.",
            privacyPolicy = "https://publisher.example/privacy")
        assertEquals(info, results["metrics.example"])
        assertEquals(info, results["stats.example"])
    }

    @Test fun rejectsInvalidDataBeforePublishingAnyResults() {
        for (file in listOf(
            archive("unknown" to pattern),
            sample(pattern.replace("category: ads", "category: unknown")),
            sample(pattern.substringBefore("metrics.example")),
            sample(pattern.replace("Stats.Example.\nmetrics.example", "*.example\nsite.example/path")),
            sample(owner = "name: Example\ndescription: " + "x".repeat(65536)),
        )) assertThrows(IllegalArgumentException::class.java) { readGhostery(file) }
    }

    @Test fun zipReaderChecksDeclaredSizeAndCrcAgainstActualBytes() {
        withTrackerZip(sample()) { zip ->
            val entry = requireNotNull(zip.getEntry("trackerdb-main/db/patterns/test.eno"))
            assertThrows(IllegalArgumentException::class.java) {
                zip.readTrackerEntry(entry, 65536) { it.read() }
            }
            val badCrc = ZipEntry(entry).apply { crc = crc xor 1L }
            assertThrows(IllegalArgumentException::class.java) {
                zip.readTrackerEntry(badCrc, 65536) { it.readBytes() }
            }
            val short = ZipEntry(entry).apply { size-- }
            assertThrows(IllegalArgumentException::class.java) {
                zip.readTrackerEntry(short, 65536) { it.readBytes() }
            }
        }
    }
}
