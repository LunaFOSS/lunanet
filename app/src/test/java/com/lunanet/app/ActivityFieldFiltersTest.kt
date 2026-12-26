package com.lunanet.app

import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal class ActivityFieldFiltersTest {
    @Test fun recordedFieldsMatchEachSource() {
        assertEquals(listOf(HistoryField.TUNNEL, HistoryField.PROVIDER, HistoryField.NETWORK,
            HistoryField.PHASE, HistoryField.DAY), HistorySource.DAILY.exactFields())
        val fields = HistorySource.EVENTS.exactFields()
        assertTrue(HistoryField.IP in fields && HistoryField.DOMAIN in fields && HistoryField.PORT in fields)
        assertFalse(fields.any { it == HistoryField.APP || it == HistoryField.CATEGORY ||
            it == HistoryField.COUNTRY || it == HistoryField.ROW })
    }

    @Test fun recordedChoicesUseExactKeysEvenWhenTheLabelDiffers() = runBlocking {
        val entry = HistoryEntry("one", 1, network = "wifi", count = 5, domain = "cdn.sample.example")
        val rows = listOf(entry, entry.copy(id = "two", network = "mobile", count = 1),
            entry.copy(id = "three", network = "", count = 9, domain = ""))
        val networks = HistoryField.NETWORK.recordedValues(rows, emptyMap(), selected = "mobile")
        assertEquals(listOf(RecordedValue("mobile", "Mobile data", 1), RecordedValue("wifi", "Wi-Fi", 5),
            RecordedValue("", "Unknown", 9)), networks)
        val catalog = DomainCatalog.parse("sample.example\tadvertising\texample\tCompany name\tExample service\t-")
        val services = HistoryField.SERVICE.recordedValues(rows, emptyMap(), null, catalog)
        assertEquals(RecordedValue("Example service", "Example service", 6), services.first())
        val query = HistoryQuery(exact = mapOf(HistoryField.NETWORK to networks.first().raw,
            HistoryField.SERVICE to services.first().raw))
        assertEquals(listOf(rows[1]), query.run(rows, 100, ZoneOffset.UTC, catalog = catalog)!!.matching)
    }
}
