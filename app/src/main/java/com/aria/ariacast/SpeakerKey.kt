package com.aria.ariacast

/**
 * Identifies one speaker among those found on the network. The address alone does not: a media
 * server can offer several DLNA renderers, and a Google Cast device its groups, on one host.
 * DLNA entries carry no port, so those are told apart by their control URL.
 */
private fun speakerKey(platform: String?, host: String, port: Int, extra: String?): String {
    val control = if (platform == "DLNA") extra?.takeIf { it.startsWith("http") } ?: ExtraFields.get(extra, "av_control") else null
    return "$platform|$host|${control ?: port}"
}

val Server.speakerKey: String get() = speakerKey(platform, host, port, extra)
val CastDestination.speakerKey: String get() = speakerKey(platform, host, port, extra)
