package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.math.BigInteger.ONE
import java.text.NumberFormat

private enum class CalculatorPage(val title: String) {
    SUBNET("Subnet"), CONVERT("Convert"), RANGE("Range to CIDR")
}

private data class Conversion(val input: String, val format: AddressFormat = AddressFormat.IP, val bits: Int = 32)

@Composable
internal fun SubnetCalculator(initial: String = "", close: () -> Unit) {
    var page by retain(initial) { mutableStateOf(CalculatorPage.SUBNET) }
    // A link-local address from Android can have a zone, e.g. fe80::1%wlan0/64.
    var network by retain(initial) { mutableStateOf(initial.replace(Regex("%[^/]+"), "")) }
    var comparison by retain(initial) { mutableStateOf("") }
    var conversion by retain(initial) { mutableStateOf<Conversion?>(null) }
    var range by retain(initial) { mutableStateOf<Pair<String, String>?>(null) }
    val subnet = remember(network) { Subnet.parse(network) }
    Sheet("Subnet calculator", close) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (item in CalculatorPage.entries) {
                FilterChip(page == item, { page = item }, label = { Text(item.title) })
            }
        }
        when (page) {
            CalculatorPage.SUBNET -> PageColumns(first = {
                CalculatorField("Address or subnet", network, "e.g. 192.0.2.40/24") { network = it }
                when {
                    network.isBlank() -> {
                        Caption("Enter an IPv4 or IPv6 address. Add a prefix length or a subnet mask after the slash. All calculations stay on this device.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ network = "192.0.2.40/27" }) { Text("IPv4 example") }
                            OutlinedButton({ network = "2001:db8::42/64" }) { Text("IPv6 example") }
                        }
                    }
                    subnet == null -> RuleWarning("Use an IP address with an optional prefix or continuous mask, such as /24 or /255.255.255.0.")
                    '/' !in network -> Caption("A single address uses /${subnet.prefix}. Add a prefix to see a larger network.")
                }
                CalculatorField("Compare with (optional)", comparison, "e.g. 192.0.2.64/26") { comparison = it }
                if (comparison.isNotBlank()) {
                    val other = remember(comparison) { Subnet.parse(comparison) }
                    if (other == null) RuleWarning("Enter a second IP address or subnet.")
                    else if (subnet != null) SubnetComparison(subnet, other)
                }
            }, second = {
                if (subnet != null) SubnetResult(subnet)
            })
            CalculatorPage.CONVERT -> AddressConverter(conversion ?: Conversion(subnet?.ip?.address.orEmpty())) {
                conversion = it
            }
            CalculatorPage.RANGE -> {
                val start = range?.first ?: subnet?.first?.address.orEmpty()
                val end = range?.second ?: subnet?.last?.address.orEmpty()
                RangeCalculator(start, end, { range = it to end }, { range = start to it })
            }
        }
    }
}

@Composable
private fun CalculatorField(label: String, value: String, example: String, change: (String) -> Unit) {
    Field(label, value, placeholder = example, trailingIcon = if (value.isEmpty()) null else ({
        CompactAction("Clear $label", Icons.Outlined.Clear) { change("") }
    }), edit = change)
}

@Composable
private fun SubnetComparison(a: Subnet, b: Subnet) {
    val result = when {
        a.ip.bits != b.ip.bits -> "Different address families" to "IPv4 and IPv6 have separate ranges."
        !a.overlaps(b) -> "No overlap" to "${a.cidr} and ${b.cidr} share no addresses."
        a.prefix == b.prefix -> "Same network" to "Both cover ${a.cidr}."
        a.prefix < b.prefix -> "Overlap" to "${a.cidr} contains ${b.cidr}."
        else -> "Overlap" to "${b.cidr} contains ${a.cidr}."
    }
    Panel { Line(result.first, result.second) }
}

