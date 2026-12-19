package com.cardboard.skybox

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface

/**
 * Ultra-lightweight Camera2 passthrough using the widest rear lens at low resolution (~640x480)
 * and capped FPS (15-24fps) directly onto a SurfaceTexture for minimal power and RAM usage.
 */
class CameraPassthrough(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        stop()
        val thread = HandlerThread("CamPassthrough").apply { start() }
        bgThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        val (camId, chosenSize, fpsRange) = pickWidestLowResCamera() ?: return
        surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
        val surf = Surface(surfaceTexture)
        previewSurface = surf

        try {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(listOf(surf), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                try {
                                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surf)
                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                        if (fpsRange != null) {
                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                        }
                                    }
                                    session.setRepeatingRequest(req.build(), null, handler)
                                } catch (_: Exception) {}
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        }, handler)
                    } catch (_: Exception) {}
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, handler)
        } catch (_: Exception) {
            stop()
        }
    }

    fun stop() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        bgThread = null
        bgHandler = null
    }

    private data class CamPick(val id: String, val size: Size, val fps: Range<Int>?)

    private fun pickWidestLowResCamera(): CamPick? {
        var bestId: String? = null
        var minFocal = Float.MAX_VALUE
        var bestSize = Size(640, 480)
        var bestFps: Range<Int>? = null

        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val focal = focals?.minOrNull() ?: 4.0f
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: continue

            // Pick a low-res wide size (~480x360 to 640x480) to save RAM and battery
            val lowSize = sizes
                .filter { it.width in 320..720 && it.height >= 240 }
                .minByOrNull { kotlin.math.abs(it.width - 640) }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: continue

            if (focal < minFocal) {
                minFocal = focal
                bestId = id
                bestSize = lowSize
                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                bestFps = ranges?.firstOrNull { it.upper <= 24 } ?: ranges?.minByOrNull { it.upper }
            }
        }
        return bestId?.let { CamPick(it, bestSize, bestFps) }
    }
}
