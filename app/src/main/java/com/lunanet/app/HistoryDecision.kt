package com.lunanet.app

// The recorder can append context to a decision, such as a DNS rule or a retry.
internal val HistoryEntry.primaryReason get() = reason.substringBefore(" · ")
internal val HistoryEntry.refusedAnswer get() = dns && status == "blocked" && primaryReason == DNS_PROTECTION

internal fun HistoryEntry.outcomeExplanation(info: Doc? = null): String {
    val cause = primaryReason
    if (cause == "Data budget" || info?.optBoolean("budgetBlocked") == true) return info.budgetBlockExplanation()
    if (status == "failed") {
        val backup = info?.text("protectedBackup").orEmpty()
        return if (backup.isBlank()) failure else joinFields(failure, "Backup restricted by “$backup”")
    }
    if (status != "blocked") return ""
    return when (cause) {
        "Global protection" -> {
            val title = info?.text("protection").orEmpty()
            val requirement = info?.text("restriction").orEmpty()
            val label = protectionRequirements[requirement] ?: info?.text("requiredName")?.takeIf {
                it.isNotBlank() && it != requirement
            }?.let { "Only $it" } ?: "Specific VPN required"
            if (title.isEmpty()) "Blocked by a global protection." else "Blocked by “$title” · $label"
        }
        "Interactive firewall" -> when (info?.text("interactive")) {
            "temporary" -> "A temporary firewall decision blocked this request."
            "once" -> "You blocked this request once."
            else -> "A saved firewall decision blocked this request."
        }
        "Outside allowlist" -> "This app can only reach approved destinations. No approval matched this request."
        "Approval timed out" -> "The firewall blocked this request because the time to answer ran out."
        "Approval queue full" -> "Too many requests were waiting for approval. Luna blocked this one."
        "Approval cancelled" -> "The request ended or the network changed before approval."
        "Policy changed" -> "The route or firewall settings changed while the request was waiting."
        "Rule" -> if (rule.isEmpty()) "A firewall rule blocked this request." else "Blocked by the rule “$rule”."
        DNS_PROTECTION -> "Luna sent the question to the DNS server and withheld its answer."
        "Filter" -> if (list.isEmpty()) "A filter blocked this request." else "Blocked by the filter list “$list”."
        "Tailnet" -> tailIssue(info?.text("tailBlock").orEmpty()).ifBlank {
            if (dns) "No Tailscale network was allowed to handle this lookup."
            else "No single Tailscale network matched this destination."
        }
        "Network operator data unavailable" -> "Luna couldn’t check the network operator against the local database."
        "Unknown app" -> "Your profile blocks apps Android can’t identify."
        "Local DNS name" -> LOCAL_NAME_BLOCKED
        "Restricted route" -> "Your profile doesn’t allow this route."
        ServiceProtection.STARTUP.reason -> "Luna Net blocked all traffic while loading your profile at startup."
        ServiceProtection.RECOVERY.reason -> "Luna Net blocked all traffic while restoring the VPN connection."
        ServiceProtection.ERROR.reason -> "Luna Net blocked all traffic after a service error to prevent leaks."
        "Default" -> when {
            // Only the built-in block-all policy has neither a profile name
            // nor a network. Even an offline user profile records “offline”.
            network.isEmpty() && route == "block" && info?.text("requestedRoute") == "block" &&
                !info.has("profile") -> "Luna Net blocked all traffic while your profile was unavailable."
            dns -> "Your profile blocks this DNS lookup by default."
            else -> "Your profile blocks this traffic by default."
        }
        else -> deviceDecisionLabel(cause, this) ?: cause.stateIssueDescription() ?: reason
    }
}

internal fun HistoryEntry.decisionFields(showRule: Boolean = true, info: Doc? = null): List<Pair<String, String>> = buildList {
    val cause = primaryReason
    val localAnswer = dns && route == LOCAL_ANSWER
    val automatic = cause == "Tailnet" && !localAnswer
    val denied = status == "blocked"
    if (automatic) add("System rule" to TAIL_RULE_TITLE)
    if (showRule && rule.isNotEmpty() && !(denied && cause == "Rule")) {
        add((if (localAnswer || automatic && dns) "DNS rule" else "Rule") to rule)
    }
    if (list.isNotEmpty() && !(denied && cause == "Filter")) add("Filter list" to list)
    if (info != null) {
        addAll(info.usageDetails())
        addAll(info.bandwidthDetails())
    }
    if (automatic) {
        // DNS history stores a matching DNS rule both in the rule field and in the reason.
        var extra = reason.substringAfter(" · ", "")
        if (dns && rule.isNotEmpty()) extra = extra.removePrefix("DNS rule $rule").removePrefix(" · ")
        if (extra.isNotEmpty()) add("Decision" to extra)
    } else if (routedByDevice && info != null && info.has("devicePathReason")) {
        add("Path selection" to devicePathReason(info))
    } else if (!localAnswer && !denied && reason.isNotEmpty() && cause != "Data budget" &&
        !(reason == "Rule" && rule.isNotBlank() || reason == "Filter" && list.isNotBlank())) {
        add("Decision" to (deviceDecisionLabel(cause) ?: reason))
    }
}
