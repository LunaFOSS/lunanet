package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PortReference(initialPort: Int? = null, initialProtocol: String = "", close: () -> Unit) {
    SheetFrame("Port reference", close) {
        var input by retain(initialPort) { mutableStateOf(initialPort?.toString().orEmpty()) }
        var protocol by retain(initialProtocol) {
            mutableStateOf(initialProtocol.lowercase().takeIf { it in ruleProtocols }.orEmpty())
        }
        Column(Modifier.padding(horizontal = 18.dp)) {
            SearchField("Port number or service", input) { input = it }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in ruleProtocols.keys) {
                    FilterChip(selected = protocol == option, onClick = { protocol = option },
                        label = { Text(option.uppercase().ifEmpty { "All" }) })
                }
            }
        }
        val query = input.trim()
        key(query, protocol) {
            val numeric = query.isNotEmpty() && query.removePrefix("-").all { it in '0'..'9' }
            val number = query.toIntOrNull() ?: -1
            val matches = remember {
                portUses.filter { row ->
                    row.matchesProtocol(protocol) && when {
                        numeric -> number == row.port
                        else -> row.service.contains(query, true) || row.description.contains(query, true)
                    }
                }
            }
            SheetList {
                item {
                    if (numeric) Section(when (number) {
                        0 -> "Port 0 is reserved"
                        in 1..1023 -> "System port · 1–1023"
                        in 1024..49151 -> "User port · 1024–49151"
                        in 49152..65535 -> "Dynamic or private port · 49152–65535"
                        else -> "Enter a port from 0 to 65535."
                    })
                    if (matches.isNotEmpty()) {
                        Caption("Common IANA assignments and conventions. A port alone can’t identify the actual service.")
                        Spacer(Modifier.height(8.dp))
                    } else if (!numeric || number in 1..65535) {
                        val other = numeric && portUses.any { it.port == number }
                        Caption(when {
                            other -> "No ${protocol.uppercase()} entry here. Choose All to see the other protocol."
                            number in 49152..65535 -> "Apps can choose these ports as needed. IANA leaves them unassigned."
                            else -> "No match in this offline list of common services."
                        })
                    }
                }
                items(matches) { row ->
                    val transport = row.protocol.ifEmpty { protocol }.uppercase().ifEmpty { "TCP and UDP" }
                    Line(joinFields("${row.port} · $transport", row.service), row.description)
                    HorizontalDivider()
                }
            }
        }
    }
}
