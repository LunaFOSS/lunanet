package com.lunanet.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class MacVendorTest {
    @get:Rule val temp = TemporaryFolder()
    private val header = "Registry,Assignment,Organization Name,Organization Address\r\n"

    @Test fun mostSpecificAssignmentWinsAndLegacyMultipleOwnersStayVisible() {
        val csv = temp.newFile().apply {
            writeText(listOf(
                "MA-L,001122,\"Example, \"\"Lab\"\"\",Somewhere\r\nMA-L,001122,Other owner,",
                "MA-M,001122A,Medium,",
                "MA-S,001122ABC,Small,",
                "IAB,001122DEF,Older,\"One,\r\ntwo\"",
            ).joinToString("\r\n") { "\uFEFF" + header + it })
        }
        val index = MacVendorIndex(temp.newFile())
        index.install(csv, true) {}
        assertEquals(4, index.count())
        assertEquals("Small", index.lookup("00:11:22:ab:cd:ef")?.organization)
        assertEquals("Medium", index.lookup("0011.22a0.1234")?.organization)
        assertEquals("Older", index.lookup("00-11-22-DE-F1-23")?.organization)
        assertEquals("Example, \"Lab\"\nOther owner", index.lookup("00:11:22")?.organization)
        assertNull(index.lookup("00:11:23:AB:CD:EF"))
    }

    @Test fun localAndGroupAddressesNeverMatchEvenWithAListedPrefix() {
        val csv = temp.newFile().apply {
            writeText(header + "MA-L,021122,Local,\nMA-L,011122,Group,\nMA-L,001122,Public,")
        }
        val index = MacVendorIndex(temp.newFile())
        index.install(csv, false) {}
        for (mac in listOf("021122112233", "011122112233", "FFFFFFFFFFFF", "000000000000")) {
            assertNotNull(macCaution(mac))
            assertNull(index.lookup(mac))
        }
        for (mac in listOf("0:01:12:2", "001122:334455", "00:11-22", "00112g", "00112233334455"))
            assertNull(index.lookup(mac))
    }
}
