package com.aria.ariacast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private fun withUdn(s: Server, udn: String) = s.copy(extra = s.extra + ";" + ExtraFields.encode("udn", udn))

    @Test fun aRendererKeepsItsKeyWhenItsPortChanges() {
        assertEquals(withUdn(dlna("Kitchen", 8299), "uuid:k").speakerKey, withUdn(dlna("Kitchen", 8301), "uuid:k").speakerKey)
        assertNotEquals(withUdn(dlna("Kitchen", 8299), "uuid:k").speakerKey, withUdn(dlna("Living room", 8298), "uuid:l").speakerKey)
    }

    @Test fun onlyDlnaSpeakersOnOneHostPlayTogether() {
        assertFalse(destination(dlna("Living room", 8298)).sharesSessionWith(dlna("Kitchen", 8299)))
        assertTrue(destination(dlna("Kitchen", 8299)).sharesSessionWith(dlna("Kitchen", 8299)))
        assertTrue(destination(server("Speaker", "Google Cast", 8009)).sharesSessionWith(server("Group", "Google Cast", 32187)))
        assertFalse(destination(server("TV", "AirPlay2", 7000)).sharesSessionWith(server("TV", "Google Cast", 8009)))
    }

    @Test fun aLinkCarriesThePortADlnaSpeakerIsControlledOn() {
        assertEquals(8299, dlna("Kitchen", 8299).linkPort)
        assertEquals(0, server("Bare", "DLNA").linkPort)
        assertEquals(7000, server("TV", "AirPlay2", 7000).linkPort)
    }

    @Test fun aLinkFindsTheRightRendererByNameOrPort() {
        val both = listOf(dlna("Living room", 8298), dlna("Kitchen", 8299))
        assertEquals(both[1], SpeakerQuery("10.0.0.1", "DLNA", 0, "kitchen").find(both))
        assertEquals(both[1], SpeakerQuery("10.0.0.1", "DLNA", 8299, "My own name").find(both))
        assertEquals(both[1], SpeakerQuery("10.0.0.1", "DLNA", 8299).find(both))
    }

    @Test fun aLinkDoesNotSettleForAnotherRendererOnTheHost() {
        val livingRoom = listOf(dlna("Living room", 8298))
        val kitchen = SpeakerQuery("10.0.0.1", "DLNA", 8299, "Kitchen")
        assertNull(kitchen.find(livingRoom))
        assertNull(kitchen.findOnlyCandidate(livingRoom))
        assertNull(SpeakerQuery("10.0.0.1", "DLNA").findOnlyCandidate(livingRoom + dlna("Kitchen", 8299)))
    }

    @Test fun olderLinksStillFindTheirOnlySpeaker() {
        val tv = server("TV", "AirPlay2", 7000)
        assertEquals(tv, SpeakerQuery("10.0.0.1", "AirPlay2", 0, "My own name").find(listOf(tv)))
        val renderer = dlna("Kitchen", 8299)
        assertEquals(renderer, SpeakerQuery("10.0.0.1", "DLNA", 0, "My own name").findOnlyCandidate(listOf(renderer)))
    }
}
