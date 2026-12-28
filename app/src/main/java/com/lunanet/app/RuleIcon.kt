package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val SECURITY = "Security and privacy"
private const val NETWORKS = "Networks"
private const val ROUTING = "Routing and traffic"
private const val HARDWARE = "Devices"
private const val SOCIAL = "Communication and apps"
private const val MEDIA = "Media and games"
private const val TOOLS = "Files and tools"
private const val PLACES = "Places and travel"
private const val MARKERS = "Time and markers"

internal sealed interface RuleIcon {
    val key: String

    data class App(val pkg: String) : RuleIcon {
        override val key get() = "app:$pkg"
    }

    enum class Symbol(
        private val section: String, override val key: String, val label: String, val image: () -> ImageVector,
    ) : RuleIcon {
        SHIELD(SECURITY, "shield", "Shield", { Icons.Outlined.Shield }),
        BLOCK(SECURITY, "block", "Block", { Icons.Outlined.Block }),
        LOCK(SECURITY, "lock", "Lock", { Icons.Outlined.Lock }),
        PRIVATE(SECURITY, "private", "Private", { Icons.Outlined.VisibilityOff }),
        VPN(SECURITY, "vpn", "VPN", { Icons.Outlined.VpnKey }),
        FINGERPRINT(SECURITY, "fingerprint", "Fingerprint", { Icons.Outlined.Fingerprint }),
        VERIFIED(SECURITY, "verified", "Verified", { Icons.Outlined.Verified }),
        WARNING(SECURITY, "warning", "Warning", { Icons.Outlined.WarningAmber }),
        BUG(SECURITY, "bug", "Bug", { Icons.Outlined.BugReport }),
        TRACKERS(SECURITY, "trackers", "Trackers", { Icons.Outlined.Radar }),
        FIREWALL(SECURITY, "firewall", "Firewall", { Icons.Outlined.LocalFireDepartment }),
        UNLOCKED(SECURITY, "unlocked", "Unlocked", { Icons.Outlined.LockOpen }),

        WEB(NETWORKS, "web", "Web", { Icons.Outlined.Language }),
        WIFI(NETWORKS, "wifi", "Wi-Fi", { Icons.Outlined.Wifi }),
        CELLULAR(NETWORKS, "cellular", "Mobile data", { Icons.Outlined.CellTower }),
        LAN(NETWORKS, "lan", "LAN", { Icons.Outlined.Lan }),
        ROUTER(NETWORKS, "router", "Router", { Icons.Outlined.Router }),
        SERVER(NETWORKS, "server", "Server", { Icons.Outlined.Storage }),
        DNS(NETWORKS, "dns", "DNS", { Icons.Outlined.Dns }),
        CLOUD(NETWORKS, "cloud", "Cloud", { Icons.Outlined.Cloud }),
        ETHERNET(NETWORKS, "ethernet", "Ethernet", { Icons.Outlined.SettingsEthernet }),
        HOTSPOT(NETWORKS, "hotspot", "Hotspot", { Icons.Outlined.WifiTethering }),
        SATELLITE(NETWORKS, "satellite", "Satellite", { Icons.Outlined.SatelliteAlt }),
        OFFLINE(NETWORKS, "offline", "Offline", { Icons.Outlined.CloudOff }),

        BANDWIDTH(ROUTING, "bandwidth", "Bandwidth", { Icons.Outlined.Speed }),
        ROUTE(ROUTING, "route", "Route", { Icons.Outlined.Route }),
        CHAIN(ROUTING, "chain", "Chain", { Icons.Outlined.Link }),
        SPLIT(ROUTING, "split", "Split routing", { Icons.AutoMirrored.Outlined.CallSplit }),
        BALANCE(ROUTING, "balance", "Load balancing", { Icons.Outlined.Balance }),
        SYNC(ROUTING, "sync", "Sync", { Icons.Outlined.Sync }),
        DOWNLOAD(ROUTING, "download", "Download", { Icons.Outlined.FileDownload }),
        UPLOAD(ROUTING, "upload", "Upload", { Icons.Outlined.FileUpload }),
        PRIORITY(ROUTING, "priority", "Low priority", { Icons.Outlined.LowPriority }),
        FILTERS(ROUTING, "filters", "Filters", { Icons.Outlined.FilterAlt }),
        LIMITS(ROUTING, "limits", "Data limits", { Icons.Outlined.DataUsage }),
        CHART(ROUTING, "chart", "Traffic chart", { Icons.Outlined.BarChart }),

        DEVICES(HARDWARE, "devices", "Devices", { Icons.Outlined.Devices }),
        PHONE(HARDWARE, "phone", "Phone", { Icons.Outlined.Smartphone }),
        LAPTOP(HARDWARE, "laptop", "Laptop", { Icons.Outlined.LaptopMac }),
        DESKTOP(HARDWARE, "desktop", "Desktop computer", { Icons.Outlined.DesktopWindows }),
        TELEVISION(HARDWARE, "television", "Television", { Icons.Outlined.LiveTv }),
        WATCH(HARDWARE, "watch", "Watch", { Icons.Outlined.Watch }),
        SPEAKER(HARDWARE, "speaker", "Speaker", { Icons.Outlined.Speaker }),
        PRINTER(HARDWARE, "printer", "Printer", { Icons.Outlined.Print }),
        USB(HARDWARE, "usb", "USB", { Icons.Outlined.Usb }),
        BLUETOOTH(HARDWARE, "bluetooth", "Bluetooth", { Icons.Outlined.Bluetooth }),
        SENSORS(HARDWARE, "sensors", "Sensors", { Icons.Outlined.Sensors }),
        BATTERY(HARDWARE, "battery", "Charging", { Icons.Outlined.BatteryChargingFull }),

        MAIL(SOCIAL, "mail", "Mail", { Icons.Outlined.Mail }),
        CHAT(SOCIAL, "chat", "Chat", { Icons.AutoMirrored.Outlined.Chat }),
        CALLS(SOCIAL, "calls", "Calls", { Icons.Outlined.Call }),
        MEETING(SOCIAL, "meeting", "Video calls", { Icons.Outlined.Videocam }),
        PEOPLE(SOCIAL, "people", "People", { Icons.Outlined.Groups }),
        SHARE(SOCIAL, "share", "Share", { Icons.Outlined.Share }),
        ALERTS(SOCIAL, "alerts", "Notifications", { Icons.Outlined.Notifications }),
        FEED(SOCIAL, "feed", "RSS feed", { Icons.Outlined.RssFeed }),
        NEWS(SOCIAL, "news", "News", { Icons.Outlined.Newspaper }),
        TRANSLATE(SOCIAL, "translate", "Translation", { Icons.Outlined.Translate }),
        BROWSER(SOCIAL, "browser", "Browser", { Icons.Outlined.Web }),
        APPS(SOCIAL, "apps", "Apps", { Icons.Outlined.Apps }),

        GAMES(MEDIA, "games", "Games", { Icons.Outlined.SportsEsports }),
        MUSIC(MEDIA, "music", "Music", { Icons.Outlined.MusicNote }),
        CAMERA(MEDIA, "camera", "Camera", { Icons.Outlined.PhotoCamera }),
        VIDEO(MEDIA, "video", "Video", { Icons.Outlined.Movie }),
        IMAGES(MEDIA, "images", "Photos", { Icons.Outlined.Photo }),
        STREAMING(MEDIA, "streaming", "Streaming", { Icons.Outlined.PlayCircle }),
        CAST(MEDIA, "cast", "Cast", { Icons.Outlined.Cast }),
        AUDIO(MEDIA, "audio", "Headphones", { Icons.Outlined.Headphones }),
        PODCASTS(MEDIA, "podcasts", "Podcasts", { Icons.Outlined.Podcasts }),
        MICROPHONE(MEDIA, "microphone", "Microphone", { Icons.Outlined.Mic }),
        RADIO(MEDIA, "radio", "Radio", { Icons.Outlined.Radio }),
        READING(MEDIA, "reading", "Reading", { Icons.AutoMirrored.Outlined.MenuBook }),

        FOLDER(TOOLS, "folder", "Folder", { Icons.Outlined.Folder }),
        FILE(TOOLS, "file", "Document", { Icons.Outlined.Description }),
        ARCHIVE(TOOLS, "archive", "Archive", { Icons.Outlined.FolderZip }),
        DISK(TOOLS, "disk", "Disk", { Icons.Outlined.Save }),
        CODE(TOOLS, "code", "Code", { Icons.Outlined.Code }),
        TERMINAL(TOOLS, "terminal", "Terminal", { Icons.Outlined.Terminal }),
        ANDROID(TOOLS, "android", "Android", { Icons.Outlined.Android }),
        CHIP(TOOLS, "chip", "Processor", { Icons.Outlined.Memory }),
        EXTENSION(TOOLS, "extension", "Extension", { Icons.Outlined.Extension }),
        WRENCH(TOOLS, "wrench", "Wrench", { Icons.Outlined.Build }),
        SETTINGS(TOOLS, "settings", "Settings", { Icons.Outlined.Settings }),
        EXPERIMENTS(TOOLS, "experiments", "Experiments", { Icons.Outlined.Science }),

        HOME(PLACES, "home", "Home", { Icons.Outlined.Home }),
        WORK(PLACES, "work", "Work", { Icons.Outlined.Work }),
        SCHOOL(PLACES, "school", "School", { Icons.Outlined.School }),
        TRAVEL(PLACES, "travel", "Travel", { Icons.Outlined.Flight }),
        BANK(PLACES, "bank", "Bank", { Icons.Outlined.AccountBalance }),
        SHOPPING(PLACES, "shopping", "Shopping", { Icons.Outlined.ShoppingBag }),
        LOCATION(PLACES, "location", "Location", { Icons.Outlined.Place }),
        CAFE(PLACES, "cafe", "Café", { Icons.Outlined.LocalCafe }),
        HOTEL(PLACES, "hotel", "Hotel", { Icons.Outlined.Hotel }),
        CAR(PLACES, "car", "Car", { Icons.Outlined.DirectionsCar }),
        TRAIN(PLACES, "train", "Train", { Icons.Outlined.Train }),
        WORLD(PLACES, "world", "World", { Icons.Outlined.Public }),

        TIME(MARKERS, "time", "Time", { Icons.Outlined.Schedule }),
        CALENDAR(MARKERS, "calendar", "Calendar", { Icons.Outlined.CalendarMonth }),
        TIMER(MARKERS, "timer", "Timer", { Icons.Outlined.Timer }),
        DAY(MARKERS, "day", "Day", { Icons.Outlined.LightMode }),
        NIGHT(MARKERS, "night", "Night", { Icons.Outlined.DarkMode }),
        STAR(MARKERS, "star", "Star", { Icons.Outlined.Star }),
        HEART(MARKERS, "heart", "Heart", { Icons.Outlined.FavoriteBorder }),
        FLAG(MARKERS, "flag", "Flag", { Icons.Outlined.Flag }),
        BOOKMARK(MARKERS, "bookmark", "Bookmark", { Icons.Outlined.BookmarkBorder }),
        TAG(MARKERS, "tag", "Tag", { Icons.Outlined.Sell }),
        BOLT(MARKERS, "bolt", "Lightning", { Icons.Outlined.Bolt }),
        SEARCH(MARKERS, "search", "Search", { Icons.Outlined.Search });

        companion object {
            val sections = entries.groupBy { it.section }
            val byKey = entries.associateBy { it.key }
        }
    }
}

