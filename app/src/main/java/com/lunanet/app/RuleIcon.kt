package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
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

internal sealed interface RuleIcon {
    val key: String

    data class App(val pkg: String) : RuleIcon {
        override val key get() = "app:$pkg"
    }

    enum class Symbol(override val key: String, val label: String, val image: () -> ImageVector) : RuleIcon {
        SHIELD("shield", "Shield", { Icons.Outlined.Shield }),
        BLOCK("block", "Block", { Icons.Outlined.Block }),
        LOCK("lock", "Lock", { Icons.Outlined.Lock }),
        PRIVATE("private", "Private", { Icons.Outlined.VisibilityOff }),
        ROUTER("router", "Router", { Icons.Outlined.Router }),
        SERVER("server", "Server", { Icons.Outlined.Storage }),
        WEB("web", "Web", { Icons.Outlined.Language }),
        VPN("vpn", "VPN", { Icons.Outlined.VpnKey }),
        DNS("dns", "DNS", { Icons.Outlined.Dns }),
        LAN("lan", "LAN", { Icons.Outlined.Lan }),
        WIFI("wifi", "Wi-Fi", { Icons.Outlined.Wifi }),
        CLOUD("cloud", "Cloud", { Icons.Outlined.Cloud }),
        DEVICES("devices", "Devices", { Icons.Outlined.Devices }),
        CELLULAR("cellular", "Mobile data", { Icons.Outlined.CellTower }),
        BANDWIDTH("bandwidth", "Bandwidth", { Icons.Outlined.Speed }),
        CODE("code", "Code", { Icons.Outlined.Code }),
        LOCATION("location", "Location", { Icons.Outlined.Place }),
        TIME("time", "Time", { Icons.Outlined.Schedule }),
        STAR("star", "Star", { Icons.Outlined.Star }),
        HOME("home", "Home", { Icons.Outlined.Home }),
        WORK("work", "Work", { Icons.Outlined.Work }),
        SCHOOL("school", "School", { Icons.Outlined.School }),
        TRAVEL("travel", "Travel", { Icons.Outlined.Flight }),
        BANK("bank", "Bank", { Icons.Outlined.AccountBalance }),
        SHOPPING("shopping", "Shopping", { Icons.Outlined.ShoppingBag }),
        MAIL("mail", "Mail", { Icons.Outlined.Mail }),
        CHAT("chat", "Chat", { Icons.AutoMirrored.Outlined.Chat }),
        GAMES("games", "Games", { Icons.Outlined.SportsEsports }),
        MUSIC("music", "Music", { Icons.Outlined.MusicNote }),
        CAMERA("camera", "Camera", { Icons.Outlined.PhotoCamera }),
        VIDEO("video", "Video", { Icons.Outlined.Movie }),
    }
}

internal fun String.customIcon(): RuleIcon? {
    val key = this
    if (key.isEmpty()) return null
    if (key.startsWith("app:")) return key.removePrefix("app:").takeIf { it.isNotBlank() }?.let { RuleIcon.App(it) }
    return RuleIcon.Symbol.entries.find { it.key == key }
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
        Section("Built-in icons")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (symbol in RuleIcon.Symbol.entries) {
                val chosen = selected == symbol
                IconButton(onClick = { select(symbol) },
                    modifier = Modifier.size(48.dp).semantics { this.selected = chosen },
                    colors = if (chosen) IconButtonDefaults.filledIconButtonColors() else IconButtonDefaults.iconButtonColors()) {
                    Icon(symbol.image(), symbol.label)
                }
            }
        }
    }
    if (pickingApp) AppPicker(app, { pickingApp = false }) { select(RuleIcon.App(it)) }
}
