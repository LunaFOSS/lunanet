package com.lunanet.app

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalUriHandler
import java.io.File
import java.text.NumberFormat

internal data class TrackerMatch(val host: String, val info: TrackerInfo, val region: String? = null)
internal data class TrackerReport(val source: DatabaseSource, val matches: List<TrackerMatch>)

internal fun trackerReports(directory: File, name: String) = buildList {
    for (source in listOf(DatabaseSource.GHOSTERY, DatabaseSource.RADAR)) {
        try {
            val index = source.trackerIndex(directory)
            val matches = if (source == DatabaseSource.RADAR) {
                index.radarMatches(name).map { (code, result) -> TrackerMatch(result.first, result.second, code) }
            } else {
                val (host, info) = index.lookup(name) ?: continue
                listOf(TrackerMatch(host, info))
            }
            if (matches.isNotEmpty()) add(TrackerReport(source, matches))
        } catch (_: java.io.IOException) {
            // The other publisher's index and the included directory remain usable.
        } catch (_: IllegalArgumentException) {
            // Unsupported index.
        }
    }
}

private fun percentage(value: Double): String {
    val formatter = NumberFormat.getPercentInstance().apply { maximumFractionDigits = 3 }
    return if (value > 0 && value < 0.00001) "<" + formatter.format(0.00001) else formatter.format(value)
}

internal fun fingerprintingLabel(score: Int) = when (score) {
    0 -> "None observed"
    1 -> "Unclear"
    2 -> "Possible"
    else -> "Very likely"
}

@Composable
internal fun TrackerDetails(report: TrackerReport) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val (host, info, region) = report.matches.firstOrNull { it.region == selected } ?: report.matches.first()
    val summary = if (report.matches.size > 1) "${report.matches.size} website samples"
        else joinFields(info.service.ifBlank { info.owner }, info.category)
    Disclosure(report.source.title, summary) {
        if (region != null) {
            if (report.matches.size == 1) DetailField("Website sample", countryLabel(region))
            else {
                val samples = remember(report) { report.matches.associate { match ->
                    val code = requireNotNull(match.region)
                    code to countryLabel(code)
                } }
                Pick("Website sample", region, samples, searchable = false) { selected = it }
            }
        }
        DetailField("Matched domain", host)
        DetailField("Service", info.service)
        DetailField("Company", info.owner)
        DetailField("Category", info.category)
        if (info.description.isNotBlank()) Caption(info.description)
        if (report.source == DatabaseSource.RADAR) {
            info.prevalence?.let { DetailField("Sites using this domain", percentage(it)) }
            info.cookies?.let { DetailField("Sites where it set cookies", percentage(it)) }
            info.fingerprinting?.let {
                DetailField("Fingerprinting", "${fingerprintingLabel(it)} ($it/3)")
            }
        }
        if (info.privacyPolicy.isNotEmpty()) {
            val browser = LocalUriHandler.current
            var error by remember(info.privacyPolicy) { mutableStateOf(false) }
            Line("Privacy policy", info.privacyPolicy, onClick = {
                try { browser.openUri(info.privacyPolicy); error = false }
                catch (_: Exception) { error = true }
            }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) }
            if (error) RuleWarning("Couldn’t open a browser.")
        }
    }
}
