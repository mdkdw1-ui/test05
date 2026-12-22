package com.dsa.test05

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.widget.ImageView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.concurrent.Executors

object YouTubeUtils {
    private val executor = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun extractVideoId(input: String): String = YouTubeParser.extractVideoId(input)

    fun extractUrlFromSharedText(sharedText: String?): String =
        YouTubeParser.extractUrlFromSharedText(sharedText)

    fun watchUrl(videoId: String, fallbackUrl: String): String =
        YouTubeParser.watchUrl(videoId, fallbackUrl)

    /** 유튜브 웹 로그인 세션(쿠키)이 있는지 확인합니다. */
    fun isLoggedIn(): Boolean = try {
        val cookies = CookieManager.getInstance().getCookie("https://www.youtube.com") ?: ""
        cookies.contains("SAPISID") || cookies.contains("LOGIN_INFO") ||
            cookies.contains("__Secure-3PSID") || cookies.contains("__Secure-1PSID")
    } catch (_: Exception) {
        false
    }

    /** 이전 시그니처 호환용. 실제 로딩은 [ThumbnailLoader]가 담당합니다. */
    @Suppress("UNUSED_PARAMETER")
    fun loadThumbnail(imageView: ImageView, videoId: String, placeholderRes: Int) {
        ThumbnailLoader.load(imageView, videoId, null, false)
    }

    /** 공개·일부공개 영상의 제목을 oEmbed로 가져옵니다. 비공개 영상은 실패해 null을 돌려줍니다. */
    fun fetchTitle(videoId: String, callback: (String?) -> Unit) {
        if (!YouTubeParser.isValidVideoId(videoId)) {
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
                    setRequestProperty("User-Agent", "test05-android")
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
            val result = title
            mainHandler.post { callback(result) }
        }
    }
}
