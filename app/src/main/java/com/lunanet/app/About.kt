package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AboutSheet(close: () -> Unit) {
    Sheet("About", close) {
        val context = LocalContext.current
        val info = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0) }
        val browser = LocalUriHandler.current
        var failed by remember { mutableStateOf(false) }
        var licenses by rememberMenuState(false)
        SelectionContainer {
            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Luna Net ${info.versionName.orEmpty()}".trimEnd(), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium)
                Text("Build ${info.longVersionCode}", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text("GPL-3.0-only", style = MaterialTheme.typography.bodyMedium)
                val source = "https://github.com/LunaFOSS/lunanet"
                Text(buildAnnotatedString {
                    withLink(LinkAnnotation.Url(source, linkInteractionListener = {
                        failed = try {
                            browser.openUri(source)
                            false
                        } catch (_: Exception) { true }
                    })) { append(source) }
                }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        if (failed) RuleWarning("Couldn’t open a browser.")
        HorizontalDivider()
        Line("Open source licenses", icon = Icons.Outlined.Description, onClick = { licenses = true })
        if (licenses) LicenseSheet { licenses = false }
    }
}

private enum class LicenseTab(val title: String, vararg val files: String) {
    NOTICES(
        "Third-party notices",
        "third-party-notices.txt",
        "licenses/companiesdb.txt",
        "licenses/MPL-2.0.txt",
        "licenses/Unicode-3.0.txt",
    ),
    APP("App license", "licenses/luna-license.txt")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LicenseSheet(close: () -> Unit) {
    var tab by remember { mutableStateOf(LicenseTab.NOTICES) }
    var finding by rememberMenuState(false)
    SheetFrame("Open source licenses", close, back = { if (finding) finding = false else close() }, titleAction = {
        CompactAction(if (finding) "Close find" else "Find", Icons.Outlined.Search, toggled = finding) {
            finding = !finding
        }
    }) {
        SecondaryTabRow(selectedTabIndex = tab.ordinal) {
            for (item in LicenseTab.entries) {
                Tab(selected = tab == item, onClick = { tab = item }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(item.title, Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                }
            }
        }
        val query = if (finding) {
            var text by remember { mutableStateOf("") }
            val focus = remember { FocusRequester() }
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp)
                .focusRequester(focus), label = { Text("Find") }, singleLine = true)
            LaunchedEffect(focus) { focus.requestFocus() }
            text.trim()
        } else ""
        val notices = rememberLazyListState()
        val app = rememberLazyListState()
        key(tab) { LicenseText(tab, query, if (tab == LicenseTab.APP) app else notices) }
    }
}

private data class LicenseBlock(val text: String, val heading: Boolean)

@Composable
private fun LicenseText(tab: LicenseTab, query: String, reading: LazyListState) {
    val assets = LocalContext.current.assets
    val loaded by produceState<List<LicenseBlock>?>(null, assets, tab) {
        value = withContext(Dispatchers.IO) {
            try {
                tab.files.flatMap { name ->
                    val text = assets.open(name).bufferedReader().use { it.readText() }
                    text.split("\n\n").filter { it.isNotBlank() }.flatMapIndexed { index, paragraph ->
                        // The dependency inventories have one package per line, without blank lines.
                        val rows = if (' ' !in paragraph) paragraph.lines() else listOf(paragraph)
                        rows.map { row ->
                            LicenseBlock(row, index == 0 || (row.any(Char::isLetter) && row.none(Char::isLowerCase)))
                        }
                    }
                }
            } catch (_: IOException) { emptyList() }
        }
    }
    val blocks = loaded
    if (blocks == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val matches = remember(blocks, query) {
        if (query.isEmpty()) blocks else blocks.filter { it.text.contains(query, ignoreCase = true) }
    }
    if (matches.isEmpty()) {
        Box(Modifier.padding(18.dp)) {
            if (blocks.isEmpty()) RuleWarning("Couldn’t read licenses.") else Caption("No matches")
        }
        return
    }
    val state = if (query.isEmpty()) reading else key(query) { rememberLazyListState() }
    ScrollList(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(matches) { block ->
            val colors = MaterialTheme.colorScheme
            SelectionContainer {
                Text(buildAnnotatedString {
                    append(block.text)
                    if (query.isNotEmpty()) {
                        val style = SpanStyle(background = colors.primaryContainer, color = colors.onPrimaryContainer)
                        var start = block.text.indexOf(query, ignoreCase = true)
                        while (start >= 0) {
                            addStyle(style, start, start + query.length)
                            start = block.text.indexOf(query, start + query.length, ignoreCase = true)
                        }
                    }
                }, modifier = if (block.heading) Modifier.semantics { heading() } else Modifier,
                    style = if (block.heading) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                    color = if (block.heading) colors.primary else colors.onSurface)
            }
        }
    }
}
