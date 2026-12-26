package com.scenecue.platform.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import com.scenecue.spatial.contract.ImuAttitude
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Rotation-vector + gravity IMU attitude provider.
 * - raw roll/pitch/yaw stay in the device frame;
 * - screenRollDeg is gravity-projected in the current display orientation, so landscape and
 *   portrait both measure true screen-plane horizon tilt and ignore forward/back pitch.
 */
class ImuSensorController(context: Context) : SensorEventListener {

    private val sensorManager = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gravitySensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)

    @Volatile
    private var displayRotation: Int = Surface.ROTATION_0
    @Volatile
    private var latestRollDeg: Float = 0f
    @Volatile
    private var latestPitchDeg: Float = 0f
    @Volatile
    private var latestYawDeg: Float = 0f
    @Volatile
    private var gravityX: Float = 0f
    @Volatile
    private var gravityY: Float = 0f
    @Volatile
    private var gravityZ: Float = 0f
    @Volatile
    private var hasGravity: Boolean = false

    @Volatile
    var latest: ImuAttitude? = null
        private set

    val available: Boolean get() = rotationSensor != null || gravitySensor != null

    fun setDisplayRotation(rotation: Int) {
        if (displayRotation != rotation) {
            displayRotation = rotation
            publish()
        }
    }

    fun start() {
        val manager = sensorManager ?: return
        runCatching {
            rotationSensor?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            gravitySensor?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        }
    }

    fun stop() {
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> updateRotation(event.values)
            Sensor.TYPE_GRAVITY -> {
                val values = event.values
                if (values.size >= 3) {
                    gravityX = values[0]
                    gravityY = values[1]
                    gravityZ = values[2]
                    hasGravity = true
                    publish()
                }
            }
        }
    }

    private fun updateRotation(values: FloatArray) {
        if (values.size < 3) return
        val rotation = FloatArray(9)
        if (values.size >= 4) {
            SensorManager.getRotationMatrixFromVector(rotation, values)
        } else {
            // Some vendors report only 3 components; extend with w=0 as Android does internally.
            val extended = floatArrayOf(values[0], values[1], values[2], 0f)
            SensorManager.getRotationMatrixFromVector(rotation, extended)
        }
        val orientation = FloatArray(3)
        SensorManager.getOrientation(rotation, orientation)
        latestRollDeg = Math.toDegrees(orientation[2].toDouble()).toFloat()
        latestPitchDeg = Math.toDegrees(orientation[1].toDouble()).toFloat()
        latestYawDeg = Math.toDegrees(orientation[0].toDouble()).toFloat()
        publish()
    }

    private fun publish() {
        val screenRoll = if (hasGravity) computeScreenRoll() else null
        val physical = if (hasGravity) {
            val ax = abs(gravityX)
            val ay = abs(gravityY)
            when {
                ax > ay * 1.25f -> "landscape"
                ay > ax * 1.25f -> "portrait"
                else -> null
            }
        } else {
            null
        }
        latest = ImuAttitude(
            rollDeg = latestRollDeg.roundToInt().toFloat(),
            pitchDeg = latestPitchDeg.roundToInt().toFloat(),
            yawDeg = latestYawDeg.roundToInt().toFloat(),
            screenRollDeg = screenRoll?.roundToInt()?.toFloat(),
            physicalOrientation = physical
        )
    }

    private fun computeScreenRoll(): Float {
        val gx = gravityX
        val gy = gravityY
        val sx: Float
        val sy: Float
        when (displayRotation) {
            Surface.ROTATION_90 -> {
                sx = -gy
                sy = gx
            }
            Surface.ROTATION_180 -> {
                sx = -gx
                sy = -gy
            }
            Surface.ROTATION_270 -> {
                sx = gy
                sy = -gx
            }
            else -> {
                sx = gx
                sy = gy
            }
        }
        // TYPE_GRAVITY reports the upward proper-acceleration vector; flip it to earth-down.
        return Math.toDegrees(atan2((-sx).toDouble(), sy.toDouble())).toFloat()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
