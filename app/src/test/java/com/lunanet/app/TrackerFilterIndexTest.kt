package com.lunanet.app

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrackerFilterIndexTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "source.index")
    private val index get() = TrackerIndex(file, "source")

    @Test fun filterLookupUsesLongestSuffixAndOnlySearchableFieldsFromTheLoadedEdition() {
        val parent = TrackerInfo("Analytics", "München 🌙", "Traffic", "Long report", 0.6, 0, 0.0,
            "https://example.test/policy")
        val child = TrackerInfo(owner = "Labs", category = "Ads", fingerprinting = 3, cookies = 0.25)
        val entries = mapOf("a.example.test" to child, "example.test" to parent, "other.test" to TrackerInfo())
        index.install(entries, "revision") {}
        val find = index.forFiltering()
        index.install(mapOf("example.test" to TrackerInfo(owner = "Replacement"))) {}
        assertEquals("Replacement", index.forFiltering()("example.test")?.owner)
        assertTrue(file.delete())
        assertEquals(parent.copy(description = "", prevalence = null, privacyPolicy = ""), find(" Example.Test. "))
        assertEquals(child, find("cdn.A.EXAMPLE.test"))
        assertEquals(child, find("a.example.test"))
        assertEquals(TrackerInfo(), find("x.other.test"))
        for (name in listOf("fakeexample.test", "bad..example.test", "", "192.0.2.1")) assertNull(find(name))
    }

    @Test fun loadRejectsMissingWrongTruncatedAndCorruptIndexes() {
        assertThrows(FileNotFoundException::class.java) { index.forFiltering() }
        index.install(mapOf("a.test" to TrackerInfo(), "b.test" to TrackerInfo())) {}
        assertThrows(IllegalArgumentException::class.java) { TrackerIndex(file, "other").forFiltering() }
        RandomAccessFile(file, "rw").use { stream ->
            stream.readUTF()
            stream.readUTF()
            stream.readInt()
            val table = stream.filePointer
            val start = stream.readInt()
            stream.seek(table + 4)
            stream.writeInt(start)
        }
        assertThrows(IllegalArgumentException::class.java) { index.forFiltering() }
        index.install(mapOf("a.test" to TrackerInfo())) {}
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 1) }
        assertThrows(IOException::class.java) { index.forFiltering() }
    }

    @Test fun interruptedLoadDoesNotAffectTheNextQuery() {
        index.install(mapOf("a.test" to TrackerInfo(owner = "Example"))) {}
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { index.forFiltering() }
        } finally {
            Thread.interrupted()
        }
        assertEquals("Example", index.forFiltering()("a.test")?.owner)
    }
}
