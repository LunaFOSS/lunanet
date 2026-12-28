package com.lunanet.app

internal const val ON_DEMAND = "onDemand"
internal const val DEFAULT_IDLE_MINUTES = 5
internal const val MAX_VPN_TIMER_MINUTES = 1440

internal fun Doc.onDemandIds() = optJSONObject(ON_DEMAND)?.keys()?.asSequence().orEmpty()

// Turning a VPN off or making it the fixed default suspends its idle timer.
// Retain the preference so switching back restores the previous behavior.
internal fun Doc.savedIdleMinutes(id: String): Int = optJSONObject(ON_DEMAND)?.optInt(id, 0) ?: 0

internal fun Doc.onDemandMinutes(id: String): Int {
    val minutes = savedIdleMinutes(id)
    return if (minutes > 0 && id != internet && id in activeIds) minutes else 0
}

internal fun Doc.withIdleMinutes(id: String, minutes: Int): Doc {
    require(minutes in 0..MAX_VPN_TIMER_MINUTES)
    if (savedIdleMinutes(id) == minutes) return this
    val next = (optJSONObject(ON_DEMAND) ?: Doc()).change(id to minutes.takeIf { it > 0 })
    return change(ON_DEMAND to next.takeIf { it.length() > 0 })
}

internal fun Doc.checkOnDemand() {
    val configured = profiles.filter { it.has(ON_DEMAND) }
    if (configured.isEmpty()) return
    val vpnIds = connections.filter { it.isVpn }.mapTo(hashSetOf()) { it.id }
    for (profile in configured) {
        val timers = requireNotNull(profile.optJSONObject(ON_DEMAND))
        for (id in timers.keys()) {
            val minutes = timers.get(id)
            require(id in vpnIds && minutes is Int && minutes in 1..MAX_VPN_TIMER_MINUTES)
        }
    }
}
