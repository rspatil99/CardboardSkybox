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
import android.text.InputType
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.cardboard.skybox.databinding.ActivityMainPlayerBinding

class MainPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainPlayerBinding
    private lateinit var headTracker: HeadTracker
    private lateinit var vrMenu: VrMenuCanvas
    private lateinit var renderer: SkyboxRenderer
    private lateinit var gestureDetector: GestureDetector
    private lateinit var cameraPassthrough: CameraPassthrough

    private var mediaPlayer: MediaPlayer? = null
    private var isMediaPrepared = false
    private var vrVideoSurface: Surface? = null
    private var surface2dReady = false
    private var camSurfaceTexture: SurfaceTexture? = null
    private val mediaProxy = LocalMediaProxy()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var inVrMode = false
    private var autoAdjustInProgress = false
    private var currentMode = VrMode.CINEMA_2D
    private var sshKeyText = ""
    private var hasMediaLoaded = false
    private var controls2dVisible = true

    private val seekUpdateRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null && isMediaPrepared && !inVrMode) {
                val dur = mp.duration.coerceAtLeast(1)
                val pos = mp.currentPosition.coerceIn(0, dur)
                binding.sbSeek2d.max = dur
                binding.sbSeek2d.progress = pos
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            playUri(uri.toString())
        }
    }

    private val pickKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (text.contains("PRIVATE KEY") || text.contains("PuTTY-User-Key")) {
                    sshKeyText = text
                    getSharedPreferences("skybox_optics", Context.MODE_PRIVATE).edit()
                        .putString("net_ssh_key", sshKeyText)
                        .apply()
                    Toast.makeText(this, "SSH Key loaded (${text.length} chars)", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Invalid key file (.pem / OpenSSH / .ppk)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Key read error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) vrMenu.setFolders(VideoLibrary.scanFolders(this))
    }

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) enablePassthrough(true)
        else Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Save any unexpected crash so we can show it instead of silent close
        val prefs = getSharedPreferences("skybox_optics", Context.MODE_PRIVATE)
        val prevCrash = prefs.getString("last_crash", null)
        if (!prevCrash.isNullOrEmpty()) {
            prefs.edit().remove("last_crash").apply()
            AlertDialog.Builder(this)
                .setTitle("Previous Crash Log")
                .setMessage(prevCrash)
                .setPositiveButton("OK", null)
                .show()
        }
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val msg = "${throwable.javaClass.simpleName}: ${throwable.message}\n" +
                    throwable.stackTrace.take(8).joinToString("\n")
                prefs.edit().putString("last_crash", msg).commit()
            } catch (_: Exception) {}
            prevHandler?.uncaughtException(thread, throwable)
        }

        binding = ActivityMainPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemUi()

        val initEye = prefs.getFloat("eye_shift", 0f)
        val initZoom = prefs.getFloat("optics_zoom", 1.18f)
        val initK1 = prefs.getFloat("optics_k1", 0.12f)
        sshKeyText = prefs.getString("net_ssh_key", "") ?: ""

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
            sshKey = sshKeyText
        )

        headTracker = HeadTracker(this)
        cameraPassthrough = CameraPassthrough(this)

        binding.surfaceView2d.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surface2dReady = true
                if (!inVrMode) {
                    runCatching { mediaPlayer?.setSurface(holder.surface) }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surface2dReady = false
            }
        })

        vrMenu = VrMenuCanvas(
            onPlayVideo = { uri -> playUriOrYouTube(uri) },
            onGetClipboard = {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            },
            onModeSelected = { mode ->
                currentMode = mode
                renderer.setVrMode(mode)
                runOnUiThread { updateModeButtonText() }
            },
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
                saveNetPrefs(cfg)
                Thread {
                    val res = runCatching { NetworkClient.listDirectory(cfg) }
                    runOnUiThread { callback(res) }
                }.start()
            },
            onPlayNetworkFile = { cfg, entry ->
                playNetworkEntry(cfg, entry)
            },
            onTogglePassthrough = { wantOn ->
                runOnUiThread { enablePassthrough(wantOn) }
            },
            initialEyeShift = initEye,
            initialZoom = initZoom,
            initialK1 = initK1,
            initialNetConfig = initNetCfg
        )

        renderer = SkyboxRenderer(
            headTracker = headTracker,
            vrMenu = vrMenu,
            distortionEnabled = true,
            onCameraSurfaceReady = { cst ->
                camSurfaceTexture = cst
                if (renderer.passthroughEnabled) {
                    runOnUiThread { enablePassthrough(true) }
                }
            }
        ) { surface ->
            vrVideoSurface = surface
            if (inVrMode) {
                runOnUiThread {
                    runCatching { mediaPlayer?.setSurface(surface) }
                }
            }
        }
        renderer.setOptics(initEye, initZoom, initK1)

        binding.glSurfaceView.setEGLContextClientVersion(3)
        binding.glSurfaceView.preserveEGLContextOnPause = true
        binding.glSurfaceView.setRenderer(renderer)
        binding.glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        setup2dControls()
        requestVideoPermissionIfNeeded()

        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            playUri(intent.data.toString())
        }

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (inVrMode) headTracker.recenter()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!inVrMode) {
                    controls2dVisible = !controls2dVisible
                    val vis = if (controls2dVisible) View.VISIBLE else View.GONE
                    binding.topBar2d.visibility = vis
                    binding.bottomBar2d.visibility = vis
                    return true
                }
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

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inVrMode) {
                    exitVrMode()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        mainHandler.post(seekUpdateRunnable)
    }

    private fun setup2dControls() {
        binding.btnPickFile.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnUrlPopup.setOnClickListener {
            showUrlDialog()
        }

        binding.btnNetPopup.setOnClickListener {
            showNetworkSetupDialog()
        }

        binding.btnModeCycle.setOnClickListener {
            val all = VrMode.entries
            currentMode = all[(all.indexOf(currentMode) + 1) % all.size]
            renderer.setVrMode(currentMode)
            updateModeButtonText()
        }

        binding.btnPlayPause2d.setOnClickListener { togglePlayPause() }

        binding.sbSeek2d.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && isMediaPrepared) {
                    runCatching { mediaPlayer?.seekTo(progress) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnEnterVr.setOnClickListener { enterVrMode() }
        binding.fabEnterVr.setOnClickListener { enterVrMode() }
    }

    private fun updateModeButtonText() {
        val label = when (currentMode) {
            VrMode.CINEMA_2D -> "2D"
            VrMode.CINEMA_3D_SBS -> "3D SBS"
            VrMode.CINEMA_3D_TB -> "3D TB"
            VrMode.VR_180_SBS -> "180°"
            VrMode.VR_360_MONO -> "360°"
            VrMode.VR_360_EAC -> "EAC"
        }
        binding.btnModeCycle.text = "Mode: $label"
    }

    private fun enterVrMode() {
        inVrMode = true
        binding.surfaceView2d.visibility = View.GONE
        binding.topBar2d.visibility = View.GONE
        binding.bottomBar2d.visibility = View.GONE

        binding.glSurfaceView.visibility = View.VISIBLE
        binding.vrDivider.visibility = View.VISIBLE
        binding.glSurfaceView.onResume()
        vrVideoSurface?.let { s -> runCatching { mediaPlayer?.setSurface(s) } }
        headTracker.start()
        vrMenu.isVisible = !hasMediaLoaded
        vrMenu.dirty = true
    }

    private fun exitVrMode() {
        inVrMode = false
        headTracker.stop()
        cameraPassthrough.stop()
        binding.glSurfaceView.visibility = View.GONE
        binding.vrDivider.visibility = View.GONE

        binding.surfaceView2d.visibility = View.VISIBLE
        controls2dVisible = true
        binding.topBar2d.visibility = View.VISIBLE
        binding.bottomBar2d.visibility = View.VISIBLE
        if (surface2dReady) {
            runCatching { mediaPlayer?.setSurface(binding.surfaceView2d.holder.surface) }
        }
    }

    private fun showUrlDialog() {
        val prefs = getSharedPreferences("skybox_optics", Context.MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "https://... (.mp4, .m3u8, YouTube)"
            setText(prefs.getString("last_url", "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"))
        }
        AlertDialog.Builder(this)
            .setTitle("Play Stream URL")
            .setView(input)
            .setPositiveButton("Play") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) {
                    prefs.edit().putString("last_url", url).apply()
                    playUriOrYouTube(url)
                }
            }
            .setNeutralButton("Paste") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                if (clip.isNotEmpty()) {
                    prefs.edit().putString("last_url", clip).apply()
                    playUriOrYouTube(clip)
                } else {
                    Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNetworkSetupDialog() {
        val prefs = getSharedPreferences("skybox_optics", Context.MODE_PRIVATE)
        val savedProto = runCatching {
            NetProtocol.valueOf(prefs.getString("net_proto", NetProtocol.SFTP.name) ?: NetProtocol.SFTP.name)
        }.getOrDefault(NetProtocol.SFTP)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbs = NetProtocol.entries.map { p ->
            RadioButton(this).apply {
                text = p.label
                id = View.generateViewId()
                tag = p
                isChecked = p == savedProto
                rg.addView(this)
            }
        }
        container.addView(rg)

        val etHost = EditText(this).apply {
            hint = "Host / IP"
            setText(prefs.getString("net_host", "192.168.1.10"))
        }
        val etPort = EditText(this).apply {
            hint = "Port"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("net_port", savedProto.defaultPort).toString())
        }
        val etUser = EditText(this).apply {
            hint = "Username (e.g. ubuntu)"
            setText(prefs.getString("net_user", "ubuntu"))
        }
        val etPass = EditText(this).apply {
            hint = "Password (optional if using SSH Key)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("net_pass", ""))
        }
        val etPath = EditText(this).apply {
            hint = "Folder Path (e.g. /home/ubuntu/Free-360-VR-Videos)"
            setText(prefs.getString("net_path", "/home/ubuntu/Free-360-VR-Videos"))
        }
        val tvKey = TextView(this).apply {
            text = if (sshKeyText.isNotBlank()) "SSH Key: Loaded (${sshKeyText.length} chars)" else "SSH Key: None"
            setPadding(0, 10, 0, 10)
        }

        rg.setOnCheckedChangeListener { _, checkedId ->
            val p = rbs.firstOrNull { it.id == checkedId }?.tag as? NetProtocol ?: return@setOnCheckedChangeListener
            etPort.setText(p.defaultPort.toString())
        }

        container.addView(etHost)
        container.addView(etPort)
        container.addView(etUser)
        container.addView(etPass)
        container.addView(etPath)
        container.addView(tvKey)

        val scroll = ScrollView(this).apply { addView(container) }

        fun buildCfg(): NetConfig {
            val p = rbs.firstOrNull { it.isChecked }?.tag as? NetProtocol ?: NetProtocol.SFTP
            return NetConfig(
                protocol = p,
                host = etHost.text.toString().trim(),
                port = etPort.text.toString().toIntOrNull() ?: p.defaultPort,
                user = etUser.text.toString().trim(),
                pass = etPass.text.toString(),
                path = etPath.text.toString().trim().ifEmpty { "/" },
                sshKey = sshKeyText
            )
        }

        AlertDialog.Builder(this)
            .setTitle("SFTP / FTP / SMB / LAN")
            .setView(scroll)
            .setPositiveButton("Browse Files") { _, _ ->
                val cfg = buildCfg()
                saveNetPrefs(cfg)
                browseNetworkDialog(cfg)
            }
            .setNeutralButton("Pick SSH Key") { _, _ ->
                pickKeyLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun browseNetworkDialog(cfg: NetConfig) {
        binding.tvStatus2d.text = "Connecting to ${cfg.protocol.label} ${cfg.host}..."
        Thread {
            val res = runCatching { NetworkClient.listDirectory(cfg) }
            runOnUiThread {
                res.onSuccess { list ->
                    binding.tvStatus2d.text = "Connected (${list.size} items)"
                    val labels = listOf("↑ Up Folder") + list.map { if (it.isDir) "📁 ${it.name}" else "▶ ${it.name}" }
                    AlertDialog.Builder(this)
                        .setTitle("${cfg.protocol.label}: ${cfg.path}")
                        .setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)) { _, which ->
                            if (which == 0) {
                                val parent = cfg.path.trimEnd('/').substringBeforeLast('/', "")
                                browseNetworkDialog(cfg.copy(path = if (parent.isEmpty()) "/" else parent))
                            } else {
                                val item = list[which - 1]
                                if (item.isDir) {
                                    browseNetworkDialog(cfg.copy(path = item.fullPath))
                                } else {
                                    playNetworkEntry(cfg, item)
                                }
                            }
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }.onFailure { err ->
                    val msg = "${cfg.protocol.label} error: ${err.message}"
                    binding.tvStatus2d.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun playNetworkEntry(cfg: NetConfig, entry: NetEntry) {
        if (cfg.protocol == NetProtocol.HTTP) {
            runOnUiThread { playUri(entry.fullPath) }
        } else {
            binding.tvStatus2d.text = "Starting stream: ${entry.name}..."
            Thread {
                val proxyUrl = mediaProxy.setTarget(cfg, entry.fullPath, entry.size)
                runOnUiThread { playUri(proxyUrl) }
            }.start()
        }
    }

    private fun saveNetPrefs(cfg: NetConfig) {
        getSharedPreferences("skybox_optics", Context.MODE_PRIVATE).edit()
            .putString("net_proto", cfg.protocol.name)
            .putString("net_host", cfg.host)
            .putInt("net_port", cfg.port)
            .putString("net_user", cfg.user)
            .putString("net_pass", cfg.pass)
            .putString("net_path", cfg.path)
            .putString("net_ssh_key", cfg.sshKey)
            .apply()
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
            binding.tvStatus2d.text = "Resolving YouTube stream..."
            vrMenu.setStatus("Resolving YouTube stream...")
            Thread {
                val resolved = YouTubeUrlHelper.resolveDirectStreamUrl(uriStr)
                runOnUiThread {
                    if (resolved != null) {
                        playUri(resolved)
                    } else {
                        val msg = "YouTube blocked direct link — download MP4 to phone"
                        binding.tvStatus2d.text = msg
                        vrMenu.setStatus(msg)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        } else {
            runOnUiThread { playUri(uriStr) }
        }
    }

    private fun playUri(uriStr: String) {
        try {
            isMediaPrepared = false
            binding.tvStatus2d.text = "Loading video..."
            mediaPlayer?.release()
            val mp = MediaPlayer().apply {
                isLooping = true
                val targetSurf = if (inVrMode) vrVideoSurface else if (surface2dReady) binding.surfaceView2d.holder.surface else null
                if (targetSurf != null) setSurface(targetSurf)

                if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                    setDataSource(uriStr)
                } else {
                    setDataSource(this@MainPlayerActivity, Uri.parse(uriStr))
                }

                setOnPreparedListener { player ->
                    isMediaPrepared = true
                    hasMediaLoaded = true
                    renderer.setVideoAspect(player.videoWidth, player.videoHeight)
                    player.start()
                    binding.tvStatus2d.text = "Playing — Tap 'Enter VR' anytime"
                    if (inVrMode) {
                        vrMenu.isVisible = false
                        vrMenu.dirty = true
                    }
                }

                setOnErrorListener { _, what, extra ->
                    val msg = "Video error ($what/$extra)"
                    binding.tvStatus2d.text = msg
                    vrMenu.setStatus(msg)
                    Toast.makeText(this@MainPlayerActivity, msg, Toast.LENGTH_LONG).show()
                    true
                }

                prepareAsync()
            }
            mediaPlayer = mp
        } catch (e: Exception) {
            val msg = "Open failed: ${e.message}"
            binding.tvStatus2d.text = msg
            vrMenu.setStatus(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isMediaPrepared) return
        if (mp.isPlaying) mp.pause() else mp.start()
    }

    private fun seekDelta(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        if (!isMediaPrepared) return
        val dur = mp.duration.coerceAtLeast(0)
        val next = (mp.currentPosition + deltaMs).coerceIn(0, dur)
        mp.seekTo(next)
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!inVrMode) return super.onKeyDown(keyCode, event)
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
        if (inVrMode) {
            binding.glSurfaceView.onResume()
            headTracker.start()
            if (renderer.passthroughEnabled) {
                camSurfaceTexture?.let { cameraPassthrough.start(it) }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        headTracker.stop()
        cameraPassthrough.stop()
        if (inVrMode) binding.glSurfaceView.onPause()
        if (isMediaPrepared) runCatching { mediaPlayer?.pause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(seekUpdateRunnable)
        cameraPassthrough.stop()
        mediaProxy.stop()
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
