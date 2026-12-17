package com.scenecue.platform.ar

import android.content.Context
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialTier

/**
 * Startup-safe ARCore capability probe. Never throws to the caller and never starts/stops
 * a camera session; it only inspects availability and (when installed) creates a short-lived
 * Session to check Depth API support before closing it.
 */
class ArCoreCapabilityProbe(private val context: Context) {

    fun availability(): ArCoreApk.Availability = runCatching {
        ArCoreApk.getInstance().checkAvailability(context)
    }.getOrDefault(ArCoreApk.Availability.UNKNOWN_ERROR)

    fun probeAvailability(): SpatialCapabilities {
        val availability = availability()
        val installed = availability == ArCoreApk.Availability.SUPPORTED_INSTALLED
        return SpatialCapabilities(
            tier = if (installed) SpatialTier.AR_6DOF else SpatialTier.UNSUPPORTED,
            arCoreInstalled = installed,
            depthSupported = false,
            concurrentVideoSupported = false,
            reason = "availability-only probe: ${availability.name}; depth not probed"
        )
    }

    fun probe(): SpatialCapabilities {
        val availability = availability()
        val installed = availability == ArCoreApk.Availability.SUPPORTED_INSTALLED
        if (availability.isUnsupported) {
            return SpatialCapabilities(
                tier = SpatialTier.UNSUPPORTED,
                arCoreInstalled = false,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = "ARCore availability=${availability.name}"
            )
        }
        if (!installed) {
            return SpatialCapabilities(
                tier = SpatialTier.UNSUPPORTED,
                arCoreInstalled = false,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = "ARCore not installed/up-to-date (availability=${availability.name})"
            )
        }
        var depthSupported = false
        var reason = "ARCore session capability probe failed"
        try {
            val session = Session(context)
            try {
                val auto = session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                val raw = session.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)
                depthSupported = auto || raw
                reason = "availability=SUPPORTED_INSTALLED depthAuto=$auto depthRaw=$raw"
            } finally {
                runCatching { session.close() }
            }
        } catch (e: Throwable) {
            reason = "ARCore installed but session probe failed: ${e.javaClass.simpleName}: ${e.message}"
        }
        return SpatialCapabilities(
            tier = if (depthSupported) SpatialTier.AR_DEPTH else SpatialTier.AR_6DOF,
            arCoreInstalled = true,
            depthSupported = depthSupported,
            concurrentVideoSupported = false,
            reason = reason
        )
    }
}
