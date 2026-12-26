package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Doc.hasDomainScope() = text("category").isNotEmpty() || text("company").isNotEmpty()

internal fun Doc.domainScope(): String {
    if (!hasDomainScope()) return ""
    val category = DomainCategory.find(text("category"))?.title.orEmpty()
    val company = text("companyName").ifBlank { text("company") }
    val scope = when {
        company.isEmpty() -> "$category domains"
        category.isEmpty() -> "$company domains"
        else -> "$company domains in $category"
    }
    val except = RuleList.SITES.summary(text("exceptDomains"))
    return if (except.isBlank()) scope else "$scope, except $except"
}

@Composable
internal fun DomainScopePicker(draft: Doc, set: (String, Any) -> Unit) {
    Disclosure("Domain category or company", draft.domainScope()) { DomainScopeFields(draft, set) }
}

private class DomainOptions(
    val categories: Map<String, String>, val companies: Map<String, String>, val names: List<DomainMatch>,
)

@Composable
internal fun DomainScopeFields(draft: Doc, set: (String, Any) -> Unit) {
    val catalog = rememberDomainCatalog()
    if (catalog == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val category = draft.text("category")
    val company = draft.text("company")
    key(category, company) {
        val options by produceState<DomainOptions?>(null) {
            value = withContext(Dispatchers.Default) {
                DomainOptions(mapOf("" to "Any category") + catalog.categories(company),
                    mapOf("" to "Any company") + catalog.companies(category),
                    if (draft.hasDomainScope()) catalog.entries(category, company) else emptyList())
            }
        }
        val choices = options
        if (choices == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            Pick("Domain category", category, choices.categories) { set("category", it) }
            Pick("Company", company, choices.companies) {
                set("company", it)
                set("companyName", if (it.isEmpty()) "" else choices.companies.getValue(it))
            }
            if (draft.hasDomainScope()) {
                if (draft.optBoolean("matchAnyTarget")) Caption("These limits apply to every list, even with Any list (OR).")
                if (choices.names.isEmpty()) RuleWarning("No domains match this combination.")
                else DomainList(choices.names)
            }
        }
    }
    if (!draft.hasDomainScope()) return
    RuleListField(RuleList.SITES, draft.text("exceptDomains"), "Except these domains") { set("exceptDomains", it) }
}

@Composable
private fun DomainList(names: List<DomainMatch>) {
    var show by remember { mutableStateOf(false) }
    Line("View domains", if (names.size == 1) "1 entry" else "${names.size} entries",
        icon = Icons.Outlined.Language, onClick = { show = true })
    if (!show) return
    SheetFrame("Domain directory", { show = false }) {
        var filter by remember { mutableStateOf("") }
        val matches = remember(filter, names) {
            val query = filter.trim()
            if (query.isEmpty()) names else names.filter {
                it.domain.contains(query, true) || it.service.contains(query, true) || it.company.contains(query, true)
            }
        }
        Column(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption("Before exceptions. Subdomains use the most specific entry in AdGuard’s directory.")
            Field("Search domains and services", filter) { filter = it }
        }
        key(filter) {
            SheetList {
                if (matches.isEmpty()) item { Caption("No matches") }
                items(matches, key = { it.domain }) {
                    Line(it.domain, joinFields(it.service, it.category.title))
                }
            }
        }
    }
}
