package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

class BatchTest {
    private fun archive(vararg entries: Pair<String, String>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            entries.forEach { (name, value) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test fun importsConfigFilesFromArchivesAndStripsOnlyTheLeadingByteOrderMark() {
        val batch = ConfigBatch()
        val found = mutableMapOf<String, String>()
        fun collect(label: String, value: String) { found[label] = value }
        val archive = archive("etc/a.conf" to "\uFEFFfirst", "sub\\b.CONF" to "second", "image.png" to "ignore")
        batch.read("wg.ZIP", archive, ::collect)
        batch.read("c.conf", "\uFEFFthird\uFEFF".toByteArray(), ::collect)
        assertEquals(mapOf("a" to "first", "b" to "second", "c" to "third\uFEFF"), found)
    }

    @Test fun skippedFilesAreSubjectToTheSameExpandedSizeLimitAsConfigs() {
        for (name in listOf("huge.conf", "huge.txt")) {
            val archive = archive(name to "x".repeat(150_000), "next.conf" to "unreachable")
            assertThrows(InvalidSettings::class.java) {
                ConfigBatch().read("wg.zip", archive) { _, _ -> fail() }
            }
        }
    }

    @Test fun entryLimitAppliesAcrossSelectedArchivesEvenWhenSomeEntriesAreIgnored() {
        val batch = ConfigBatch()
        val files = Array(300) { "skip$it.txt" to "ignored" }
        batch.read("a.zip", archive(*files)) { _, _ -> fail() }
        assertThrows(InvalidSettings::class.java) {
            batch.read("b.zip", archive(*files, "server.conf" to "unreachable")) { _, _ -> fail() }
        }
    }
}
