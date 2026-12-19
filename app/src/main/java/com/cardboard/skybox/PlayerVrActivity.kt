package com.cardboard.skybox

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.cardboard.skybox.databinding.ActivityPlayerVrBinding

class PlayerVrActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerVrBinding
    private lateinit var headTracker: HeadTracker
    private lateinit var vrMenu: VrMenuCanvas
    private lateinit var renderer: SkyboxRenderer
    private lateinit var gestureDetector: GestureDetector
    private var exoPlayer: ExoPlayer? = null
    private var videoSurface: Surface? = null
    private val mediaProxy = LocalMediaProxy()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoAdjustInProgress = false
    private lateinit var cameraPassthrough: CameraPassthrough
    private var camSurfaceTexture: SurfaceTexture? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            vrMenu.setFolders(VideoLibrary.scanFolders(this))
        }
    }

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            enablePassthrough(true)
        } else {
            vrMenu.setStatus("Camera permission denied")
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

        val initProto = runCatching {
            NetProtocol.valueOf(prefs.getString("net_proto", NetProtocol.SFTP.name) ?: NetProtocol.SFTP.name)
        }.getOrDefault(NetProtocol.SFTP)
        val initNetCfg = NetConfig(
            protocol = initProto,
            host = prefs.getString("net_host", "192.168.1.10") ?: "192.168.1.10",
            port = prefs.getInt("net_port", initProto.defaultPort),
            user = prefs.getString("net_user", "ubuntu") ?: "ubuntu",
            pass = prefs.getString("net_pass", "") ?: "",
            path = prefs.getString("net_path", "/home/ubuntu/Free-360-VR-Videos") ?: "/home/ubuntu/Free-360-VR-Videos",
            sshKey = prefs.getString("net_ssh_key", "") ?: ""
        )

        headTracker = HeadTracker(this)
        cameraPassthrough = CameraPassthrough(this)

        vrMenu = VrMenuCanvas(
            onPlayVideo = { uri -> playUriOrYouTube(uri) },
            onGetClipboard = {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            },
            onModeSelected = { mode -> renderer.setVrMode(mode) },
            onTogglePlayPause = { runOnUiThread { togglePlayPause() } },
            onSeekDelta = { delta -> runOnUiThread { seekDelta(delta) } },
            onRecenter = { headTracker.recenter() },
            onAutoAdjust3s = { startAutoAdjustCountdown() },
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
            onBrowseNetwork = { cfg, callback ->
                prefs.edit()
                    .putString("net_proto", cfg.protocol.name)
                    .putString("net_host", cfg.host)
                    .putInt("net_port", cfg.port)
                    .putString("net_user", cfg.user)
                    .putString("net_pass", cfg.pass)
                    .putString("net_path", cfg.path)
                    .apply()
                Thread {
                    val res = runCatching { NetworkClient.listDirectory(cfg) }
                    runOnUiThread { callback(res) }
                }.start()
            },
            onPlayNetworkFile = { cfg, entry ->
                if (cfg.protocol == NetProtocol.HTTP) {
                    runOnUiThread { playUri(entry.fullPath) }
                } else {
                    Thread {
                        val proxyUrl = mediaProxy.setTarget(cfg, entry.fullPath, entry.size)
                        runOnUiThread { playUri(proxyUrl) }
                    }.start()
                }
            },
            onTogglePassthrough = { wantOn ->
                runOnUiThread { enablePassthrough(wantOn) }
            },
            initialEyeShift = initEye,
            initialZoom = initZoom,
            initialK1 = initK1,
            initialNetConfig = initNetCfg
        )

        requestVideoPermissionIfNeeded()

        if (intent?.getStringExtra("open_tab") == "NETWORK") {
            vrMenu.openNetworkTab(intent.getBooleanExtra("auto_connect_net", false))
        }

        var pendingInitialUri: String? = when {
            intent?.action == Intent.ACTION_VIEW && intent.data != null -> intent.data.toString()
            !intent?.getStringExtra("video_uri").isNullOrEmpty() -> intent.getStringExtra("video_uri")
            else -> null
        }

        renderer = SkyboxRenderer(
            headTracker = headTracker,
            vrMenu = vrMenu,
            distortionEnabled = true,
            onCameraSurfaceReady = { cst ->
                camSurfaceTexture = cst
                if (intent?.getBooleanExtra("start_passthrough", false) == true || renderer.passthroughEnabled) {
                    runOnUiThread { enablePassthrough(true) }
                }
            }
        ) { surface ->
            videoSurface = surface
            runOnUiThread {
                exoPlayer?.setVideoSurface(surface)
                val initial = pendingInitialUri
                if (initial != null) {
                    pendingInitialUri = null
                    vrMenu.isVisible = false
                    vrMenu.dirty = true
                    playUriOrYouTube(initial)
                }
            }
        }
        renderer.setOptics(initEye, initZoom, initK1)

        binding.glSurfaceView.setEGLContextClientVersion(3)
        binding.glSurfaceView.preserveEGLContextOnPause = true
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

    private fun startAutoAdjustCountdown() {
        if (autoAdjustInProgress) return
        autoAdjustInProgress = true
        fun step(sec: Int) {
            if (sec > 0) {
                vrMenu.setAutoAdjustLabel("Wait ${sec}s...")
                vrMenu.setStatus("Put phone in headset — centering front in ${sec}s")
                mainHandler.postDelayed({ step(sec - 1) }, 1000L)
            } else {
                headTracker.recenter()
                vrMenu.setAutoAdjustLabel("Auto 3s")
                vrMenu.setStatus("Front recentered!")
                autoAdjustInProgress = false
            }
        }
        step(3)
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

    private fun playUriOrYouTube(uriStr: String) {
        if (YouTubeUrlHelper.isYouTubeUrl(uriStr)) {
            vrMenu.setStatus("Resolving YouTube stream...")
            Thread {
                val resolved = YouTubeUrlHelper.resolveDirectStreamUrl(uriStr)
                runOnUiThread {
                    if (resolved != null) {
                        playUri(resolved)
                    } else {
                        vrMenu.setStatus("YouTube blocked direct link — download MP4 & open from Folders")
                        vrMenu.isVisible = true
                    }
                }
            }.start()
        } else {
            runOnUiThread { playUri(uriStr) }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playUri(uriStr: String) {
        val surf = videoSurface ?: return
        try {
            val player = exoPlayer ?: ExoPlayer.Builder(this).build().also { ep ->
                ep.repeatMode = Player.REPEAT_MODE_ONE
                ep.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        renderer.setVideoAspect(videoSize.width, videoSize.height)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            vrMenu.isVisible = false
                            vrMenu.dirty = true
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        vrMenu.setStatus("Playback error: ${error.errorCodeName}")
                        vrMenu.isVisible = true
                    }
                })
                exoPlayer = ep
            }

            player.setVideoSurface(surf)
            player.setMediaItem(MediaItem.fromUri(Uri.parse(uriStr)))
            player.prepare()
            player.playWhenReady = true
        } catch (e: Exception) {
            vrMenu.setStatus("Error: ${e.message}")
            vrMenu.isVisible = true
        }
    }

    private fun togglePlayPause() {
        val ep = exoPlayer ?: return
        if (ep.isPlaying) ep.pause() else ep.play()
    }

    private fun seekDelta(deltaMs: Int) {
        val ep = exoPlayer ?: return
        val dur = ep.duration.coerceAtLeast(0L)
        val next = (ep.currentPosition + deltaMs).coerceIn(0L, dur)
        ep.seekTo(next)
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

    private fun enablePassthrough(enable: Boolean) {
        if (!enable) {
            renderer.passthroughEnabled = false
            cameraPassthrough.stop()
            vrMenu.setPassthroughActive(false)
            vrMenu.setStatus("Camera passthrough off")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            camPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        val cst = camSurfaceTexture ?: return
        cameraPassthrough.start(cst) { err ->
            runOnUiThread {
                renderer.passthroughEnabled = false
                vrMenu.setPassthroughActive(false)
                vrMenu.setStatus(err)
            }
        }
        renderer.passthroughEnabled = true
        vrMenu.setPassthroughActive(true)
        vrMenu.setStatus("Low-power wide camera passthrough on")
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        binding.glSurfaceView.onResume()
        headTracker.start()
        if (renderer.passthroughEnabled) {
            camSurfaceTexture?.let { cameraPassthrough.start(it) }
        }
    }

    override fun onPause() {
        super.onPause()
        headTracker.stop()
        cameraPassthrough.stop()
        binding.glSurfaceView.onPause()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraPassthrough.stop()
        mediaProxy.stop()
        exoPlayer?.release()
        exoPlayer = null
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
