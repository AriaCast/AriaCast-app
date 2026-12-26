package com.aria.ariacast

/** Protocols where one address can stand for several speakers: DLNA renderers of a media server, Google Cast groups. */
private val SEVERAL_PER_HOST = setOf("DLNA", "Google Cast")

private fun avControlUrl(extra: String?): String? =
    extra?.takeIf { it.startsWith("http") } ?: ExtraFields.get(extra, "av_control")

/**
 * Identifies one speaker among those found on the network. The address alone does not: a media
 * server can offer several DLNA renderers, and a Google Cast device its groups, on one host.
 * DLNA entries carry no port, so those are told apart by their UDN, or else by their control URL.
 */
private fun speakerKey(platform: String?, host: String, port: Int, extra: String?): String {
    val renderer = if (platform == "DLNA") ExtraFields.get(extra, "udn") ?: avControlUrl(extra) else null
    return "$platform|$host|${renderer ?: port}"
}

val Server.speakerKey: String get() = speakerKey(platform, host, port, extra)
val CastDestination.speakerKey: String get() = speakerKey(platform, host, port, extra)

/**
 * Whether [server] cannot be added to a cast that already plays to this speaker. Only DLNA can
 * play to several speakers on one host: the sessions of other protocols are tracked by host.
 */
fun CastDestination.sharesSessionWith(server: Server): Boolean =
    if (platform == "DLNA") speakerKey == server.speakerKey else host == server.host && platform == server.platform

/** The port that stands for this speaker in an ariacast:// link: for DLNA the one it is controlled on. */
val Server.linkPort: Int
    get() = if (platform != "DLNA") port
    else avControlUrl(extra)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 } ?: port

/** What a link, or a client that knows no [speakerKey], says about the speaker it means. */
data class SpeakerQuery(val host: String?, val platform: String?, val port: Int = 0, val name: String? = null) {
    private val severalPerHost get() = platform in SEVERAL_PER_HOST

    /** The speaker meant, or null while [servers] only holds ones that may be another on the same host. */
    fun find(servers: List<Server>): Server? {
        val named = if (name.isNullOrEmpty()) emptyList() else servers.filter { it.platform == platform && it.name.equals(name, ignoreCase = true) }
        val onHost = onHost(servers)
        return named.firstOrNull { it.host == host } ?: named.firstOrNull()
            ?: onHost.firstOrNull { port > 0 && it.linkPort == port }
            ?: if (severalPerHost) null else onHost.firstOrNull()
    }

    /** For when [find] keeps finding nothing: the only speaker on the host, unless the port says it is another. */
    fun findOnlyCandidate(servers: List<Server>): Server? =
        onHost(servers).singleOrNull()?.takeIf { !severalPerHost || port <= 0 }

    private fun onHost(servers: List<Server>) = servers.filter { it.host == host && it.platform == platform }
}
