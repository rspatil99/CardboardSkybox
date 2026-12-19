package com.cardboard.skybox

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor

/**
 * Low-power Camera2 passthrough using the rear camera at ~640x480 directly onto a SurfaceTexture.
 */
class CameraPassthrough(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture, onError: (String) -> Unit = {}) {
        stop()
        val thread = HandlerThread("CamPassthrough").apply { start() }
        bgThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        val (camId, chosenSize) = pickRearLowResCamera() ?: run {
            onError("No rear camera found")
            return
        }
        surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
        val surf = Surface(surfaceTexture)
        previewSurface = surf

        try {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession(camera, surf, handler, onError)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onError("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            onError("Camera open failed: ${e.message}")
            stop()
        }
    }

    private fun createSession(
        camera: CameraDevice,
        surf: Surface,
        handler: Handler,
        onError: (String) -> Unit
    ) {
        val stateCb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surf)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    }
                    session.setRepeatingRequest(req.build(), null, handler)
                } catch (e: Exception) {
                    onError("Camera preview failed: ${e.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                onError("Camera session config failed")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val exec = Executor { cmd -> handler.post(cmd) }
                val cfg = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surf)),
                    exec,
                    stateCb
                )
                camera.createCaptureSession(cfg)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surf), stateCb, handler)
            }
        } catch (e: Exception) {
            onError("Camera session error: ${e.message}")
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

    private fun pickRearLowResCamera(): Pair<String, Size>? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: continue
            val lowSize = sizes
                .filter { it.width in 320..720 && it.height >= 240 }
                .minByOrNull { kotlin.math.abs(it.width - 640) }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: continue
            return id to lowSize
        }
        return null
    }
}
