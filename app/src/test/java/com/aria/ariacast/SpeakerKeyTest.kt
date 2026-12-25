package com.aria.ariacast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SpeakerKeyTest {
    private fun server(name: String, platform: String, port: Int = 0, extra: String? = null) =
        Server(name, "10.0.0.1", port, "1.0", listOf("pcm"), 48000, 2, platform, extra)

    private fun destination(s: Server) = CastDestination(s.name, s.host, s.port, s.platform, extra = s.extra)

    private fun dlna(name: String, port: Int) =
        server(name, "DLNA", extra = ExtraFields.encode("av_control", "http://10.0.0.1:$port/AVTransport/control"))

    @Test fun dlnaRenderersOnOneHostAreDifferentSpeakers() {
        val livingRoom = dlna("Living room", 8298)
        val kitchen = dlna("Kitchen", 8299)
        assertNotEquals(livingRoom.speakerKey, kitchen.speakerKey)
        assertNotEquals(destination(livingRoom).speakerKey, kitchen.speakerKey)
    }

    @Test fun aDestinationMatchesTheServerItWasMadeFrom() {
        for (s in listOf(dlna("Kitchen", 8299), server("TV", "Google Cast", 8009), server("Old", "DLNA", extra = "http://10.0.0.1/ctl"), server("Bare", "DLNA"))) {
            assertEquals(s.speakerKey, destination(s).speakerKey)
        }
    }

    @Test fun aRenamedOrRedescribedRendererStaysTheSameSpeaker() {
        val before = dlna("Kitchen", 8299)
        val after = before.copy(name = "Kitchen (10.0.0.1)", extra = before.extra + ";" + ExtraFields.encode("model", "X"))
        assertEquals(before.speakerKey, after.speakerKey)
    }

    @Test fun castGroupAndItsDeviceAreDifferentSpeakers() {
        assertNotEquals(server("Speaker", "Google Cast", 8009).speakerKey, server("Group", "Google Cast", 32187).speakerKey)
    }

    @Test fun protocolsOfOneDeviceAreDifferentSpeakers() {
        assertNotEquals(server("TV", "AirPlay", 7000).speakerKey, server("TV", "AirPlay2", 7000).speakerKey)
    }
}
