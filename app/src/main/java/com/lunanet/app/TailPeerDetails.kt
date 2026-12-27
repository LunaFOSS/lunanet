package com.lunanet.app

import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable

internal fun Doc.tailPathLabel(): String {
    val path = optJSONObject("Path")
    return when {
        optBoolean("Expired") -> "Key expired"
        !optBoolean("Online") -> "Offline"
        path?.optBoolean("Active") != true -> "Online · No active Tailscale link"
        text("Endpoint").isNotEmpty() -> "Direct over Tailscale"
        path.text("PeerRelay").isNotEmpty() -> "Peer relay"
        path.text("Relay").isNotEmpty() -> "DERP relay · ${path.text("Relay")}"
        else -> "Online · Path unknown"
    }
}

@Composable
internal fun TailPeerDetails(peer: Doc) {
    DetailField("Tailscale", peer.tailPathLabel())
    val path = peer.optJSONObject("Path") ?: return
    if (peer.optBoolean("Online") && path.optBoolean("Active")) {
        val direct = peer.text("Endpoint")
        val endpoint = direct.ifEmpty { path.text("PeerRelay") }
        if (endpoint.isNotEmpty()) {
            DetailField(if (direct.isNotEmpty()) "Endpoint" else "Relay endpoint", endpoint)
            AddressLocations("Endpoint location", listOf(endpoint))
        }
        path.optLong("TCPConnectMs").takeIf { it > 0 }?.let { DetailField("Last TCP connect", "$it ms") }
    }
    path.optLong("LastSeen").takeIf { it > 0 }?.let { DetailField("Last online", timestamp(it)) }
    path.optLong("LastWrite").takeIf { it > 0 }?.let { DetailField("Last sent", timestamp(it)) }
    path.optLong("LastHandshake").takeIf { it > 0 }?.let { DetailField("Last handshake", timestamp(it)) }
    DetailField("Session protocol", path.text("Protocol"))
    val down = path.optLong("RxBytes")
    val up = path.optLong("TxBytes")
    if (down > 0 || up > 0) {
        HorizontalDivider()
        DetailField("Tailscale traffic", "↓ ${trafficBytes(down)}  ·  ↑ ${trafficBytes(up)}")
    }
}
