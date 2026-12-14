package com.aria.ariacast.volume

import android.media.session.PlaybackState

/**
 * Rules for routing the hardware volume keys to the receiver while casting (issues #68, #70).
 *
 * Android sends a volume key to the highest-priority *active* media session that can take
 * it (MediaSessionStack.getDefaultVolumeSession). A session moves to the top of that stack
 * only on some playback-state changes (MediaSessionRecord.setPlaybackState):
 *  - entering FAST_FORWARDING, REWINDING, SKIPPING_TO_PREVIOUS or SKIPPING_TO_NEXT, from any state;
 *  - entering BUFFERING, CONNECTING or PLAYING from a state that is none of those three.
 * Setting PLAYING again while already PLAYING, or BUFFERING -> PLAYING, moves nothing.
 */
object VolumeKeyPolicy {

    private val ALWAYS_PRIORITY_STATES = setOf(
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
    )

    private val TRANSITION_PRIORITY_STATES = setOf(
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_CONNECTING,
        PlaybackState.STATE_PLAYING,
    )

    /**
     * Whether a session going from [oldState] to [newState] was pushed to the top of the
     * stack: the same test as AOSP's MediaSessionRecord (shouldUpdatePriority). A null
     * [oldState] (no state yet) counts as STATE_NONE.
     */
    fun bumpsPriority(oldState: Int?, newState: Int): Boolean =
        newState in ALWAYS_PRIORITY_STATES ||
            ((oldState ?: PlaybackState.STATE_NONE) !in TRANSITION_PRIORITY_STATES && newState in TRANSITION_PRIORITY_STATES)

    /**
     * The state AriaCast's session passes through to take the top of the stack back without
     * ever being inactive: SKIPPING_TO_NEXT always bumps, and SKIPPING_TO_NEXT -> PLAYING
     * bumps again. (BUFFERING -> PLAYING does not; PAUSED -> PLAYING would, but the session
     * would be inactive for a moment, and a key pressed then would go to the phone.)
     */
    const val REASSERT_VIA_STATE = PlaybackState.STATE_SKIPPING_TO_NEXT
}

/**
 * The fallback for volume keys that still reach the phone's own music stream while it is
 * parked (muted) during system-audio capture: each change of that stream is turned into
 * receiver steps, then the stream is put back. Pure logic, so it can be unit-tested; the
 * service supplies the clock and does the actual volume calls.
 *
 * Dedupe: the system sends one volume key either to a media session (our VolumeProvider)
 * or to a stream, never both, so normally nothing counts twice. Some vendor builds have been
 * seen doing both; a stream change in the same direction within [dedupeWindowMs] of a
 * VolumeProvider event is therefore treated as the same key press.
 */
class LocalVolumeFallback(
    /** The level the phone's music stream is kept at while casting. */
    val parkLevel: Int,
    private val dedupeWindowMs: Long = DEFAULT_DEDUPE_WINDOW_MS,
) {
    sealed class Decision {
        /** Not a key press: our own restore echoing back, or no change. Do nothing. */
        data class Ignore(val reason: String) : Decision()
        /** Already counted by the VolumeProvider: only put the stream back. */
        data class Duplicate(val delta: Int) : Decision()
        /** A key press that reached the phone: apply [delta] receiver steps, then put the stream back. */
        data class Apply(val delta: Int) : Decision()
    }

    private var lastProviderEventAt = Long.MIN_VALUE / 2
    private var lastProviderDirection = 0
    private var pendingRestores = 0

    @Synchronized
    fun onProviderEvent(direction: Int, nowMs: Long) {
        if (direction == 0) return
        lastProviderEventAt = nowMs
        lastProviderDirection = Integer.signum(direction)
    }

    /** Call just before setting the stream back to [parkLevel], so the echo is not taken for a key. */
    @Synchronized
    fun willRestore() { pendingRestores++ }

    @Synchronized
    fun onLocalVolumeChanged(previous: Int, current: Int, nowMs: Long): Decision {
        if (current == parkLevel && pendingRestores > 0) {
            pendingRestores--
            return Decision.Ignore("restore to park level")
        }
        val delta = current - previous
        if (delta == 0) return Decision.Ignore("no change")
        if (Integer.signum(delta) == lastProviderDirection && nowMs - lastProviderEventAt in 0..dedupeWindowMs) {
            return Decision.Duplicate(delta)
        }
        return Decision.Apply(delta)
    }

    @Synchronized
    fun reset() {
        pendingRestores = 0
        lastProviderEventAt = Long.MIN_VALUE / 2
        lastProviderDirection = 0
    }

    companion object {
        const val DEFAULT_DEDUPE_WINDOW_MS = 150L
    }
}
