package com.cardboard.skybox

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix
import android.view.Surface
import android.view.WindowManager
import kotlin.math.atan2

class HeadTracker(private val context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile
    private var yawOffsetDeg = 0f
    @Volatile
    private var needRecenter = true

    val viewRotationMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val sensorMatrix = FloatArray(16)
    private val worldGlToDevice = FloatArray(16)
    private val deviceToCam = FloatArray(16)
    private val rawView = FloatArray(16)
    private val yawAdjust = FloatArray(16)
    private val worldAndroidFromGl = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        // GL (X=East, Y=Up, Z=-North) -> Android World (X=East, Y=North, Z=Up)
        Matrix.rotateM(this, 0, 90f, 1f, 0f, 0f)
    }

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

    @Suppress("DEPRECATION")
    private fun getScreenRotation(): Int {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_90
        } else {
            windowManager.defaultDisplay.rotation
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        // getRotationMatrixFromVector outputs row-major Device->AndroidWorld;
        // interpreted as column-major by android.opengl.Matrix, it is AndroidWorld->Device.
        SensorManager.getRotationMatrixFromVector(sensorMatrix, event.values)

        // Convert GL World -> Device
        Matrix.multiplyMM(worldGlToDevice, 0, sensorMatrix, 0, worldAndroidFromGl, 0)

        // Convert Device -> Landscape Camera
        Matrix.setIdentityM(deviceToCam, 0)
        when (getScreenRotation()) {
            Surface.ROTATION_90 -> Matrix.rotateM(deviceToCam, 0, 90f, 0f, 0f, 1f)
            Surface.ROTATION_270 -> Matrix.rotateM(deviceToCam, 0, -90f, 0f, 0f, 1f)
            Surface.ROTATION_180 -> Matrix.rotateM(deviceToCam, 0, 180f, 0f, 0f, 1f)
            else -> {}
        }

        Matrix.multiplyMM(rawView, 0, deviceToCam, 0, worldGlToDevice, 0)

        // Compute current yaw around GL +Y axis so recenter places screen directly in front
        // Forward in GL camera space is (0, 0, -1), so in world space it's row 2 negated: (-rawView[2], -rawView[6], -rawView[10])
        val fwdX = -rawView[2]
        val fwdZ = -rawView[10]
        val currentYawDeg = Math.toDegrees(atan2(fwdX.toDouble(), (-fwdZ).toDouble())).toFloat()

        if (needRecenter) {
            yawOffsetDeg = currentYawDeg
            needRecenter = false
        }

        Matrix.setIdentityM(yawAdjust, 0)
        Matrix.rotateM(yawAdjust, 0, yawOffsetDeg, 0f, 1f, 0f)

        val finalMat = FloatArray(16)
        Matrix.multiplyMM(finalMat, 0, rawView, 0, yawAdjust, 0)

        synchronized(viewRotationMatrix) {
            System.arraycopy(finalMat, 0, viewRotationMatrix, 0, 16)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
