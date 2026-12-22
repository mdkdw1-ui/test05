package com.dsa.test05

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object YouTubeUtils {
    private val executor = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bitmapCache = ConcurrentHashMap<String, Bitmap>()

    private val idRegexes = listOf(
        Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?.*v=|embed/|v/|shorts/|live/))([A-Za-z0-9_-]{11})"""),
        Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
    )

    fun extractVideoId(input: String): String {
        val text = input.trim()
        for (regex in idRegexes) {
            val match = regex.find(text)
            if (match != null) return match.groupValues[1]
        }
        return ""
    }

    fun extractUrlFromSharedText(sharedText: String?): String {
        if (sharedText.isNullOrBlank()) return ""
        val urlMatch = Regex("""https?://\S+""").find(sharedText)
        return urlMatch?.value?.trimEnd(')', ']', ',', '"', '\'') ?: sharedText.trim()
    }

    fun watchUrl(videoId: String, fallbackUrl: String): String =
        if (videoId.isNotBlank()) "https://www.youtube.com/watch?v=$videoId" else fallbackUrl

    fun loadThumbnail(imageView: ImageView, videoId: String, placeholderRes: Int) {
        imageView.tag = videoId
        if (videoId.isBlank()) {
            imageView.setImageResource(placeholderRes)
            return
        }
        bitmapCache[videoId]?.let { cached ->
            imageView.setImageBitmap(cached)
            return
        }
        imageView.setImageResource(placeholderRes)
        val candidates = listOf(
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
        )
        executor.execute {
            var decoded: Bitmap? = null
            for (urlStr in candidates) {
                decoded = downloadBitmap(urlStr)
                if (decoded != null) break
            }
            if (decoded != null) {
                bitmapCache[videoId] = decoded
                mainHandler.post {
                    if (imageView.tag == videoId) imageView.setImageBitmap(decoded)
                }
            }
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
            }
            conn.inputStream.use { input -> BitmapFactory.decodeStream(input) }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 공개·일부공개 영상의 제목을 oEmbed로 가져옵니다. 비공개 영상은 실패해 null을 돌려줍니다. */
    fun fetchTitle(videoId: String, callback: (String?) -> Unit) {
        if (videoId.isBlank()) {
            callback(null)
            return
        }
        executor.execute {
            var title: String? = null
            var conn: HttpURLConnection? = null
            try {
                val watch = URLEncoder.encode("https://www.youtube.com/watch?v=$videoId", "UTF-8")
                conn = (URL("https://www.youtube.com/oembed?url=$watch&format=json")
                    .openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                if (conn.responseCode == 200) {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    title = JSONObject(raw).optString("title").takeIf { it.isNotBlank() }
                }
            } catch (_: Exception) {
                title = null
            } finally {
                conn?.disconnect()
            }
            mainHandler.post { callback(title) }
        }
    }
}
