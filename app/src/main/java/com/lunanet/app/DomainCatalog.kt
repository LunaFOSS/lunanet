package com.lunanet.app

internal enum class DomainCategory(
    val key: String, val title: String, val purpose: String, val tracking: Boolean = false,
) {
    ADS("advertising", "Advertising", "Delivers ads or measures how people interact with them.", true),
    APP("mobile_analytics", "Mobile analytics", "Measures app usage and performance.", true),
    WEB("site_analytics", "Website analytics", "Measures visits and activity on websites.", true),
    TELEMETRY("telemetry", "Telemetry", "Reports how software or devices are working.", true),
    ADULT_ADS("pornvertising", "Adult advertising", "Delivers ads on adult websites.", true),
    MEDIA("audio_video_player", "Audio and video", "Plays or delivers audio and video."),
    CDN("cdn", "Content delivery", "Distributes files such as images, scripts and fonts."),
    HOSTING("hosting", "Hosting", "Hosts sites or services for other organizations."),
    SOCIAL("social_media", "Social media", "Provides social features such as sharing and embedded posts."),
    SUPPORT("customer_interaction", "Customer support", "Provides chat, messaging or support tools."),
    COMMENTS("comments", "Comments", "Handles comments and reviews."),
    CONSENT("consent", "Consent", "Manages privacy and cookie choices."),
    ESSENTIAL("essential", "Site features", "Provides site features such as tag management and privacy notices."),
    EXTENSIONS("extensions", "Extensions", "Supports browser extensions."),
    EMAIL("email", "Email", "Provides webmail or other email services."),
    OTHER("misc", "Other services", ""),
    UNKNOWN("unknown", "Unspecified purpose", "");

    companion object {
        private val keys = entries.associateBy { it.key }
        fun find(key: String) = keys[key]
    }
}

internal data class DomainMatch(
    val domain: String, val category: DomainCategory, val companyId: String, val company: String, val service: String,
    val trackerPage: String?,
) {
    val typicalUse: String get() = when (domain) {
        "fcm.googleapis.com" -> "Sends push notifications through Firebase Cloud Messaging."
        "app-measurement.com" -> "Measures app usage and events with Firebase Analytics."
        "crashlytics.com", "sentry.io" -> "Reports crashes and errors to developers."
        "google.com" -> "Includes Google Search and other Google services."
        "facebook.com" -> "Includes social networking, sign-in and advertising."
        else -> category.purpose
    }
}

// The engine and Activity share one packaged index. Display-only matches
// (including inferred names) are never supplied to the routing engine.
internal class DomainCatalog private constructor(private val names: Map<String, DomainMatch>) {
    fun companies(category: String) = names.values.asSequence()
        .filter { it.companyId.isNotEmpty() && (category.isEmpty() || it.category.key == category) }
        .distinctBy { it.companyId }.sortedBy { it.company.lowercase() }
        .associate { it.companyId to it.company }

    fun categories(company: String): Map<String, String> {
        val keys = names.values.asSequence().filter { it.companyId == company }.map { it.category.key }.toSet()
        return DomainCategory.entries.filter { company.isEmpty() || it.key in keys }.associate { it.key to it.title }
    }

    fun entries(category: String, company: String) = names.values.filter {
        (category.isEmpty() || it.category.key == category) && (company.isEmpty() || it.companyId == company)
    }.sortedBy { it.domain }

    fun lookup(name: String): DomainMatch? {
        if (name.length !in 1..254) return null
        var host = name.removeSuffix(".").lowercase()
        if (host.length > 253 || !validHost.matches(host)) return null
        while (true) {
            names[host]?.let { return it }
            val dot = host.indexOf('.')
            if (dot < 0) return null
            host = host.substring(dot + 1)
        }
    }

    companion object {
        private const val LABEL = "[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?"
        private val validHost = Regex("$LABEL(?:\\.$LABEL)+")
        val bundled by lazy { parse(Native.request("domainCatalog").getString("text")) }

        fun parse(tsv: String): DomainCatalog {
            val names = HashMap<String, DomainMatch>()
            for (line in tsv.lineSequence()) {
                if (line.isEmpty()) continue
                val fields = line.split('\t')
                val (domain, key, id, company, service) = fields
                names[domain] = DomainMatch(domain, requireNotNull(DomainCategory.find(key)), id, company, service,
                    fields[5].takeUnless { it == "-" })
            }
            return DomainCatalog(names)
        }
    }
}
