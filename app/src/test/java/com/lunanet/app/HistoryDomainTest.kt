package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class HistoryDomainTest {
    private val catalog = DomainCatalog.parse(listOf(
        "metrics.example\tmobile_analytics\tatlas\tAtlas\tAtlas Metrics\t-",
        "ads.example\tadvertising\tatlas\tAtlas\tAtlas Ads\t-",
        "images.example\tcdn\timages\tImages\tImage Delivery\t-",
    ).joinToString("\n"))
    private val now = 100_000_000L
    private val event = HistoryEntry("web", now, app = "app.reader", network = "wifi", status = "closed",
        domain = "api.metrics.example", visibility = "tls", up = 10, down = 30)
    private val lookup = event.copy(id = "lookup", domain = "metrics.example", dns = true, visibility = "query")
    private val ad = event.copy(id = "ad", domain = "ads.example", visibility = "inferred",
        status = "blocked", blocked = 1, up = 0, down = 0)
    private val image = event.copy(id = "image", domain = "images.example")
    private val analytics = requireNotNull(catalog.lookup(event.domain)).category.title
    private val advertising = requireNotNull(catalog.lookup(ad.domain)).category.title

    private fun HistoryQuery.results(vararg rows: HistoryEntry) =
        requireNotNull(run(rows.toList(), now, ZoneOffset.UTC, catalog = catalog))

    @Test fun `company totals and service drill down retain both periods and name evidence`() {
        val earlier = ad.copy(id = "earlier", time = now - 86_400_000L)
        val rows = arrayOf(event, lookup, ad, earlier, image)
        val query = HistoryQuery(HistoryPeriod.TODAY, group = HistoryField.COMPANY, compare = true)
        val company = query.results(*rows).groups.single { it.name == "Atlas" }
        assertEquals(3, company.summary.count)
        assertEquals(80L, company.summary.up + company.summary.down)
        assertEquals(1, company.summary.lookups)
        assertEquals(1, company.summary.blocked)
        assertEquals(1, company.summary.inferred)
        assertEquals(1, company.previous?.inferred)
        val services = query.drillDown(company.name).copy(group = HistoryField.SERVICE)
        assertEquals(setOf("Atlas Metrics", "Atlas Ads"), services.results(*rows).groups.map { it.name }.toSet())
        val records = services.drillDown("Atlas Metrics").results(*rows)
        assertEquals(listOf(event, lookup), records.matching)
        assertEquals(0, records.prior?.count)
    }

    @Test fun `related category can be expanded then narrowed without losing other filters`() {
        val mobile = event.copy(id = "mobile", network = "mobile")
        val rows = arrayOf(event, ad, image, mobile)
        val related = HistoryQuery(filters = setOf(HistoryFilter.WIFI), exact = mapOf(HistoryField.CATEGORY to analytics))
        assertEquals(listOf(event), related.results(*rows).matching)
        val combined = related.withCategories(related.selectedCategories + advertising).copy(group = HistoryField.CATEGORY)
        assertEquals(setOf(analytics, advertising), combined.results(*rows).groups.map { it.name }.toSet())
        assertEquals(listOf(ad), combined.drillDown(advertising).results(*rows).matching)
        assertEquals(listOf(event, ad, image), combined.withCategories(emptySet()).results(*rows).matching)
    }

    @Test fun `names outside the catalog stay separate from events without a name`() {
        val other = event.copy(id = "other", domain = "unlisted.example")
        val unnamed = event.copy(id = "ip", domain = "", ip = "192.0.2.3")
        for (field in listOf(HistoryField.CATEGORY, HistoryField.COMPANY, HistoryField.SERVICE)) {
            val query = HistoryQuery(group = field)
            val rows = arrayOf(other, unnamed, event)
            assertEquals(3, query.results(*rows).groups.size)
            assertEquals(listOf(other), query.drillDown("Unclassified").results(*rows).matching)
            assertEquals(listOf(unnamed), query.drillDown("").results(*rows).matching)
        }
    }

    @Test fun `tracking report follows live filters from apps through services to events`() {
        val mail = event.copy(id = "mail", app = "app.mail")
        val rows = arrayOf(event, ad, image, mail, event.copy(id = "ignored", app = "app.hidden"),
            event.copy(id = "mobile", network = "mobile"), event.copy(id = "outside", time = now - 86_400_000L))
        val report = HistoryQuery(HistoryPeriod.HOUR, filters = setOf(HistoryFilter.WIFI))
            .withApps(setOf("app.hidden"), exclude = true).trackersByApp()
        val apps = report.results(*rows)
        assertEquals(listOf("app.reader", "app.mail"), apps.groups.map { it.name })
        assertEquals(3, apps.total.count)
        val services = report.drillDown("app.reader")
        assertEquals(setOf("Atlas Metrics", "Atlas Ads"), services.results(*rows).groups.map { it.name }.toSet())
        val metrics = services.drillDown("Atlas Metrics")
        assertEquals(listOf(event), metrics.results(*rows).matching)
        assertEquals(listOf(event, lookup), metrics.results(*rows, lookup).matching)
        assertEquals(listOf(lookup), metrics.withKind(HistoryFilter.DNS).results(*rows, lookup).matching)
    }
}
