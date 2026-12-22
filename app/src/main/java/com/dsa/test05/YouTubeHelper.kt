package com.dsa.test05

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object YouTubeHelper {
private val executor = Executors.newFixedThreadPool(3)
private val cache = object : LruCache<String, Bitmap>(
((Runtime.getRuntime().maxMemory() / 1024) / 8).toInt().coerceAtLeast(1024)
) {
override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
}

private val idRegexList = listOf(
    Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?.*v=|shorts/|embed/|live/|v/))([A-Za-z0-9_-]{11})"""),
    Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
)

fun extractVideoId(input: String): String {
    val trimmed = input.trim()
    for (regex in idRegexList) {
        val match = regex.find(trimmed)
        if (match != null) {
            return match.groupValues[1]
        }
    }
    return ""
}

fun extractUrlFromSharedText(text: String): String {
    val urlRegex = Regex("""https?://[^\s]+""")
    return urlRegex.find(text)?.value?.trimEnd('.', ',', ')', ']') ?: text.trim()
}

fun thumbnailUrl(videoId: String): String =
    if (videoId.isBlank()) "" else "[https://i.ytimg.com/vi/$videoId/hqdefault.jpg](https://i.ytimg.com/vi/$videoId/hqdefault.jpg)"

fun watchUrl(videoId: String, fallbackUrl: String): String =
    if (videoId.isNotBlank()) "[https://www.youtube.com/watch?v=$videoId](https://www.youtube.com/watch?v=$videoId)" else fallbackUrl

fun loadThumbnail(videoId: String, onLoaded: (Bitmap?) -> Unit) {
    if (videoId.isBlank()) {
        onLoaded(null)
        return
    }
    cache.get(videoId)?.let {
        onLoaded(it)
        return
    }
    executor.execute {
        var bitmap: Bitmap? = null
        val candidates = listOf(
            "[https://i.ytimg.com/vi/$videoId/hqdefault.jpg](https://i.ytimg.com/vi/$videoId/hqdefault.jpg)",
            "[https://i.ytimg.com/vi/$videoId/mqdefault.jpg](https://i.ytimg.com/vi/$videoId/mqdefault.jpg)"
        )
        for (urlStr in candidates) {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = true
                }
                conn.inputStream.use { stream ->
                    bitmap = BitmapFactory.decodeStream(stream)
                }
                conn.disconnect()
                if (bitmap != null) break
            } catch (_: Exception) {
            }
        }
        if (bitmap != null) {
            cache.put(videoId, bitmap)
        }
        onLoaded(bitmap)
    }
}


}
