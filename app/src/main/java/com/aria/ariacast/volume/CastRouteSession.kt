package com.aria.ariacast.volume

import android.content.Context
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.aria.ariacast.PacketDirection
import com.aria.ariacast.PacketLogger
import com.aria.ariacast.PacketType

/**
 * AriaCast's own MediaRouter2 client: while casting it transfers to the route published by
 * [CastRouteProviderService], which gives the app the non-system routing session Android
 * 12L-15 need before a remote media session may take the volume keys. [onController] gets
 * the routing controller's id once the transfer is done (for VolumeProvider's
 * volumeControlId), and null when the session ends.
 */
@RequiresApi(Build.VERSION_CODES.R)
class CastRouteSession(
    context: Context,
    private val onController: (controllerId: String?) -> Unit,
) {
    private val router = MediaRouter2.getInstance(context.applicationContext)
    private val executor = ContextCompat.getMainExecutor(context)
    private var started = false
    private var transferRequested = false
    private var controller: MediaRouter2.RoutingController? = null

    private val routeCallback = object : MediaRouter2.RouteCallback() {
        override fun onRoutesAdded(routes: List<MediaRoute2Info>) = maybeTransfer()
        override fun onRoutesChanged(routes: List<MediaRoute2Info>) = maybeTransfer()
    }

    private val transferCallback = object : MediaRouter2.TransferCallback() {
        override fun onTransfer(oldController: MediaRouter2.RoutingController, newController: MediaRouter2.RoutingController) {
            if (!started) { newController.release(); return }
            if (newController.isOurs()) {
                controller = newController
                log("Routing session ready (${newController.id}, ${newController.selectedRoutes.size} route selected)")
                onController(newController.id)
            }
        }

        override fun onTransferFailure(requestedRoute: MediaRoute2Info) {
            transferRequested = false
            log("Routing session transfer to ${requestedRoute.name} failed")
        }

        override fun onStop(stopped: MediaRouter2.RoutingController) {
            if (stopped.id != controller?.id) return
            controller = null
            transferRequested = false
            log("Routing session stopped by the system")
            onController(null)
        }
    }

    fun start() {
        if (started) return
        started = true
        router.registerRouteCallback(executor, routeCallback,
            RouteDiscoveryPreference.Builder(listOf(CastRouteProviderService.FEATURE), true).build())
        router.registerTransferCallback(executor, transferCallback)
        maybeTransfer()
    }

    fun stop() {
        if (!started) return
        started = false
        router.unregisterRouteCallback(routeCallback)
        val had = controller
        controller = null
        transferRequested = false
        // Back to the phone's own (system) route; releases the routing session.
        try { router.stop() } catch (e: Exception) { Log.w(TAG, "MediaRouter2.stop failed", e) }
        router.unregisterTransferCallback(transferCallback)
        if (had != null) {
            log("Routing session released")
            onController(null)
        }
    }

    private fun maybeTransfer() {
        if (!started || transferRequested || controller != null) return
        val route = router.routes.firstOrNull { it.id.endsWith(CastRouteProviderService.ROUTE_ID) && it.features.contains(CastRouteProviderService.FEATURE) }
            ?: return
        transferRequested = true
        log("Transferring to route ${route.name}")
        router.transferTo(route)
    }

    private fun MediaRouter2.RoutingController.isOurs() =
        selectedRoutes.any { it.features.contains(CastRouteProviderService.FEATURE) }

    private fun log(message: String) {
        Log.d(TAG, message)
        PacketLogger.log(PacketDirection.OUT, PacketType.CONTROL, "Volume keys: $message")
    }

    companion object { private const val TAG = "CastRouteSession" }
}