@Composable
private fun SubnetResult(net: Subnet) {
    val ipv4 = net.ip.bits == 32
    val broadcast = ipv4 && net.prefix < 31
    val numbers = remember { NumberFormat.getIntegerInstance() }
    Section("${net.ip.family} network")
    Panel {
        CopyAddress("Network", net.cidr)
        DetailField("Addresses", numbers.format(net.count))
        HorizontalDivider()
        CopyAddress("First address", net.first.address)
        if (net.prefix < net.ip.bits) CopyAddress(if (broadcast) "Broadcast" else "Last address", net.last.address)
        HorizontalDivider()
        CopyAddress("Subnet mask", net.mask.address)
        if (ipv4) CopyAddress("Wildcard mask", net.wildcard.address)
    }
    if (broadcast) {
        val first = SubnetIp(32, net.first.value + ONE)
        val last = SubnetIp(32, net.last.value - ONE)
        Panel {
            Line("Host range", "${first.address} – ${last.address}")
            Caption("${numbers.format(net.count - ONE - ONE)} addresses excluding the network and broadcast addresses.")
        }
    } else if (ipv4 && net.prefix == 31) Caption("A point-to-point /31 can use both addresses.")
}

@Composable
private fun AddressConverter(draft: Conversion, change: (Conversion) -> Unit) {
    val ip = remember(draft) { SubnetIp.parse(draft.input, draft.format, draft.bits) }
    PageColumns(first = {
        Panel {
            Pick("Input format", draft.format.name, AddressFormat.entries.associate { it.name to it.title }) { key ->
                val format = AddressFormat.valueOf(key)
                change(Conversion(ip?.formatted(format) ?: draft.input, format, ip?.bits ?: draft.bits))
            }
            if (draft.format != AddressFormat.IP) {
                HorizontalDivider()
                Pick("Address family", draft.bits.toString(), mapOf("32" to "IPv4", "128" to "IPv6")) {
                    change(draft.copy(bits = it.toInt()))
                }
            }
        }
        val example = when (draft.format) {
            AddressFormat.IP -> "192.0.2.1"
            AddressFormat.INTEGER -> "3221225985"
            AddressFormat.HEX -> "0xc0000201"
            AddressFormat.BINARY -> "11000000 00000000 00000010 00000001"
        }
        CalculatorField(draft.format.title, draft.input, "e.g. $example") { change(draft.copy(input = it)) }
        if (ip == null && draft.input.isNotBlank()) {
            RuleWarning(if (draft.format == AddressFormat.IP) "Enter a single IP address without a prefix."
                else "Enter a nonnegative value that fits in ${draft.bits} bits.")
        }
    }, second = {
        if (ip != null) {
            Section(ip.family)
            Panel {
                CopyAddress("Address", ip.address)
                if (ip.bits == 128) CopyAddress("Expanded", ip.expanded)
                for (format in AddressFormat.entries) if (format != AddressFormat.IP) {
                    HorizontalDivider()
                    CopyAddress(format.title, ip.formatted(format))
                }
            }
        }
    })
}

@Composable
private fun RangeCalculator(start: String, end: String, setStart: (String) -> Unit, setEnd: (String) -> Unit) {
    val first = remember(start) { SubnetIp.parse(start) }
    val last = remember(end) { SubnetIp.parse(end) }
    PageColumns(first = {
        CalculatorField("First address", start, "e.g. 192.0.2.1", setStart)
        CalculatorField("Last address", end, "e.g. 192.0.2.254", setEnd)
        when {
            first == null && start.isNotBlank() -> RuleWarning("Enter a valid first IP address.")
            last == null && end.isNotBlank() -> RuleWarning("Enter a valid last IP address.")
            first == null || last == null -> Caption("Find the fewest CIDR blocks that cover exactly this range, including both addresses.")
            first.bits != last.bits -> RuleWarning("Both addresses must be IPv4 or both must be IPv6.")
            first.value > last.value -> RuleWarning("The first address must come before or equal the last address.")
        }
    }, second = {
        if (first != null && last != null && first.bits == last.bits && first.value <= last.value) {
            val prefixes = remember(first, last) { rangePrefixes(first, last) }
            val text = remember(prefixes) { prefixes.joinToString("\n") }
            val count = NumberFormat.getIntegerInstance().format(last.value - first.value + ONE)
            val title = if (prefixes.size == 1) "1 CIDR block" else "${prefixes.size} CIDR blocks"
            Panel {
                CopyAddress(title, text, if (first == last) "1 address" else "$count addresses")
                HorizontalDivider()
                SelectionContainer {
                    Text(text, Modifier.padding(vertical = 10.dp), fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    })
}
