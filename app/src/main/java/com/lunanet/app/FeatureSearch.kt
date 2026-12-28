package com.lunanet.app

// Each result opens an existing screen. Searching never starts a check or changes a setting.
internal class FeatureLink(
    val tab: Screen, val label: String, aliases: String,
    val launch: NetNavigation.() -> Unit,
) {
    val index = searchable("${tab.label} $label $aliases")
}

internal fun featureLinks(cfg: Doc, profile: Doc, edit: (Doc) -> Unit, switchVpn: (() -> Unit)?) = buildList {
    val tails = cfg.connections.filter { it.isTail }
    fun network(setting: NetworkSetting, title: String, terms: String) {
        add(FeatureLink(Screen.Network, title, terms) { servers.open(setting) })
    }
    val setup = "add import wireguard vpn server conf zip file tailscale account sign in new folder"
    add(FeatureLink(Screen.Network, "Add to Network", if (tails.isEmpty()) "$setup exit node" else setup) { servers.openAdd() })
    network(NetworkSetting.DEFAULT, "Default connection", "internet wireguard vpn server routing")
    if (switchVpn != null) add(FeatureLink(Screen.Network, "Switch VPN", "change default server recent favorites") { switchVpn() })
    if (profile.internet != "block") {
        network(NetworkSetting.BACKUP, "If the default connection fails", "backup failover fallback vpn")
    }
    network(NetworkSetting.SELECTION, "Server selection", "fixed automatic wireguard vpn provider group folder performance latency speed reliability stable sticky assignment load balancing least busy lowest traffic round robin weights weighted random rotate rotation sessions")
    network(NetworkSetting.CHAINS, WIRE_CHAINS, "multi hop multihop double vpn server entry exit tunnel through")
    network(NetworkSetting.DNS, "Website lookups (DNS)", "resolver server fallback encrypted tls custom")
    network(NetworkSetting.DNS_PROTECTION, DNS_PROTECTION, "exceptions temporary alias cname rebinding private addresses protect filter list allow block warn")
    network(NetworkSetting.DEVICES, "Saved devices", "tailscale private home lan local ip service virtual address hostname paths")
    network(NetworkSetting.PROTECTION, "Extra protection", "block traffic outside vpn unknown unidentified apps")
    if (tails.isNotEmpty() || profile.optBoolean("tailRoutes")) {
        network(NetworkSetting.PRIVATE_DEVICES, TAIL_RULE_TITLE, "private devices subnet routes magicdns system rule")
    }
    for (tail in tails) {
        add(FeatureLink(Screen.Network, "Tailscale settings · ${tail.name}",
            "tailnet devices peers exit node mullvad sign in account routes") { edit(tail) })
    }

    fun ruleSection(section: RuleSection, title: String, terms: String, addRule: Boolean = false) {
        add(FeatureLink(Screen.Rules, title, terms) {
            rules.getOrPut(profile.id) { RuleView() }.open(section, addRule)
        })
    }
    ruleSection(RuleSection.USER, "Add rule",
        "new create block allow apps websites domains ip country tracker category dns local answers hosts file import " +
            "split tunneling app traffic threshold connections upload download budget exhausted other app foreground background usage access " +
            "bandwidth limit speed rate cap priority prioritize throttle shaping qos mbps", true)
    ruleSection(RuleSection.USER, RuleSection.USER.label, "edit folders priority reorder search filter")
    ruleSection(RuleSection.FIREWALL, "Interactive firewall", "ask requests approvals permissions learn allowlist access")
    ruleSection(RuleSection.LISTS, RuleSection.LISTS.label, "filter blocklist allowlist import update subscriptions app destination service wifi groups schedules")
    ruleSection(RuleSection.REVIEW, "Review rules", "conflicts issues unused overlapping shadowed")

    fun activity(target: ActivityDestination, title: String, terms: String) {
        add(FeatureLink(Screen.Activity, title, terms) { history.open(target) })
    }
    activity(ActivityDestination.DATA_USAGE, "Data usage", "bandwidth totals mobile traffic statistics")
    activity(ActivityDestination.BUDGETS, "Data budgets", "usage limit cap quota allowance billing cycle metered mobile wifi vpn warning block")
    activity(ActivityDestination.REPORTS, "Network reports", "apps connections behavior changes recurring traffic timeline vpn skipped dns statistics")
    activity(ActivityDestination.BOOKMARKS, "Bookmarks and investigations", "notes saved connections export")
    activity(ActivityDestination.SAVED_VIEWS, "Saved views", "history filters alerts watch traffic")
    activity(ActivityDestination.ALERT_HISTORY, "Alert history", "notifications watch traffic")
    activity(ActivityDestination.FILTERS, "Activity filters", "filter history connections app domain ip port country dns")
    for (tool in NetworkTool.entries) {
        add(FeatureLink(Screen.Tools, tool.title, "${tool.detail} ${tool.aliases}") { toolRequest = tool })
    }
}
