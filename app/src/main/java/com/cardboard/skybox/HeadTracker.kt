package com.cardboard.skybox

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix

class HeadTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile
    private var yawOffsetDeg = 0f
    @Volatile
    private var needRecenter = true

    val viewRotationMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val rawMatrix = FloatArray(16)
    private val remappedMatrix = FloatArray(16)

    fun start() {
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun recenter() {
        needRecenter = true
    }

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rawMatrix, event.values)
        SensorManager.remapCoordinateSystem(
            rawMatrix,
            SensorManager.AXIS_Y,
            SensorManager.AXIS_MINUS_X,
            remappedMatrix
        )

        val orientation = FloatArray(3)
        SensorManager.getOrientation(remappedMatrix, orientation)
        val currentYawDeg = Math.toDegrees(orientation[0].toDouble()).toFloat()
        if (needRecenter) {
            yawOffsetDeg = currentYawDeg
            needRecenter = false
        }

        val adjusted = FloatArray(16)
        Matrix.setIdentityM(adjusted, 0)
        Matrix.rotateM(adjusted, 0, -yawOffsetDeg, 0f, 1f, 0f)
        val finalMat = FloatArray(16)
        Matrix.multiplyMM(finalMat, 0, remappedMatrix, 0, adjusted, 0)

        synchronized(viewRotationMatrix) {
            System.arraycopy(finalMat, 0, viewRotationMatrix, 0, 16)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
