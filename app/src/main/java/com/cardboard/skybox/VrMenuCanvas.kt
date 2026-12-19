package com.cardboard.skybox

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF

class VrMenuCanvas(
    private val onPlayVideo: (String) -> Unit,
    private val onPasteAndPlay: () -> String,
    private val onModeSelected: (VrMode) -> Unit,
    private val onTogglePlayPause: () -> Unit,
    private val onSeekDelta: (Int) -> Unit,
    private val onRecenter: () -> Unit,
    private val onToggleMenu: () -> Unit,
    private val onRefreshFolders: () -> List<VideoFolder>,
    private val onOpticsChanged: (eyeShift: Float, zoom: Float, k1: Float) -> Unit,
    initialEyeShift: Float = 0f,
    initialZoom: Float = 1.18f,
    initialK1: Float = 0.12f
) {
    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        private const val DWELL_MS = 1100L
    }

    enum class Tab { FOLDERS, URL, OPTICS }

    data class UiButton(
        val id: String,
        val rect: RectF,
        val label: String,
        val subLabel: String = "",
        val active: Boolean = false,
        val accent: Boolean = false,
        val onClick: () -> Unit
    )

    val bitmap: Bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)

    @Volatile
    var isVisible = true
    @Volatile
    var dirty = true

    private var currentTab = Tab.FOLDERS
    private var folders: List<VideoFolder> = emptyList()
    private var selectedFolder: VideoFolder? = null
    private var scrollOffset = 0
    private var currentMode = VrMode.CINEMA_2D
    private var urlText = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"
    private var statusLine = "Look at any button (1.1s) or tap screen / Vol+ to click"

    private var eyeShift = initialEyeShift
    private var zoom = initialZoom
    private var k1 = initialK1

    private val buttons = ArrayList<UiButton>()
    private var gazeX = WIDTH / 2f
    private var gazeY = HEIGHT / 2f
    private var gazeOnPanel = false
    private var hoveredId: String? = null
    private var hoverStartMs = 0L

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 12, 18, 32) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 163, 184)
        textSize = 18f
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    fun setFolders(list: List<VideoFolder>) {
        folders = list
        dirty = true
    }

    fun setStatus(msg: String) {
        statusLine = msg
        dirty = true
    }

    fun updateGaze(u: Float, v: Float, onPanel: Boolean) {
        gazeOnPanel = onPanel
        if (onPanel) {
            gazeX = (u * WIDTH).coerceIn(0f, WIDTH.toFloat())
            gazeY = ((1f - v) * HEIGHT).coerceIn(0f, HEIGHT.toFloat())

            val hit = buttons.firstOrNull { it.rect.contains(gazeX, gazeY) }
            if (hit == null) {
                hoveredId = null
            } else if (hit.id != hoveredId) {
                hoveredId = hit.id
                hoverStartMs = System.currentTimeMillis()
            } else {
                val elapsed = System.currentTimeMillis() - hoverStartMs
                if (elapsed >= DWELL_MS) {
                    hoverStartMs = System.currentTimeMillis() + 500L // prevent double trigger
                    hit.onClick()
                }
            }
        } else {
            hoveredId = null
        }
        dirty = true
    }

    fun clickHovered(): Boolean {
        if (!isVisible || !gazeOnPanel) return false
        val hit = buttons.firstOrNull { it.rect.contains(gazeX, gazeY) } ?: return false
        hit.onClick()
        dirty = true
        return true
    }

    fun renderIfNeeded(): Boolean {
        if (!dirty && !gazeOnPanel) return false
        dirty = false
        rebuildLayout()
        draw()
        return true
    }

    private fun rebuildLayout() {
        buttons.clear()

        // Top Bar Tabs & Mode
        buttons.add(UiButton("tab_folders", RectF(24f, 22f, 174f, 76f), "Folders", active = currentTab == Tab.FOLDERS) {
            currentTab = Tab.FOLDERS
            scrollOffset = 0
            folders = onRefreshFolders()
            dirty = true
        })
        buttons.add(UiButton("tab_url", RectF(184f, 22f, 354f, 76f), "Paste / URL", active = currentTab == Tab.URL) {
            currentTab = Tab.URL
            dirty = true
        })

        val modes = listOf(
            VrMode.CINEMA_2D to "2D",
            VrMode.CINEMA_3D_SBS to "3D SBS",
            VrMode.CINEMA_3D_TB to "3D TB",
            VrMode.VR_180_SBS to "180°",
            VrMode.VR_360_MONO to "360°",
            VrMode.VR_360_EAC to "EAC"
        )
        var mx = 370f
        for ((mode, label) in modes) {
            buttons.add(UiButton("mode_${mode.name}", RectF(mx, 22f, mx + 106f, 76f), label, active = currentMode == mode) {
                currentMode = mode
                onModeSelected(mode)
                dirty = true
            })
            mx += 114f
        }

        buttons.add(UiButton("hide_menu", RectF(1070f, 22f, 1254f, 76f), "Hide Menu", accent = true) {
            onToggleMenu()
            dirty = true
        })

        when (currentTab) {
            Tab.FOLDERS -> buildFoldersTab()
            Tab.URL -> buildUrlTab()
            Tab.OPTICS -> buildOpticsTab()
        }

        // Bottom Playback Bar
        buttons.add(UiButton("pb_recenter", RectF(28f, 642f, 200f, 696f), "Recenter") { onRecenter() })
        buttons.add(UiButton("pb_back15", RectF(214f, 642f, 344f, 696f), "-15s") { onSeekDelta(-15000) })
        buttons.add(UiButton("pb_play", RectF(358f, 642f, 568f, 696f), "Play / Pause", accent = true) { onTogglePlayPause() })
        buttons.add(UiButton("pb_fwd15", RectF(582f, 642f, 712f, 696f), "+15s") { onSeekDelta(15000) })
        buttons.add(UiButton("tab_optics", RectF(726f, 642f, 940f, 696f), "Irusu Optics", active = currentTab == Tab.OPTICS) {
            currentTab = if (currentTab == Tab.OPTICS) Tab.FOLDERS else Tab.OPTICS
            dirty = true
        })
        buttons.add(UiButton("pb_refresh", RectF(1070f, 642f, 1252f, 696f), "Refresh") {
            folders = onRefreshFolders()
            dirty = true
        })
    }

    private fun buildOpticsTab() {
        val eyeText = String.format("Eye Gap / IPD Shift: %.2f", eyeShift)
        buttons.add(UiButton("opt_eye_lbl", RectF(40f, 130f, 740f, 210f), eyeText, "Adjust if you see a gap or double image between left & right") {})
        buttons.add(UiButton("opt_eye_m", RectF(770f, 130f, 990f, 210f), "- Closer", accent = true) {
            eyeShift = (eyeShift - 0.02f).coerceIn(-0.20f, 0.20f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })
        buttons.add(UiButton("opt_eye_p", RectF(1010f, 130f, 1230f, 210f), "+ Wider", accent = true) {
            eyeShift = (eyeShift + 0.02f).coerceIn(-0.20f, 0.20f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })

        val zoomText = String.format("Screen Fill / Zoom: %.2fx", zoom)
        buttons.add(UiButton("opt_zoom_lbl", RectF(40f, 250f, 740f, 330f), zoomText, "Increase to remove black edges between left & right") {})
        buttons.add(UiButton("opt_zoom_m", RectF(770f, 250f, 990f, 330f), "- Out") {
            zoom = (zoom - 0.05f).coerceIn(0.80f, 1.60f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })
        buttons.add(UiButton("opt_zoom_p", RectF(1010f, 250f, 1230f, 330f), "+ In") {
            zoom = (zoom + 0.05f).coerceIn(0.80f, 1.60f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })

        val k1Text = String.format("Lens Warp (k1): %.2f", k1)
        buttons.add(UiButton("opt_k1_lbl", RectF(40f, 370f, 740f, 450f), k1Text, "0.00 = Flat (sharpest for big Irusu lenses), 0.12 = Default") {})
        buttons.add(UiButton("opt_k1_m", RectF(770f, 370f, 990f, 450f), "- Less") {
            k1 = (k1 - 0.04f).coerceIn(0.0f, 0.32f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })
        buttons.add(UiButton("opt_k1_p", RectF(1010f, 370f, 1230f, 450f), "+ More") {
            k1 = (k1 + 0.04f).coerceIn(0.0f, 0.32f)
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })

        buttons.add(UiButton("opt_reset", RectF(40f, 495f, 420f, 570f), "Reset Irusu Preset", accent = true) {
            eyeShift = 0.0f
            zoom = 1.18f
            k1 = 0.12f
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })
        buttons.add(UiButton("opt_flat", RectF(450f, 495f, 840f, 570f), "Flat / Zero-Gap Preset") {
            eyeShift = 0.0f
            zoom = 1.00f
            k1 = 0.00f
            onOpticsChanged(eyeShift, zoom, k1)
            dirty = true
        })
    }

    private fun buildFoldersTab() {
        val folder = selectedFolder
        if (folder == null) {
            if (folders.isEmpty()) {
                statusLine = "No local videos found yet (grant Video permission or use Paste / URL)"
            }
            val visible = folders.drop(scrollOffset).take(6)
            var y = 112f
            for ((idx, f) in visible.withIndex()) {
                buttons.add(
                    UiButton(
                        "fld_$idx",
                        RectF(40f, y, 1140f, y + 72f),
                        "📁 ${f.name}",
                        "${f.videos.size} video(s)"
                    ) {
                        selectedFolder = f
                        scrollOffset = 0
                        dirty = true
                    }
                )
                y += 82f
            }
            buttons.add(UiButton("scr_up", RectF(1160f, 112f, 1252f, 340f), "▲") {
                if (scrollOffset > 0) scrollOffset--
                dirty = true
            })
            buttons.add(UiButton("scr_dn", RectF(1160f, 360f, 1252f, 594f), "▼") {
                if (scrollOffset + 6 < folders.size) scrollOffset++
                dirty = true
            })
        } else {
            buttons.add(UiButton("back_flds", RectF(40f, 102f, 290f, 154f), "← All Folders", accent = true) {
                selectedFolder = null
                scrollOffset = 0
                dirty = true
            })
            val visible = folder.videos.drop(scrollOffset).take(5)
            var y = 170f
            for ((idx, v) in visible.withIndex()) {
                val mins = (v.durationMs / 60000L)
                val secs = ((v.durationMs / 1000L) % 60L)
                buttons.add(
                    UiButton(
                        "vid_$idx",
                        RectF(40f, y, 1140f, y + 74f),
                        "▶ ${v.title}",
                        String.format("%02d:%02d", mins, secs)
                    ) {
                        onPlayVideo(v.uri.toString())
                        statusLine = "Playing: ${v.title}"
                        dirty = true
                    }
                )
                y += 84f
            }
            buttons.add(UiButton("scr_up", RectF(1160f, 170f, 1252f, 365f), "▲") {
                if (scrollOffset > 0) scrollOffset--
                dirty = true
            })
            buttons.add(UiButton("scr_dn", RectF(1160f, 380f, 1252f, 580f), "▼") {
                if (scrollOffset + 5 < folder.videos.size) scrollOffset++
                dirty = true
            })
        }
    }

    private fun buildUrlTab() {
        buttons.add(UiButton("url_paste", RectF(40f, 180f, 410f, 244f), "Paste Clipboard & Play", accent = true) {
            val clip = onPasteAndPlay()
            if (clip.isNotEmpty()) {
                urlText = clip
                onPlayVideo(urlText)
                statusLine = "Playing pasted URL"
            } else {
                statusLine = "Clipboard empty — copy a video link first"
            }
            dirty = true
        })
        buttons.add(UiButton("url_play", RectF(430f, 180f, 690f, 244f), "▶ Play This URL", accent = true) {
            if (urlText.isNotEmpty()) {
                onPlayVideo(urlText)
                statusLine = "Loading URL..."
            }
            dirty = true
        })
        buttons.add(UiButton("url_test", RectF(710f, 180f, 990f, 244f), "Test Sample (Bunny)") {
            urlText = "https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"
            onPlayVideo(urlText)
            dirty = true
        })
        buttons.add(UiButton("url_clr", RectF(1010f, 180f, 1240f, 244f), "Clear") {
            urlText = "https://"
            dirty = true
        })

        // Compact VR Keyboard for editing URL inside VR
        val rows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", ".", "/"),
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p", "-", "_"),
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", ":", "?", "="),
            listOf("z", "x", "c", "v", "b", "n", "m", "&", "%", "⌫")
        )
        var ky = 268f
        for (row in rows) {
            var kx = 40f
            val kw = if (row.size == 10) 110f else 94f
            for (key in row) {
                val width = if (key == "⌫") 170f else kw
                buttons.add(UiButton("k_${ky}_$key", RectF(kx, ky, kx + width, ky + 66f), key) {
                    if (key == "⌫") {
                        if (urlText.isNotEmpty()) urlText = urlText.dropLast(1)
                    } else {
                        urlText += key
                    }
                    dirty = true
                })
                kx += width + 6f
            }
            ky += 76f
        }
    }

    private fun draw() {
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        val panelRect = RectF(6f, 6f, WIDTH - 6f, HEIGHT - 6f)
        canvas.drawRoundRect(panelRect, 28f, 28f, bgPaint)
        canvas.drawRoundRect(panelRect, 28f, 28f, borderPaint)

        if (currentTab == Tab.URL) {
            val urlBox = RectF(40f, 102f, 1240f, 162f)
            btnPaint.color = Color.rgb(15, 23, 42)
            canvas.drawRoundRect(urlBox, 12f, 12f, btnPaint)
            textPaint.color = Color.rgb(56, 189, 248)
            val shown = if (urlText.length > 68) "..." + urlText.takeLast(65) else urlText
            canvas.drawText(shown, 60f, 141f, textPaint)
        }

        for (b in buttons) {
            val isHover = b.id == hoveredId
            btnPaint.color = when {
                isHover -> Color.rgb(99, 102, 241)
                b.active -> Color.rgb(139, 92, 246)
                b.accent -> Color.rgb(14, 116, 144)
                else -> Color.rgb(30, 41, 59)
            }
            canvas.drawRoundRect(b.rect, 14f, 14f, btnPaint)
            textPaint.color = Color.WHITE
            val textY = b.rect.centerY() + (if (b.subLabel.isEmpty()) 8f else -2f)
            val maxChars = ((b.rect.width() - 32f) / 13f).toInt().coerceAtLeast(6)
            val lbl = if (b.label.length > maxChars) b.label.take(maxChars - 1) + "…" else b.label
            canvas.drawText(lbl, b.rect.left + 16f, textY, textPaint)
            if (b.subLabel.isNotEmpty()) {
                canvas.drawText(b.subLabel, b.rect.left + 16f, b.rect.bottom - 14f, subTextPaint)
            }
        }

        // Status line
        subTextPaint.color = Color.rgb(148, 163, 184)
        canvas.drawText(statusLine, 850f, 676f, subTextPaint)

        // Gaze cursor + dwell progress ring
        if (gazeOnPanel) {
            reticlePaint.color = Color.rgb(56, 189, 248)
            canvas.drawCircle(gazeX, gazeY, 10f, reticlePaint)
            if (hoveredId != null) {
                val frac = ((System.currentTimeMillis() - hoverStartMs).toFloat() / DWELL_MS).coerceIn(0f, 1f)
                reticlePaint.color = Color.rgb(34, 211, 238)
                val arcRect = RectF(gazeX - 20f, gazeY - 20f, gazeX + 20f, gazeY + 20f)
                canvas.drawArc(arcRect, -90f, 360f * frac, false, reticlePaint)
            }
        }
    }
}
