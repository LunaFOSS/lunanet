package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

internal val RuleList.examples: List<Pair<String, String>> get() = when (this) {
    RuleList.IPS -> listOf(
        "192.168.1.20" to "Just this address.",
        "192.168.0.0/16" to "All addresses starting with 192.168. Use this subnet for 192.168.*.*",
        "192.168.1.0/24" to "Only 192.168.1.0 through 192.168.1.255. A larger number after the slash narrows the range.",
        "192.168.1.5-192.168.1.9" to "Five addresses, including both ends. Leave out spaces around the dash.",
        "local" to "Private and link-local IPv4 and IPv6 addresses, including private networks behind a VPN.",
        "public" to "Internet addresses (global unicast). Excludes local and Tailscale ranges.",
        "2001:db8::1" to "One IPv6 address. Ranges also work with two IPv6 addresses.",
        "2001:db8:1::/48" to "An IPv6 subnet. The first 48 bits must match (CIDR).",
    )
    RuleList.SITES -> listOf(
        "example.org" to "The site itself and all its subdomains, including mail.example.org.",
        "*.example.org" to "Subdomains at any depth. Leaves example.org itself out.",
        "=nas" to "Only this exact name. Use =mail.example.org for a full name without subdomains.",
        ".example.org" to "Same as example.org, including the site itself.",
    )
    RuleList.PORTS -> listOf(
        "443" to "One destination port. Valid ports run from 1 to 65535.",
        "8000-8080" to "Every port from 8000 through 8080. Put the lower number first and skip spaces around the dash.",
    )
    RuleList.APPS -> listOf(
        "com.example.reader" to "The app with this exact Android package name. Find yours under Choose apps → Show package names.",
        "?" to "Connections where Android can’t identify the app.",
    )
}

@Composable
private fun Example(value: String, meaning: String) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SelectionContainer {
            Text(value, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary)
        }
        Caption(meaning)
    }
}

@Composable
internal fun RuleListHelp(kind: RuleList) {
    HelpButton(kind.helpTitle) {
        for ((value, meaning) in kind.examples) Example(value, meaning)
        if (kind == RuleList.SITES) {
            Caption("Enter just the name. Leave out https://, ports and page paths.")
            Caption("Luna checks DNS and the start of a new connection. A hidden name or a reused connection can prevent a match.")
        }
        if (kind == RuleList.PORTS) Caption("Use Protocol to limit the rule to TCP or UDP.")
        Caption("Separate entries with commas, spaces or new lines. Any entry in this list can match.")
    }
}

@Composable
internal fun TimeFormatHelp() {
    HelpButton("Time format") {
        Example("09:00-17:00", "Starts at 9 am and stops at 5 pm.")
        Example("22:00-07:00", "Runs overnight from 10 pm until 7 am the next day.")
        Caption("Use two different times on your phone’s 24-hour clock. Leave blank for any time.")
    }
}

@Composable
internal fun FilterListHelp() {
    HelpButton("Filter list formats") {
        Text("Use one entry per line.", Modifier.padding(bottom = 12.dp))
        for ((value, meaning) in RuleList.SITES.examples) Example(value, meaning)
        Example("0.0.0.0 example.org", "A hosts file entry. Luna uses the name and ignores the address before it.")
        Caption("To return the addresses in a hosts file, use Rules → Add rule → Import a hosts file.")
        Example("||example.org^", "Matches example.org and its subdomains.")
        for ((value, meaning) in RuleList.IPS.examples) Example(value, meaning)
        Caption("Lines beginning with ! and text after # are comments.")
    }
}
