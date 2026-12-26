package com.lunanet.app

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RadarIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "radar.index")
    private val index get() = TrackerIndex(file, "radar")
    private val parent = TrackerInfo(owner = "Publisher", category = "Analytics",
        prevalence = 0.3, cookies = 0.0, fingerprinting = 1)
    private val other = parent.copy(owner = "Éditeur", prevalence = 0.5, cookies = 0.125)
    private val child = TrackerInfo(owner = "Büro 🌙", category = "Advertising, Analytics",
        description = "Regional report", prevalence = 0.0625, cookies = 0.03125, fingerprinting = 3,
        privacyPolicy = "https://publisher.example/policy")
    private val samples = mapOf(
        "GB" to mapOf("site.example" to other, "ads.site.example" to child),
        "US" to mapOf("site.example" to parent, "only-us.example" to parent),
        "AU" to mapOf("cdn.ads.site.example" to other),
    )

    @Test fun eachSampleUsesItsOwnLongestMatchForReportsAndActivityFilters() {
        index.installRadar(samples, "edition") {}
        assertEquals(TrackerEdition("edition", 4, mapOf("US" to 2, "GB" to 2, "AU" to 1)), index.edition())
        val host = " sub.CDN.ADS.site.example. "
        val matches = mapOf(
            "US" to ("site.example" to parent),
            "GB" to ("ads.site.example" to child),
            "AU" to ("cdn.ads.site.example" to other),
        )
        assertEquals(matches, index.radarMatches(host))
        val filter = index.radarForFiltering()
        assertEquals(matches.mapValues { it.value.second.copy(description = "", prevalence = null, privacyPolicy = "") },
            filter(host))
        assertEquals(setOf("US"), filter("sub.only-us.example")?.keys)
        assertNull(filter("fakesite.example"))
        assertTrue(index.radarMatches("fakesite.example").isEmpty())
    }

    @Test fun keepingOnlyOneNonUsSamplePreservesItsMetricsDetailsAndEdition() {
        index.installRadar(samples, "edition") {}
        val first = index.radarForFiltering()
        index.retainRadar(setOf("AU", "GB")) {}
        assertEquals(TrackerEdition("edition", 3, mapOf("GB" to 2, "AU" to 1)), index.edition())
        assertTrue(index.radarMatches("only-us.example").isEmpty())
        index.retainRadar(setOf("GB")) {}
        assertEquals(TrackerEdition("edition", 2, mapOf("GB" to 2)), index.edition())
        assertEquals(mapOf("GB" to ("ads.site.example" to child)), index.radarMatches("cdn.ads.site.example"))
        assertEquals(mapOf("GB" to ("site.example" to other)), index.radarMatches("site.example"))
        assertEquals(setOf("GB"), index.radarForFiltering()("site.example")?.keys)
        assertEquals(setOf("US", "GB"), first("site.example")?.keys)
    }

    @Test fun canceledOrInvalidLocalRewriteLeavesTheInstalledSamplesIntact() {
        index.installRadar(samples, "saved") {}
        val original = file.readBytes()
        assertThrows(CancellationException::class.java) {
            index.retainRadar(setOf("US")) { throw CancellationException() }
        }
        assertArrayEquals(original, file.readBytes())
        assertFalse(File(folder.root, "radar.index.part").exists())
        for (regions in listOf(emptySet(), setOf("US", "FR"))) {
            assertThrows(IllegalArgumentException::class.java) { index.retainRadar(regions) {} }
            assertArrayEquals(original, file.readBytes())
        }
        index.retainRadar(setOf("US")) {}
        assertEquals(TrackerEdition("saved", 2, mapOf("US" to 2)), index.edition())
        assertEquals(mapOf("US" to ("site.example" to parent)), index.radarMatches("ads.site.example"))
    }

    @Test fun malformedRegionalHeadersAreRejectedBeforeLookupOrRewrite() {
        index.installRadar(samples) {}
        val original = file.readBytes()
        fun corrupt(edit: RandomAccessFile.() -> Unit) {
            file.writeBytes(original)
            RandomAccessFile(file, "rw").use { stream ->
                stream.readUTF() // Format
                stream.readUTF() // Publisher revision
                stream.edit()
            }
            assertThrows(IllegalArgumentException::class.java) { index.radarMatches("site.example") }
            assertThrows(IllegalArgumentException::class.java) { index.radarForFiltering() }
            assertThrows(IllegalArgumentException::class.java) { index.retainRadar(setOf("GB")) {} }
        }
        corrupt { writeInt(6) } // More distinct domains than rows
        corrupt { readInt(); writeInt(0) }
        corrupt { readInt(); readInt(); writeUTF("XX") }
        corrupt { readInt(); readInt(); readUTF(); writeInt(0) }
        corrupt {
            readInt()
            readInt()
            val first = readUTF()
            readInt()
            writeUTF(first)
        }
    }
}
