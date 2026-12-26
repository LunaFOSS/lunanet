package com.lunanet.app

internal enum class AlertKind(val title: String) {
    MATCH("Any matching event"),
    APP("New app"), DOMAIN("New domain"), IP("New IP address"), COUNTRY("New country"), OPERATOR("New network operator"),
    BYTES("Total data"), UPLOAD("Data uploaded"), DOWNLOAD("Data downloaded"),
    DIRECT("Internet traffic outside the VPN"), BACKUP("Backup route used"),
    BLOCKED("Blocked event count"), SPIKE("Surge in blocked events");

    val isBytes get() = this == BYTES || this == UPLOAD || this == DOWNLOAD
    val isFirst get() = this == APP || this == DOMAIN || this == IP || this == COUNTRY || this == OPERATOR
    val isThreshold get() = isBytes || this == BLOCKED || this == SPIKE
}

internal data class ActivityAlert(
    val kind: AlertKind = AlertKind.MATCH,
    val threshold: Long = 1,
    val perApp: Boolean = false,
    val cooldownMinutes: Int = 15,
    val enabled: Boolean = true,
) {
    init {
        require(threshold > 0L && cooldownMinutes in 0..10_080)
    }

    fun supports(query: HistoryQuery) = kind != AlertKind.SPIKE || query.period.supportsComparison
}

internal fun ActivityAlert.encode() = doc(
    "kind" to kind.name, "threshold" to threshold, "perApp" to perApp,
    "cooldownMinutes" to cooldownMinutes, "enabled" to enabled,
)

internal fun decodeActivityAlert(doc: Doc): ActivityAlert {
    fun flag(name: String) = requireNotNull(doc.opt(name) as? Boolean)
    fun number(name: String): Long {
        val value = doc.opt(name)
        require(value is Int || value is Long)
        return (value as Number).toLong()
    }
    require(doc.length() == 5)
    val cooldown = number("cooldownMinutes")
    require(cooldown in 0L..10_080L)
    return ActivityAlert(
        AlertKind.valueOf(requireNotNull(doc.opt("kind") as? String)), number("threshold"),
        flag("perApp"), cooldown.toInt(), flag("enabled"),
    )
}

internal data class AlertHit(
    val view: SavedActivityView,
    val event: HistoryEntry,
    val value: String = "",
    val amount: Long = 0,
    val prior: Long = 0,
    val compared: Int = 0,
    val since: Long? = null,
)
