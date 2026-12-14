package com.aria.ariacast.volume

import android.media.session.PlaybackState
import com.aria.ariacast.volume.LocalVolumeFallback.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeKeyPolicyTest {

    @Test
    fun `entering playing from paused or none bumps priority`() {
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PAUSED, PlaybackState.STATE_PLAYING))
        assertTrue(VolumeKeyPolicy.bumpsPriority(null, PlaybackState.STATE_PLAYING))
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_STOPPED, PlaybackState.STATE_BUFFERING))
    }

    @Test
    fun `playing again or buffering to playing does not bump priority`() {
        assertFalse(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PLAYING))
        assertFalse(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_BUFFERING, PlaybackState.STATE_PLAYING))
        assertFalse(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING))
        assertFalse(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED))
    }

    @Test
    fun `skipping always bumps, and skipping to playing bumps again`() {
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PLAYING, PlaybackState.STATE_SKIPPING_TO_NEXT))
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS))
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_PLAYING))
    }

    @Test
    fun `the reassert sequence from playing bumps on both steps`() {
        val via = VolumeKeyPolicy.REASSERT_VIA_STATE
        assertTrue(VolumeKeyPolicy.bumpsPriority(PlaybackState.STATE_PLAYING, via))
        assertTrue(VolumeKeyPolicy.bumpsPriority(via, PlaybackState.STATE_PLAYING))
    }
}

class LocalVolumeFallbackTest {

    @Test
    fun `a key press on the parked stream is applied`() {
        val f = LocalVolumeFallback(parkLevel = 0)
        assertEquals(Decision.Apply(1), f.onLocalVolumeChanged(0, 1, nowMs = 1_000))
    }

    @Test
    fun `the restore echo is not taken for a key press`() {
        val f = LocalVolumeFallback(parkLevel = 0)
        f.onLocalVolumeChanged(0, 1, 1_000)
        f.willRestore()
        assertTrue(f.onLocalVolumeChanged(1, 0, 1_010) is Decision.Ignore)
        // With no restore pending, the same change is a real volume-down key.
        assertEquals(Decision.Apply(-1), f.onLocalVolumeChanged(1, 0, 2_000))
    }

    @Test
    fun `a second key before the restore lands still counts once`() {
        val f = LocalVolumeFallback(parkLevel = 0)
        assertEquals(Decision.Apply(1), f.onLocalVolumeChanged(0, 1, 1_000))
        f.willRestore()
        assertEquals(Decision.Apply(1), f.onLocalVolumeChanged(1, 2, 1_005))
        assertTrue(f.onLocalVolumeChanged(2, 0, 1_010) is Decision.Ignore)
    }

    @Test
    fun `a stream change right after a provider event in the same direction is a duplicate`() {
        val f = LocalVolumeFallback(parkLevel = 0, dedupeWindowMs = 150)
        f.onProviderEvent(+1, nowMs = 1_000)
        assertEquals(Decision.Duplicate(1), f.onLocalVolumeChanged(0, 1, 1_050))
    }

    @Test
    fun `opposite direction or outside the window is not a duplicate`() {
        val f = LocalVolumeFallback(parkLevel = 1, dedupeWindowMs = 150)
        f.onProviderEvent(+1, nowMs = 1_000)
        assertEquals(Decision.Apply(-1), f.onLocalVolumeChanged(1, 0, 1_050))
        assertEquals(Decision.Apply(1), f.onLocalVolumeChanged(1, 2, 1_500))
    }

    @Test
    fun `reset forgets pending restores`() {
        val f = LocalVolumeFallback(parkLevel = 0)
        f.willRestore()
        f.reset()
        assertEquals(Decision.Apply(-1), f.onLocalVolumeChanged(1, 0, 1_000))
    }
}
