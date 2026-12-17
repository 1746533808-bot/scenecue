package com.scenecue.platform.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.scenecue.spatial.contract.ImuAttitude
import kotlin.math.roundToInt

/**
 * Rotation-vector IMU attitude provider (roll/pitch/yaw in degrees, device frame).
 * Failure to find a sensor is non-fatal: latest stays null and spatial data continues.
 */
class ImuSensorController(context: Context) : SensorEventListener {

    private val sensorManager = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile
    var latest: ImuAttitude? = null
        private set

    val available: Boolean get() = rotationSensor != null

    fun start() {
        val manager = sensorManager ?: return
        val sensor = rotationSensor ?: return
        runCatching {
            manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        val values = event.values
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
        latest = ImuAttitude(
            rollDeg = Math.toDegrees(orientation[2].toDouble()).roundToInt().toFloat(),
            pitchDeg = Math.toDegrees(orientation[1].toDouble()).roundToInt().toFloat(),
            yawDeg = Math.toDegrees(orientation[0].toDouble()).roundToInt().toFloat()
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
