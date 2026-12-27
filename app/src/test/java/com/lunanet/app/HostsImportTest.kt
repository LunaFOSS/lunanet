package com.lunanet.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HostsImportTest {
    @Test fun aliasesAndBlocksSurviveImportAsExactDnsOnlyRules() {
        val file = parseHosts("\uFEFF# Example\r\n" + """
            127.0.0.1 localhost
            ff02::1 ip6-allnodes
            192.168.1.7 NAS.Home. files.home # same machine
            fd00::7 files.home nas.home
            fd00:0:0:0:0:0:0:7 nas.home
            0.0.0.0 ads.example
            127.0.0.2 redirect.example
            :: ads.example
            ::1 redirect.example
        """.trimIndent())
        val original = initial().profiles.single().change("route" to "direct")
        val profile = file.applyTo(original, "Lab", first = false, enabled = true)
        val rules = profile.rows("rules")
        assertEquals(2, file.skipped)
        assertEquals(2, file.blocks)
        assertEquals(2, rules.size)
        assertEquals(listOf("Lab"), profile.ruleFolderNames())
        assertTrue(rules.all { it.ruleGroup == "Lab" && it.text("route").isEmpty() })
        assertEquals(listOf("192.168.1.7", "fd00::7"), ruleItems(rules.first().text("answer")))
        fun trace(name: String, dns: Boolean = true) = Native.request("trace", doc(
            "settings" to doc("profile" to profile), "packet" to doc("domain" to name, "query" to dns,
                "protocol" to "udp", "port" to if (dns) 53 else 443)))
        assertEquals("answer", trace("files.home").text("dnsRoute"))
        assertEquals("answer", trace("nas.home").text("dnsRoute"))
        assertEquals("direct", trace("sub.nas.home").text("dnsRoute"))
        assertEquals("block", trace("redirect.example").text("dnsRoute"))
        assertEquals("direct", trace("redirect.example", dns = false).getJSONObject("decision").text("Route"))
    }

    @Test fun conflictsAndBadInputStopTheWholeImportAndIdentifyTheLine() {
        for (entry in listOf("0.0.0.0 HOST", "::1 host", "bad.ip host", "10.111.0.2 other",
            "192.0.2.2 *.other", "192.0.2.2 =other", "192.0.2.2 other,any", "192.0.2.2")) {
            val error = assertThrows(InvalidSettings::class.java) { parseHosts("# hosts\n192.0.2.1 host\n$entry") }
            assertTrue(error.message.orEmpty().contains("Line 3"))
        }
        assertThrows(InvalidSettings::class.java) { parseHosts("127.0.0.1 block\n192.0.2.3 block") }
        assertThrows(InvalidSettings::class.java) { parseHosts((1..9).joinToString("\n") { "192.0.2.$it host" }) }
        assertThrows(InvalidSettings::class.java) { parseHosts("# comment\n::1 localhost") }
    }

    @Test fun importKeepsExistingRulesAndHonorsTheChosenPriorityAndState() {
        val rule = newRule().change("domains" to "=files.home", "route" to "", "dns" to "direct")
        val original = initial().profiles.single().saveRule(rule, first = true)
        val file = parseHosts("192.0.2.20 files.home")
        val first = file.applyTo(original, "", first = true, enabled = true).rows("rules")
        val last = file.applyTo(original, "", first = false, enabled = false).rows("rules")
        assertSame(rule, first.last())
        assertSame(rule, last.first())
        assertTrue(first.first().optBoolean("enabled"))
        assertFalse(last.last().optBoolean("enabled"))
        assertSame(rule, original.rows("rules").single())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h640dp-night")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HostsImportScreenTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun filePickerOnlyPreviewsUntilTheUserCommitsAllRules() {
        ui.awaitText("Rules")
        val app = ui.activity.application as NetApplication
        app.vault.useTestKey()
        val before = requireNotNull(app.settings.value)
        ui.onNodeWithText("Rules").performClick()
        ui.onNodeWithText("Add rule").performClick()
        ui.onNodeWithText("Import a hosts file").performScrollTo().performClick()
        ui.onNodeWithText("Choose a file").performClick()
        val request = requireNotNull(shadowOf(ui.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
        val uri = Uri.parse("content://test/hosts")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            "192.0.2.10 nas.home files.home\n0.0.0.0 ads.example".byteInputStream()
        }
        val activity = ui.activity
        ui.runOnUiThread {
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                Activity.RESULT_OK, Intent().setData(uri)))
        }
        ui.awaitText("Import 2 rules")
        assertSame(before, app.settings.value)
        ui.onNodeWithText("2 local answers · 1 DNS block").assertExists()
        ui.preview("hosts-import", isDialog())
        ui.onNodeWithText("Import 2 rules").performScrollTo().performClick()
        ui.awaitDialogsClosed()
        val saved = requireNotNull(app.settings.value).profile(doc()).rows("rules")
        assertEquals(listOf("answer", "block"), saved.map { it.text("dns") })
    }
}
