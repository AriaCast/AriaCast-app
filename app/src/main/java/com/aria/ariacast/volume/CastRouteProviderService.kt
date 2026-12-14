package com.aria.ariacast.volume

import android.media.MediaRoute2Info
import android.media.MediaRoute2ProviderService
import android.media.RoutingSessionInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import com.aria.ariacast.PacketDirection
import com.aria.ariacast.PacketLogger
import com.aria.ariacast.PacketType

/**
 * Publishes the cast target as a media route, so AriaCast can hold a MediaRouter2 routing
 * session for it while casting.
 *
 * Why: on Android 12L to 15, a *remote* media session (setPlaybackToRemote) only receives
 * the hardware volume keys if the device's config_volumeAdjustmentForRemoteGroupSessions is
 * true, or if the app owning it has a non-system routing session (13/12L: with one selected
 * route; 14/15: with variable volume). Pixels and several other builds set that flag false,
 * so without a routing session the keys never reach the receiver there.
 *
 * There is exactly one route, and its session always has exactly that one route selected,
 * even for a multiroom group: AriaCast fans the volume out to every speaker itself.
 *
 * The system binds this service (exported, but its binder only accepts calls from the system
 * uid); [CastRouteState] holds what to publish, which the service may only learn after it
 * starts, since it is bound on demand.
 */
@RequiresApi(Build.VERSION_CODES.R)
class CastRouteProviderService : MediaRoute2ProviderService() {

    override fun onCreate() {
        super.onCreate()
        CastRouteState.attach(this)
    }

    override fun onDestroy() {
        CastRouteState.detach(this)
        super.onDestroy()
    }

    /** Publishes the current route (or none) and updates the live session's volume. */
    internal fun publish(target: CastRouteState.Target?) {
        notifyRoutes(listOfNotNull(target?.let(::routeInfo)))
        val live = getAllSessionInfo()
        if (target == null) {
            live.forEach { notifySessionReleased(it.id) }
            return
        }
        live.forEach { notifySessionUpdated(sessionInfo(it.id, it.clientPackageName, target)) }
    }

    override fun onCreateSession(requestId: Long, packageName: String, routeId: String, sessionHints: Bundle?) {
        val target = CastRouteState.target
        if (target == null || routeId != ROUTE_ID || packageName != this.packageName) {
            log("Route session refused (route=$routeId, client=$packageName, casting=${target != null})")
            notifyRequestFailed(requestId, REASON_ROUTE_NOT_AVAILABLE)
            return
        }
        // One session at a time: a new transfer replaces any leftover one.
        getAllSessionInfo().forEach { notifySessionReleased(it.id) }
        val id = "aria-session-${++sessionCounter}"
        notifySessionCreated(requestId, sessionInfo(id, packageName, target))
        log("Route session $id created for ${target.name}")
    }

    override fun onReleaseSession(requestId: Long, sessionId: String) {
        if (getSessionInfo(sessionId) != null) notifySessionReleased(sessionId)
        log("Route session $sessionId released")
    }

    override fun onSetRouteVolume(requestId: Long, routeId: String, volume: Int) {
        log("Route volume -> $volume/${CastRouteState.MAX_VOLUME} (system volume UI)")
        CastRouteState.onSystemVolumeRequest(volume)
    }

    override fun onSetSessionVolume(requestId: Long, sessionId: String, volume: Int) {
        log("Route session volume -> $volume/${CastRouteState.MAX_VOLUME} (system volume UI)")
        CastRouteState.onSystemVolumeRequest(volume)
    }

    // A single fixed route: there is nothing to select, deselect or transfer between.
    override fun onSelectRoute(requestId: Long, sessionId: String, routeId: String) =
        notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    override fun onDeselectRoute(requestId: Long, sessionId: String, routeId: String) =
        notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    override fun onTransferToRoute(requestId: Long, sessionId: String, routeId: String) {
        if (routeId != ROUTE_ID) notifyRequestFailed(requestId, REASON_ROUTE_NOT_AVAILABLE)
    }

    private fun routeInfo(target: CastRouteState.Target): MediaRoute2Info =
        MediaRoute2Info.Builder(ROUTE_ID, target.name)
            .addFeature(FEATURE)
            .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
            .setVolumeMax(CastRouteState.MAX_VOLUME)
            .setVolume(target.volume)
            .setConnectionState(MediaRoute2Info.CONNECTION_STATE_CONNECTED)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    setType(if (target.group) MediaRoute2Info.TYPE_GROUP else MediaRoute2Info.TYPE_REMOTE_SPEAKER)
                    // Only AriaCast itself has any use for this route: keep it out of other
                    // apps' route lists and output switchers.
                    setVisibilityRestricted(setOf(packageName))
                }
            }
            .build()

    private fun sessionInfo(id: String, clientPackage: String, target: CastRouteState.Target): RoutingSessionInfo =
        RoutingSessionInfo.Builder(id, clientPackage)
            .setName(target.name)
            .addSelectedRoute(ROUTE_ID)
            .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
            .setVolumeMax(CastRouteState.MAX_VOLUME)
            .setVolume(target.volume)
            .build()

    private fun log(message: String) {
        Log.d(TAG, message)
        PacketLogger.log(PacketDirection.IN, PacketType.CONTROL, "Volume keys: $message")
    }

    companion object {
        private const val TAG = "CastRouteProvider"
        /** A feature only AriaCast asks for, so no other app ever lists this route. */
        const val FEATURE = "com.aria.ariacast.feature.CAST_TARGET"
        const val ROUTE_ID = "aria_cast_target"
        private var sessionCounter = 0
    }
}

/**
 * What [CastRouteProviderService] publishes: set by AudioCastService while casting, read by
 * the provider whenever the system binds it. Everything runs on the main thread.
 */
object CastRouteState {
    const val MAX_VOLUME = 30

    data class Target(val name: String, val group: Boolean, val volume: Int)

    @Volatile var target: Target? = null
        private set

    /** Called with a 0..[MAX_VOLUME] volume asked for by the system volume UI. */
    @Volatile var volumeRequestListener: ((Int) -> Unit)? = null

    private var provider: Any? = null
    private val main = Handler(Looper.getMainLooper())

    fun set(target: Target?) = main.post {
        this.target = target
        publish()
    }

    fun setVolume(volume: Int) = main.post {
        val t = target ?: return@post
        if (t.volume == volume) return@post
        target = t.copy(volume = volume)
        publish()
    }

    internal fun onSystemVolumeRequest(volume: Int) {
        val v = volume.coerceIn(0, MAX_VOLUME)
        target?.let { target = it.copy(volume = v) }
        volumeRequestListener?.invoke(v)
        publish()
    }

    internal fun attach(service: Any) {
        provider = service
        publish()
    }

    internal fun detach(service: Any) {
        if (provider === service) provider = null
    }

    private fun publish() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        (provider as? CastRouteProviderService)?.publish(target)
    }
}
