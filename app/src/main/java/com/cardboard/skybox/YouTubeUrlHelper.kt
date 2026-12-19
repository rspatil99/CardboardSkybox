package com.cardboard.skybox

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight helper to resolve direct MP4/HLS stream URLs when a user pastes a YouTube link
 * using the InnerTube ANDROID_VR client endpoint. Falls back cleanly if YouTube blocks the IP.
 */
object YouTubeUrlHelper {

    fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("youtube.com/watch") ||
            lower.contains("youtu.be/") ||
            lower.contains("youtube.com/shorts/")
    }

    fun extractVideoId(url: String): String? {
        val vParam = Regex("[?&]v=([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)
        if (vParam != null) return vParam
        val shortMatch = Regex("(?:youtu\\.be/|shorts/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)
        return shortMatch
    }

    fun resolveDirectStreamUrl(youtubeUrl: String): String? {
        val videoId = extractVideoId(youtubeUrl) ?: return null
        return try {
            val endpoint = URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "com.google.android.apps.youtube.vr.oculus/1.57.29 (Linux; U; Android 14)")
            }

            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "ANDROID_VR")
                        put("clientVersion", "1.57.29")
                        put("androidSdkVersion", 34)
                    })
                })
            }

            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            if (conn.responseCode != 200) return null

            val body = conn.inputStream.bufferedReader().readText()
            val json = JSONObject(body)
            val streamingData = json.optJSONObject("streamingData") ?: return null

            // Prefer HLS manifest if available (supports 4K + adaptive)
            val hls = streamingData.optString("hlsManifestUrl", "")
            if (hls.isNotEmpty()) return hls

            // Otherwise pick highest-resolution muxed MP4 format
            val formats = streamingData.optJSONArray("formats") ?: return null
            var bestUrl: String? = null
            var bestHeight = 0
            for (i in 0 until formats.length()) {
                val f = formats.getJSONObject(i)
                val url = f.optString("url", "")
                val height = f.optInt("height", 0)
                if (url.isNotEmpty() && height >= bestHeight) {
                    bestHeight = height
                    bestUrl = url
                }
            }
            bestUrl
        } catch (_: Exception) {
            null
        }
    }
}
