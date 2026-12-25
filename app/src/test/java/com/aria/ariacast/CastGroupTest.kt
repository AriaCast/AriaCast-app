package com.aria.ariacast

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) // for the real org.json
@Config(sdk = [34], application = android.app.Application::class)
class CastGroupTest {
    private fun server(name: String, platform: String, port: Int, extra: String? = null, host: String = "10.0.0.1") =
        Server(name, host, port, "1.0", listOf("pcm"), 48000, 2, platform, extra)

    private fun dlna(name: String, udn: String, port: Int) =
        server(name, "DLNA", 0, ExtraFields.join(listOf("av_control" to "http://10.0.0.1:$port/ctl", "udn" to udn)))

    private val livingRoom = dlna("Living room", "uuid:l", 8298)
    private val kitchen = dlna("Kitchen", "uuid:k", 8299)

    private fun saved(vararg s: Server) = CastGroup.fromJson(CastGroup("G", s.map(::GroupMember)).toJson())

    @Test fun aGroupPlaysOnlyToItsOwnSpeakerOnASharedHost() {
        val group = saved(kitchen)
        assertEquals(listOf(kitchen), group.online(listOf(livingRoom, kitchen)))
        assertEquals(emptyList<Server>(), group.online(listOf(livingRoom)))
        assertEquals(1, group.size)
    }

    @Test fun bothSpeakersOfAHostCanBeInOneGroup() {
        assertEquals(listOf(livingRoom, kitchen), saved(livingRoom, kitchen).online(listOf(kitchen, livingRoom)))
    }

    @Test fun membersAreFoundAfterTheirPortChanged() {
        val moved = dlna("Kitchen", "uuid:k", 8305)
        assertEquals(listOf(moved), saved(kitchen).online(listOf(livingRoom, moved)))
        val airplay = server("Radio", "AirPlay", 5000)
        assertEquals(listOf(airplay.copy(port = 5001)), saved(airplay).online(listOf(airplay.copy(port = 5001))))
    }

    @Test fun aSpeakerWithTheSameNameElsewhereIsNotAMember() {
        assertEquals(emptyList<Server>(), saved(kitchen).online(listOf(server("Kitchen", "DLNA", 0, host = "10.0.0.2"))))
    }

    @Test fun groupsSavedWithOnlyAddressesKeepWorking() {
        val old = CastGroup.fromJson("""{"name":"Old","hosts":["10.0.0.1","10.0.0.9"]}""")
        assertEquals(listOf(livingRoom, kitchen), old.online(listOf(livingRoom, kitchen)))
        assertEquals(2, old.size)
        assertEquals(old, CastGroup.fromJson(old.toJson()))
    }

    @Test fun olderVersionsCanReadANewGroup() {
        val hosts = JSONObject(CastGroup("G", listOf(GroupMember(livingRoom), GroupMember(kitchen))).toJson()).getJSONArray("hosts")
        assertEquals("""["10.0.0.1"]""", hosts.toString())
    }
}
