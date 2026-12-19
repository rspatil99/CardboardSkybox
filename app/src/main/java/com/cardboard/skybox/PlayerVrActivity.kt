package com.cardboard.skybox

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.cardboard.skybox.databinding.ActivityPlayerVrBinding

class PlayerVrActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerVrBinding
    private lateinit var headTracker: HeadTracker
    private lateinit var vrMenu: VrMenuCanvas
    private lateinit var renderer: SkyboxRenderer
    private lateinit var gestureDetector: GestureDetector
    private var mediaPlayer: MediaPlayer? = null
    private var videoSurface: Surface? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            vrMenu.setFolders(VideoLibrary.scanFolders(this))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerVrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemUi()

        val prefs = getSharedPreferences("skybox_optics", Context.MODE_PRIVATE)
        val initEye = prefs.getFloat("eye_shift", 0f)
        val initZoom = prefs.getFloat("optics_zoom", 1.18f)
        val initK1 = prefs.getFloat("optics_k1", 0.12f)

        headTracker = HeadTracker(this)

        vrMenu = VrMenuCanvas(
            onPlayVideo = { uri -> runOnUiThread { playUri(uri) } },
            onPasteAndPlay = {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val item = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                item
            },
            onModeSelected = { mode -> renderer.setVrMode(mode) },
            onTogglePlayPause = { runOnUiThread { togglePlayPause() } },
            onSeekDelta = { delta -> runOnUiThread { seekDelta(delta) } },
            onRecenter = { headTracker.recenter() },
            onToggleMenu = {
                vrMenu.isVisible = !vrMenu.isVisible
                vrMenu.dirty = true
            },
            onRefreshFolders = { VideoLibrary.scanFolders(this) },
            onOpticsChanged = { eyeShift, zoom, k1 ->
                renderer.setOptics(eyeShift, zoom, k1)
                prefs.edit()
                    .putFloat("eye_shift", eyeShift)
                    .putFloat("optics_zoom", zoom)
                    .putFloat("optics_k1", k1)
                    .apply()
            },
            initialEyeShift = initEye,
            initialZoom = initZoom,
            initialK1 = initK1
        )

        requestVideoPermissionIfNeeded()

        renderer = SkyboxRenderer(
            headTracker = headTracker,
            vrMenu = vrMenu,
            distortionEnabled = true
        ) { surface ->
            videoSurface = surface
            if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
                runOnUiThread {
                    vrMenu.isVisible = false
                    playUri(intent.data.toString())
                }
            }
        }
        renderer.setOptics(initEye, initZoom, initK1)

        binding.glSurfaceView.setEGLContextClientVersion(3)
        binding.glSurfaceView.setRenderer(renderer)
        binding.glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        binding.tvVrHud.visibility = View.GONE

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                headTracker.recenter()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (vrMenu.isVisible) {
                    if (!vrMenu.clickHovered()) {
                        vrMenu.isVisible = false
                        vrMenu.dirty = true
                    }
                } else {
                    vrMenu.isVisible = true
                    vrMenu.dirty = true
                }
                return true
            }
        })
    }

    private fun requestVideoPermissionIfNeeded() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            vrMenu.setFolders(VideoLibrary.scanFolders(this))
        } else {
            permLauncher.launch(perm)
        }
    }

    private fun playUri(uriStr: String) {
        val surf = videoSurface ?: return
        try {
            mediaPlayer?.release()
            val mp = MediaPlayer().apply {
                setSurface(surf)
                isLooping = true
                if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                    setDataSource(uriStr)
                } else {
                    setDataSource(this@PlayerVrActivity, Uri.parse(uriStr))
                }
                setOnPreparedListener { player ->
                    renderer.setVideoAspect(player.videoWidth, player.videoHeight)
                    player.start()
                    vrMenu.isVisible = false
                    vrMenu.dirty = true
                }
                setOnErrorListener { _, what, extra ->
                    vrMenu.setStatus("Video error ($what/$extra)")
                    vrMenu.isVisible = true
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            vrMenu.setStatus("Error: ${e.message}")
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) mp.pause() else mp.start()
    }

    private fun seekDelta(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        val next = (mp.currentPosition + deltaMs).coerceIn(0, mp.duration.coerceAtLeast(0))
        mp.seekTo(next)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (vrMenu.isVisible) vrMenu.clickHovered() else togglePlayPause()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                vrMenu.isVisible = !vrMenu.isVisible
                vrMenu.dirty = true
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        binding.glSurfaceView.onResume()
        headTracker.start()
    }

    override fun onPause() {
        super.onPause()
        headTracker.stop()
        binding.glSurfaceView.onPause()
        mediaPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        mediaPlayer?.release()
        mediaPlayer = null
    }

    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                )
        }
    }
}
