package com.cardboard.skybox

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class SkyboxRenderer(
    private val headTracker: HeadTracker,
    private val vrMenu: VrMenuCanvas,
    private val distortionEnabled: Boolean = true,
    private val onCameraSurfaceReady: (SurfaceTexture) -> Unit = {},
    private val onSurfaceReady: (Surface) -> Unit
) : GLSurfaceView.Renderer {

    private var screenW = 1920
    private var screenH = 1080
    @Volatile
    private var vrMode = VrMode.CINEMA_2D
    @Volatile
    private var videoAspect = 16f / 9f
    @Volatile
    private var meshDirty = false
    @Volatile
    var passthroughEnabled = false

    @Volatile
    private var eyeShift = 0f
    @Volatile
    private var opticsZoom = 1.18f
    @Volatile
    private var opticsK1 = 0.12f

    fun setOptics(shift: Float, zoom: Float, k1: Float) {
        eyeShift = shift
        opticsZoom = zoom
        opticsK1 = k1
    }

    private var surfaceTexture: SurfaceTexture? = null
    private var videoTexId = 0
    @Volatile
    private var frameAvailable = false

    private var camSurfaceTexture: SurfaceTexture? = null
    private var camTexId = 0
    @Volatile
    private var camFrameAvailable = false

    private var videoProgram = 0
    private var roomProgram = 0
    private var menuProgram = 0
    private var camProgram = 0
    private var distortProgram = 0

    private var fboId = 0
    private var fboTexId = 0
    private val fboSize = 1600

    private var menuTexId = 0
    private var menuVerts: FloatBuffer? = null
    private var menuIndices: ShortBuffer? = null
    private var menuIndexCount = 0
    private val menuRadius = 3.2f
    private val menuArc = 0.96f
    private val menuHeight = 1.72f
    private val menuCenterY = -0.05f

    private var videoVerts: FloatBuffer? = null
    private var videoIndices: ShortBuffer? = null
    private var videoIndexCount = 0

    private var roomVerts: FloatBuffer? = null
    private var roomVertexCount = 0

    private val quadVerts: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
        .apply { position(0) }

    private val projMatrix = FloatArray(16)
    private val eyeMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val camMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    fun setVrMode(mode: VrMode) {
        vrMode = mode
        meshDirty = true
    }

    fun setVideoAspect(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            var asp = width.toFloat() / height.toFloat()
            if (vrMode == VrMode.CINEMA_3D_SBS) asp *= 0.5f
            if (vrMode == VrMode.CINEMA_3D_TB) asp *= 2.0f
            videoAspect = asp.coerceIn(0.5f, 3.5f)
            meshDirty = true
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.02f, 0.02f, 0.04f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)

        setupVideoTexture()
        setupCameraTexture()
        setupShaders()
        setupFbo()
        setupMenuTextureAndMesh()
        buildVideoMesh()
        buildTheaterRoom()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenW = width.coerceAtLeast(2)
        screenH = height.coerceAtLeast(2)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (meshDirty) {
            meshDirty = false
            buildVideoMesh()
        }

        surfaceTexture?.let { st ->
            if (frameAvailable) {
                frameAvailable = false
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            }
        }
        camSurfaceTexture?.let { cst ->
            if (passthroughEnabled && camFrameAvailable) {
                camFrameAvailable = false
                cst.updateTexImage()
                cst.getTransformMatrix(camMatrix)
            }
        }

        // Update gaze cursor on VR Menu
        if (vrMenu.isVisible) {
            val rot = FloatArray(16)
            synchronized(headTracker.viewRotationMatrix) {
                System.arraycopy(headTracker.viewRotationMatrix, 0, rot, 0, 16)
            }
            val fwdX = -rot[2]
            val fwdY = -rot[6]
            val fwdZ = -rot[10]
            val yaw = atan2(fwdX.toDouble(), (-fwdZ).toDouble()).toFloat()
            val pitch = asin(fwdY.coerceIn(-0.99f, 0.99f).toDouble()).toFloat()

            val u = (yaw / menuArc) + 0.5f
            val yAtPanel = menuRadius * tan(pitch)
            val v = (yAtPanel - (menuCenterY - menuHeight * 0.5f)) / menuHeight
            val onPanel = u in 0f..1f && v in 0f..1f && fwdZ < 0f
            vrMenu.updateGaze(u, v, onPanel)

            if (vrMenu.renderIfNeeded()) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, menuTexId)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, vrMenu.bitmap, 0)
            }
        }

        val halfW = screenW / 2
        if (distortionEnabled) {
            renderEyeToFbo(isRightEye = false)
            drawDistortedEye(0, 0, halfW, screenH, isRightEye = false)

            renderEyeToFbo(isRightEye = true)
            drawDistortedEye(halfW, 0, halfW, screenH, isRightEye = true)
        } else {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            drawSceneForEye(0, 0, halfW, screenH, isRightEye = false)
            drawSceneForEye(halfW, 0, halfW, screenH, isRightEye = true)
        }
    }

    private fun renderEyeToFbo(isRightEye: Boolean) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        drawSceneForEye(0, 0, fboSize, fboSize, isRightEye)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun drawSceneForEye(vx: Int, vy: Int, vw: Int, vh: Int, isRightEye: Boolean) {
        GLES30.glViewport(vx, vy, vw, vh)
        val aspect = vw.toFloat() / vh.toFloat().coerceAtLeast(1f)
        Matrix.perspectiveM(projMatrix, 0, 88f, aspect, 0.1f, 80f)

        val rot = FloatArray(16)
        synchronized(headTracker.viewRotationMatrix) {
            System.arraycopy(headTracker.viewRotationMatrix, 0, rot, 0, 16)
        }

        val ipdOffset = if (isRightEye) 0.032f else -0.032f
        Matrix.setIdentityM(eyeMatrix, 0)
        Matrix.translateM(eyeMatrix, 0, -ipdOffset, 0f, 0f)
        Matrix.multiplyMM(viewMatrix, 0, eyeMatrix, 0, rot, 0)
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        // 1. Passthrough Camera Background OR Theater Room
        if (passthroughEnabled && vrMode != VrMode.VR_180_SBS && vrMode != VrMode.VR_360_MONO && vrMode != VrMode.VR_360_EAC) {
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glUseProgram(camProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(camProgram, "uCamMatrix"), 1, false, camMatrix, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(camProgram, "uTex"), 0)

            quadVerts.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVerts)
            quadVerts.position(2)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVerts)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        } else if (vrMode != VrMode.VR_180_SBS && vrMode != VrMode.VR_360_MONO && vrMode != VrMode.VR_360_EAC) {
            GLES30.glUseProgram(roomProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(roomProgram, "uMvp"), 1, false, mvpMatrix, 0)
            val rb = roomVerts ?: return
            rb.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, rb)
            rb.position(3)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, rb)
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, roomVertexCount)
        }

        // 2. Video Screen / Sphere
        GLES30.glUseProgram(videoProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(videoProgram, "uMvp"), 1, false, mvpMatrix, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(videoProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(videoProgram, "uIsEac"), if (vrMode == VrMode.VR_360_EAC) 1 else 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(videoProgram, "uTex"), 0)

        var uvScaleX = 1f
        var uvScaleY = 1f
        var uvOffX = 0f
        var uvOffY = 0f
        when (vrMode) {
            VrMode.CINEMA_3D_SBS, VrMode.VR_180_SBS -> {
                uvScaleX = 0.5f
                uvOffX = if (isRightEye) 0.5f else 0f
            }
            VrMode.CINEMA_3D_TB -> {
                uvScaleY = 0.5f
                uvOffY = if (isRightEye) 0.5f else 0f
            }
            else -> {}
        }
        GLES30.glUniform2f(GLES30.glGetUniformLocation(videoProgram, "uUvScale"), uvScaleX, uvScaleY)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(videoProgram, "uUvOffset"), uvOffX, uvOffY)

        val vb = videoVerts ?: return
        val ib = videoIndices ?: return
        vb.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, vb)
        vb.position(3)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, vb)

        ib.position(0)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, videoIndexCount, GLES30.GL_UNSIGNED_SHORT, ib)

        // 3. Floating In-VR Gaze Menu
        if (vrMenu.isVisible) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)

            GLES30.glUseProgram(menuProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(menuProgram, "uMvp"), 1, false, mvpMatrix, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, menuTexId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(menuProgram, "uTex"), 0)

            val mb = menuVerts ?: return
            val mib = menuIndices ?: return
            mb.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, mb)
            mb.position(3)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, mb)

            mib.position(0)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, menuIndexCount, GLES30.GL_UNSIGNED_SHORT, mib)

            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
        }
    }

    private fun drawDistortedEye(vx: Int, vy: Int, vw: Int, vh: Int, isRightEye: Boolean) {
        GLES30.glViewport(vx, vy, vw, vh)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(distortProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTexId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(distortProgram, "uTex"), 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(distortProgram, "uEyeShift"), if (isRightEye) -eyeShift else eyeShift)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(distortProgram, "uZoom"), opticsZoom)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(distortProgram, "uK1"), opticsK1)

        quadVerts.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVerts)
        quadVerts.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVerts)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun setupMenuTextureAndMesh() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        menuTexId = tex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, menuTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        vrMenu.renderIfNeeded()
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, vrMenu.bitmap, 0)

        val cols = 24
        val verts = ArrayList<Float>()
        val idx = ArrayList<Short>()
        for (row in 0..1) {
            val v = row.toFloat() // 0 at top, 1 at bottom for Bitmap
            val y = (0.5f - row.toFloat()) * menuHeight + menuCenterY
            for (col in 0..cols) {
                val u = col.toFloat() / cols
                val angle = (u - 0.5f) * menuArc
                val x = menuRadius * sin(angle)
                val z = -menuRadius * cos(angle)
                verts.addAll(listOf(x, y, z, u, v))
            }
        }
        for (col in 0 until cols) {
            val a = col.toShort()
            val b = (col + 1).toShort()
            val c = (cols + 1 + col).toShort()
            val d = (c + 1).toShort()
            idx.addAll(listOf(a, c, b, b, c, d))
        }
        menuIndexCount = idx.size
        menuVerts = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            for (f in verts) put(f)
            position(0)
        }
        menuIndices = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            for (s in idx) put(s)
            position(0)
        }
    }

    private fun buildVideoMesh() {
        val verts = ArrayList<Float>()
        val idx = ArrayList<Short>()

        if (vrMode == VrMode.VR_180_SBS || vrMode == VrMode.VR_360_MONO || vrMode == VrMode.VR_360_EAC) {
            val radius = 12f
            val rings = 32
            val sectors = 48
            val maxLon = if (vrMode == VrMode.VR_180_SBS) PI else 2.0 * PI
            val startLon = if (vrMode == VrMode.VR_180_SBS) -PI / 2.0 else -PI

            for (r in 0..rings) {
                val frac = r.toFloat() / rings
                val v = 1.0f - frac
                val theta = frac * PI
                for (s in 0..sectors) {
                    val u = s.toFloat() / sectors
                    val phi = startLon + u * maxLon
                    val x = (radius * sin(theta) * sin(phi)).toFloat()
                    val y = (radius * cos(theta)).toFloat()
                    val z = (-radius * sin(theta) * cos(phi)).toFloat()
                    verts.addAll(listOf(x, y, z, u, v))
                }
            }
            for (r in 0 until rings) {
                for (s in 0 until sectors) {
                    val a = (r * (sectors + 1) + s).toShort()
                    val b = (a + 1).toShort()
                    val c = ((r + 1) * (sectors + 1) + s).toShort()
                    val d = (c + 1).toShort()
                    idx.addAll(listOf(a, c, b, b, c, d))
                }
            }
        } else {
            val cols = 32
            val radius = 7.5f
            val arcAngle = 1.05f
            val screenHeight = (radius * arcAngle) / videoAspect

            for (row in 0..1) {
                val v = 1.0f - row.toFloat()
                val y = (0.5f - row.toFloat()) * screenHeight + 0.35f
                for (col in 0..cols) {
                    val u = col.toFloat() / cols
                    val angle = (u - 0.5f) * arcAngle
                    val x = radius * sin(angle)
                    val z = -radius * cos(angle)
                    verts.addAll(listOf(x, y, z, u, v))
                }
            }
            for (col in 0 until cols) {
                val a = col.toShort()
                val b = (col + 1).toShort()
                val c = (cols + 1 + col).toShort()
                val d = (c + 1).toShort()
                idx.addAll(listOf(a, c, b, b, c, d))
            }
        }

        videoIndexCount = idx.size
        videoVerts = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            for (f in verts) put(f)
            position(0)
        }
        videoIndices = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            for (s in idx) put(s)
            position(0)
        }
    }

    private fun buildTheaterRoom() {
        val v = ArrayList<Float>()
        fun line(x1: Float, y1: Float, z1: Float, x2: Float, y2: Float, z2: Float, r: Float, g: Float, b: Float) {
            v.addAll(listOf(x1, y1, z1, r, g, b, x2, y2, z2, r, g, b))
        }
        for (i in -10..10) {
            val f = i.toFloat()
            line(f, -2.0f, -10f, f, -2.0f, 6f, 0.08f, 0.12f, 0.25f)
            line(-10f, -2.0f, f, 10f, -2.0f, f, 0.08f, 0.12f, 0.25f)
        }
        line(-1.6f, -1.98f, -7.2f, -1.6f, -1.98f, 3f, 0.55f, 0.36f, 0.96f)
        line(1.6f, -1.98f, -7.2f, 1.6f, -1.98f, 3f, 0.22f, 0.74f, 0.97f)
        for (z in -6..2 step 2) {
            val fz = z.toFloat()
            line(-7f, -2f, fz, -7f, 4.5f, fz, 0.12f, 0.16f, 0.32f)
            line(7f, -2f, fz, 7f, 4.5f, fz, 0.12f, 0.16f, 0.32f)
            line(-7f, 4.5f, fz, 7f, 4.5f, fz, 0.08f, 0.10f, 0.22f)
        }

        roomVertexCount = v.size / 6
        roomVerts = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            for (f in v) put(f)
            position(0)
        }
    }

    private fun setupVideoTexture() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        videoTexId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(videoTexId)
        st.setOnFrameAvailableListener { frameAvailable = true }
        surfaceTexture = st
        onSurfaceReady(Surface(st))
    }

    private fun setupCameraTexture() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        camTexId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val cst = SurfaceTexture(camTexId)
        cst.setOnFrameAvailableListener { camFrameAvailable = true }
        camSurfaceTexture = cst
        onCameraSurfaceReady(cst)
    }

    private fun setupFbo() {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)
        fboId = fbos[0]
        fboTexId = texs[0]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, fboSize, fboSize, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTexId, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun setupShaders() {
        videoProgram = linkProgram(
            """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUv;
            uniform mat4 uMvp;
            out vec2 vUv;
            out vec3 vDir;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vUv = aUv;
                vDir = aPos;
            }
            """.trimIndent(),
            """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vUv;
            in vec3 vDir;
            out vec4 fragColor;
            uniform samplerExternalOES uTex;
            uniform mat4 uTexMatrix;
            uniform vec2 uUvScale;
            uniform vec2 uUvOffset;
            uniform int uIsEac;

            vec2 eacUv(vec3 dir) {
                vec3 d = normalize(dir);
                vec3 ad = abs(d);
                float PI = 3.14159265;
                float u = 0.0;
                float v = 0.0;
                vec2 tile = vec2(0.0);
                if (ad.x >= ad.y && ad.x >= ad.z) {
                    if (d.x > 0.0) { // Right (+X): tile (2, 1)
                        u = atan(d.z, d.x);
                        v = atan(d.y, d.x);
                        tile = vec2(2.0, 1.0);
                    } else { // Left (-X): tile (0, 1)
                        u = atan(-d.z, -d.x);
                        v = atan(d.y, -d.x);
                        tile = vec2(0.0, 1.0);
                    }
                } else if (ad.z >= ad.x && ad.z >= ad.y) {
                    if (d.z < 0.0) { // Front (-Z): tile (1, 1)
                        u = atan(d.x, -d.z);
                        v = atan(d.y, -d.z);
                        tile = vec2(1.0, 1.0);
                    } else { // Back (+Z): tile (1, 0) rotated 90
                        u = atan(d.y, d.z);
                        v = atan(d.x, d.z);
                        tile = vec2(1.0, 0.0);
                    }
                } else {
                    if (d.y < 0.0) { // Down (-Y): tile (0, 0)
                        u = atan(d.z, -d.y);
                        v = atan(-d.x, -d.y);
                        tile = vec2(0.0, 0.0);
                    } else { // Up (+Y): tile (2, 0)
                        u = atan(-d.z, d.y);
                        v = atan(d.x, d.y);
                        tile = vec2(2.0, 0.0);
                    }
                }
                vec2 local = vec2(u, v) * (2.0 / PI) + 0.5;
                local = clamp(local, 0.002, 0.998);
                return vec2((tile.x + local.x) / 3.0, (tile.y + local.y) / 2.0);
            }

            void main() {
                vec2 baseUv = (uIsEac == 1) ? eacUv(vDir) : (vUv * uUvScale + uUvOffset);
                vec2 uv = (uTexMatrix * vec4(baseUv, 0.0, 1.0)).xy;
                fragColor = texture(uTex, uv);
            }
            """.trimIndent()
        )

        roomProgram = linkProgram(
            """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec3 aCol;
            uniform mat4 uMvp;
            out vec3 vCol;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vCol = aCol;
            }
            """.trimIndent(),
            """
            #version 300 es
            precision mediump float;
            in vec3 vCol;
            out vec4 fragColor;
            void main() { fragColor = vec4(vCol, 1.0); }
            """.trimIndent()
        )

        menuProgram = linkProgram(
            """
            #version 300 es
            layout(location = 0) in vec3 aPos;
            layout(location = 1) in vec2 aUv;
            uniform mat4 uMvp;
            out vec2 vUv;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vUv = aUv;
            }
            """.trimIndent(),
            """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform sampler2D uTex;
            void main() { fragColor = texture(uTex, vUv); }
            """.trimIndent()
        )

        camProgram = linkProgram(
            """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
            """.trimIndent(),
            """
            #version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform samplerExternalOES uTex;
            uniform mat4 uCamMatrix;
            void main() {
                vec2 uv = (uCamMatrix * vec4(vUv, 0.0, 1.0)).xy;
                fragColor = texture(uTex, uv);
            }
            """.trimIndent()
        )

        distortProgram = linkProgram(
            """
            #version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
            """.trimIndent(),
            """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            out vec4 fragColor;
            uniform sampler2D uTex;
            uniform float uEyeShift;
            uniform float uZoom;
            uniform float uK1;
            void main() {
                vec2 p = vUv * 2.0 - 1.0;
                p.x += uEyeShift;
                vec2 ps = p / max(uZoom, 0.5);
                float r2 = dot(ps, ps);
                float k2 = uK1 * 0.25;
                vec2 d = ps * (1.0 + uK1 * r2 + k2 * r2 * r2);
                vec2 uv = d * 0.5 + 0.5;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                fragColor = texture(uTex, uv);
            }
            """.trimIndent()
        )
    }

    private fun linkProgram(vs: String, fs: String): Int {
        val v = compile(GLES30.GL_VERTEX_SHADER, vs)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        return GLES30.glCreateProgram().also {
            GLES30.glAttachShader(it, v)
            GLES30.glAttachShader(it, f)
            GLES30.glLinkProgram(it)
        }
    }

    private fun compile(type: Int, src: String): Int =
        GLES30.glCreateShader(type).also {
            GLES30.glShaderSource(it, src)
            GLES30.glCompileShader(it)
        }
}
