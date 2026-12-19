package com.cardboard.skybox

import android.media.MediaPlayer
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.appcompat.app.AppCompatActivity
import com.cardboard.skybox.databinding.ActivityPlayerVrBinding

class PlayerVrActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerVrBinding
    private lateinit var headTracker: HeadTracker
    private lateinit var renderer: SkyboxRenderer
    private lateinit var gestureDetector: GestureDetector
    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerVrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemUi()

        val videoUriStr = intent.getStringExtra("video_uri") ?: ""
        val vrMode = runCatching {
            VrMode.valueOf(intent.getStringExtra("vr_mode") ?: VrMode.CINEMA_2D.name)
        }.getOrDefault(VrMode.CINEMA_2D)
        val theaterRoom = intent.getBooleanExtra("theater_room", true)
        val distortion = intent.getBooleanExtra("distortion", true)
        val screenScale = intent.getFloatExtra("screen_scale", 1.0f)

        headTracker = HeadTracker(this)
        renderer = SkyboxRenderer(
            headTracker = headTracker,
            vrMode = vrMode,
            theaterRoom = theaterRoom,
            distortionEnabled = distortion,
            screenScale = screenScale
        ) { surface ->
            runOnUiThread {
                startPlayback(videoUriStr, surface)
            }
        }

        binding.glSurfaceView.setEGLContextClientVersion(3)
        binding.glSurfaceView.setRenderer(renderer)
        binding.glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                headTracker.recenter()
                showHud("View Recentered")
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                togglePlayPause()
                return true
            }
        })
    }

    private fun startPlayback(uriStr: String, surface: android.view.Surface) {
        try {
            val mp = MediaPlayer().apply {
                setSurface(surface)
                isLooping = true
                if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                    setDataSource(uriStr)
                } else {
                    setDataSource(this@PlayerVrActivity, Uri.parse(uriStr))
                }
                setOnPreparedListener { player ->
                    renderer.setVideoAspect(player.videoWidth, player.videoHeight)
                    player.start()
                    showHud("Playing • Tap/Vol+ Play/Pause • Double-tap Recenter")
                }
                setOnErrorListener { _, what, extra ->
                    showHud("Playback error ($what/$extra)")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            showHud("Failed to open video: ${e.message}")
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            mp.pause()
            showHud("Paused")
        } else {
            mp.start()
            showHud("Playing")
        }
    }

    private fun seekForward() {
        val mp = mediaPlayer ?: return
        val next = (mp.currentPosition + 15000).coerceAtMost(mp.duration)
        mp.seekTo(next)
        showHud("Seek +15s")
    }

    private fun showHud(msg: String) {
        binding.tvVrHud.text = msg
        binding.tvVrHud.visibility = View.VISIBLE
        binding.tvVrHud.removeCallbacks(hideHudRunnable)
        binding.tvVrHud.postDelayed(hideHudRunnable, 3000)
    }

    private val hideHudRunnable = Runnable {
        binding.tvVrHud.visibility = View.GONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                togglePlayPause()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                seekForward()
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
