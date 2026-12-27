package com.lunanet.app

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key

@Composable
internal fun TrafficInspection(capture: DetailCapture) {
    capture.protocol.Display { ProtocolInspectionResult(it) }
}

@Composable
internal fun ProtocolInspectionResult(report: ProtocolDetails) {
    if (report.title.isNotEmpty()) Text(report.title, style = MaterialTheme.typography.titleSmall)
    if (report.notes.isNotEmpty()) HistoryCaption(report.notes.joinToString(" · "))
    if (report.fields.isNotEmpty()) Panel {
        report.fields.forEach { (key, value) -> DetailField(key, value) }
    }
    if (report.sections.isNotEmpty()) DisclosureGroup {
        for (section in report.sections) key(section.title) {
            Disclosure(section.title, section.summary) {
                for ((label, value) in section.fields) {
                    HistoryCaption(label)
                    SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}