internal fun String.customIcon(): RuleIcon? {
    val key = this
    if (key.isEmpty()) return null
    if (key.startsWith("app:")) return key.removePrefix("app:").takeIf { it.isNotBlank() }?.let { RuleIcon.App(it) }
    return RuleIcon.Symbol.byKey[key]
}

private fun Doc.automaticIcon(profile: Doc) =
    (packages().firstOrNull() ?: groupApps(profile).firstOrNull())?.let { RuleIcon.App(it) }
        ?: RuleIcon.Symbol.BANDWIDTH.takeIf { hasBandwidth() }

internal fun Doc.ruleIcon(profile: Doc): RuleIcon? = text("icon").customIcon() ?: automaticIcon(profile)

@Composable
internal fun RuleIconImage(icon: RuleIcon, size: Dp = 32.dp) {
    when (icon) {
        is RuleIcon.App -> AppIcon(icon.pkg, size)
        is RuleIcon.Symbol -> Icon(icon.image(), null, Modifier.size(size), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun RuleIconField(app: NetApplication, profile: Doc, rule: Doc, choose: (RuleIcon?) -> Unit) {
    IconField(app, rule.id, "Rule icon", "Choose a rule icon", rule.text("icon").customIcon(), rule.automaticIcon(profile), choose)
}

@Composable
internal fun IconField(
    app: NetApplication, id: String, button: String, title: String, selected: RuleIcon?, automatic: RuleIcon?,
    choose: (RuleIcon?) -> Unit,
) {
    var open by rememberMenuState(false, id)
    val preview = selected ?: automatic
    val label = when (selected) {
        is RuleIcon.App -> appDisplayName(selected.pkg)
        is RuleIcon.Symbol -> selected.label
        null -> "Automatic"
    }
    TextButton(onClick = { open = true }, modifier = Modifier.semantics { stateDescription = label }) {
        if (preview == null) Icon(Icons.Outlined.Category, null, Modifier.size(20.dp))
        else RuleIconImage(preview, 20.dp)
        Spacer(Modifier.width(8.dp))
        Text(button, Modifier.weight(1f, fill = false))
        Icon(Icons.Outlined.ExpandMore, null)
    }
    if (!open) return
    var pickingApp by rememberMenuState(false)
    fun select(icon: RuleIcon?) {
        open = false
        choose(icon)
    }
    Sheet(title, { open = false }) {
        Panel {
            Line("Automatic", (automatic as? RuleIcon.Symbol)?.label ?: "First app’s icon, if available",
                onClick = { select(null) }, leading = if (automatic == null) null else ({ RuleIconImage(automatic) })) {
                RadioButton(selected == null, onClick = null)
            }
            Line("Installed app", if (selected is RuleIcon.App) "Current icon · $label" else "",
                icon = Icons.Outlined.Widgets, onClick = { pickingApp = true },
                leading = if (selected is RuleIcon.App) ({ RuleIconImage(selected) }) else null)
        }
        for ((section, symbols) in RuleIcon.Symbol.sections) {
            Section(section)
            SymbolGrid(symbols, selected, ::select)
        }
    }
    if (pickingApp) AppPicker(app, { pickingApp = false }) { select(RuleIcon.App(it)) }
}

@Composable
private fun SymbolGrid(symbols: List<RuleIcon.Symbol>, selected: RuleIcon?, choose: (RuleIcon.Symbol) -> Unit) {
    val size = 48.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val capacity = (maxWidth / size).toInt().coerceAtLeast(1)
        val rows = (symbols.size + capacity - 1) / capacity
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = (symbols.size + rows - 1) / rows,
            horizontalArrangement = Arrangement.SpaceEvenly, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (symbol in symbols) {
                val chosen = selected == symbol
                IconButton(onClick = { choose(symbol) },
                    modifier = Modifier.size(size).semantics { this.selected = chosen },
                    colors = if (chosen) IconButtonDefaults.filledIconButtonColors() else IconButtonDefaults.iconButtonColors()) {
                    Icon(symbol.image(), symbol.label)
                }
            }
        }
    }
}
