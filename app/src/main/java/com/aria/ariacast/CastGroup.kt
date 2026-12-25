package com.aria.ariacast

import org.json.JSONArray
import org.json.JSONObject

/** A speaker saved in a [CastGroup]. */
data class GroupMember(val key: String, val name: String, val host: String, val platform: String?) {
    constructor(server: Server) : this(server.speakerKey, server.name, server.host, server.platform)

    /** Its port or control URL may have changed since it was saved, so its name is tried as well. */
    fun find(servers: List<Server>): Server? =
        servers.firstOrNull { it.speakerKey == key } ?: SpeakerQuery(host, platform, name = name).find(servers.filter { it.host == host })
}

/**
 * Speakers to play to together.
 *
 * @property legacyHosts set for a group saved by a version that stored only addresses, which
 *   means every speaker found on them.
 */
data class CastGroup(
    val name: String,
    val members: List<GroupMember>,
    val legacyHosts: List<String> = emptyList(),
) {
    val size: Int get() = members.size + legacyHosts.size

    /** The speakers of this group among [servers]. */
    fun online(servers: List<Server>): List<Server> =
        (members.mapNotNull { it.find(servers) } + servers.filter { it.host in legacyHosts }).distinctBy { it.speakerKey }

    fun toJson(): String = JSONObject().apply {
        put("name", name)
        // Read by versions that know only addresses, which fail without it.
        put("hosts", JSONArray((legacyHosts + members.map { it.host }).distinct()))
        if (members.isNotEmpty()) put("speakers", JSONArray(members.map {
            JSONObject().put("key", it.key).put("name", it.name).put("host", it.host).put("platform", it.platform)
        }))
    }.toString()

    companion object {
        fun fromJson(json: String): CastGroup {
            val obj = JSONObject(json)
            val name = obj.getString("name")
            val speakers = obj.optJSONArray("speakers")
            if (speakers == null) {
                val hosts = obj.getJSONArray("hosts")
                return CastGroup(name, emptyList(), (0 until hosts.length()).map { hosts.getString(it) })
            }
            return CastGroup(name, (0 until speakers.length()).map { i ->
                val s = speakers.getJSONObject(i)
                GroupMember(s.getString("key"), s.getString("name"), s.getString("host"), if (s.isNull("platform")) null else s.getString("platform"))
            })
        }
    }
}
