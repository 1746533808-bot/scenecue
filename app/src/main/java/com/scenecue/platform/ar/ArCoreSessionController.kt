package com.scenecue.platform.ar

import android.content.Context
import com.google.ar.core.CameraConfig
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialSessionState
import com.scenecue.spatial.contract.SpatialTier

data class ArCoreSessionSetup(
    val session: Session,
    val capabilities: SpatialCapabilities,
    val appliedConfig: Config,
    val configSupported: Boolean,
    val depthAutoSupported: Boolean,
    val depthRawSupported: Boolean,
    val cameraConfig: CameraConfig?,
    val supportedCameraConfigs: List<CameraConfig>
)

/**
 * Owns the lifecycle/configuration of the ARCore Session. CameraX is mutually exclusive with
 * this controller's session because only one physical camera owner is allowed; the hosting
 * Activity/coordinator must pause/release CameraX before resuming this session.
 */
class ArCoreSessionController(private val context: Context) {

    var session: Session? = null
        private set
    @Volatile
    var sessionState: SpatialSessionState = SpatialSessionState.INACTIVE
        private set
    var capabilities: SpatialCapabilities = SpatialCapabilities(
        tier = SpatialTier.UNSUPPORTED,
        arCoreInstalled = false,
        depthSupported = false,
        concurrentVideoSupported = false,
        reason = "not initialized"
    )
        private set
    var appliedConfig: Config? = null
        private set
    var configSupported: Boolean = false
        private set
    var depthAutoSupported: Boolean = false
        private set
    var depthRawSupported: Boolean = false
        private set
    var cameraConfig: CameraConfig? = null
        private set
    var supportedCameraConfigs: List<CameraConfig> = emptyList()
        private set

    /**
     * Creates and configures a Session with plane finding + Depth API (when supported).
     * Must be called when the app owns the camera permission and CameraX is not active.
     */
    fun open(): ArCoreSessionSetup {
        sessionState = SpatialSessionState.INITIALIZING
        val created = try {
            Session(context)
        } catch (e: Throwable) {
            sessionState = SpatialSessionState.ERROR
            throw e
        }
        try {
            return configureAndStore(created)
        } catch (e: Throwable) {
            sessionState = SpatialSessionState.ERROR
            runCatching { created.close() }
            throw e
        }
    }

    private fun configureAndStore(created: Session): ArCoreSessionSetup {
        val config = Config(created)
        config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
        config.focusMode = Config.FocusMode.AUTO
        config.lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
        val auto = created.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
        val raw = created.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)
        depthAutoSupported = auto
        depthRawSupported = raw
        config.depthMode = when {
            auto -> Config.DepthMode.AUTOMATIC
            raw -> Config.DepthMode.RAW_DEPTH_ONLY
            else -> Config.DepthMode.DISABLED
        }
        created.configure(config)
        var supported = created.isSupported(config)
        if (!supported && config.depthMode != Config.DepthMode.DISABLED) {
            config.depthMode = Config.DepthMode.DISABLED
            created.configure(config)
            supported = created.isSupported(config)
        }
        val applied = created.config
        val camCfg = runCatching { created.cameraConfig }.getOrNull()
        val supportedCamCfgs = runCatching { created.supportedCameraConfigs }
            .getOrDefault(emptyList())
        val depthEnabled = applied.depthMode != Config.DepthMode.DISABLED
        val caps = SpatialCapabilities(
            tier = if (depthEnabled) SpatialTier.AR_DEPTH else SpatialTier.AR_6DOF,
            arCoreInstalled = true,
            depthSupported = auto || raw,
            concurrentVideoSupported = false,
            reason = "session configured; depthMode=${applied.depthMode}; configSupported=$supported"
        )
        session = created
        appliedConfig = applied
        configSupported = supported
        cameraConfig = camCfg
        supportedCameraConfigs = supportedCamCfgs
        capabilities = caps
        sessionState = SpatialSessionState.RUNNING
        return ArCoreSessionSetup(
            session = created,
            capabilities = caps,
            appliedConfig = applied,
            configSupported = supported,
            depthAutoSupported = auto,
            depthRawSupported = raw,
            cameraConfig = camCfg,
            supportedCameraConfigs = supportedCamCfgs
        )
    }

    fun pause() {
        if (session != null && sessionState == SpatialSessionState.RUNNING) {
            sessionState = SpatialSessionState.PAUSED
        }
        runCatching { session?.pause() }
    }

    fun markDegraded() {
        if (session != null) sessionState = SpatialSessionState.DEGRADED
    }

    fun close() {
        val current = session
        session = null
        runCatching { current?.pause() }
        runCatching { current?.close() }
        sessionState = SpatialSessionState.INACTIVE
    }

    fun formatCameraConfig(config: CameraConfig): String = runCatching {
        val image = config.imageSize
        val texture = config.textureSize
        val fps = config.fpsRange
        "id=${config.cameraId} image=${image.width}x${image.height} texture=${texture.width}x${texture.height} " +
            "fps=${fps.lower}..${fps.upper} facing=${config.facingDirection} " +
            "depthSensor=${config.depthSensorUsage} stereo=${config.stereoCameraUsage}"
    }.getOrElse { config.toString() }
}
