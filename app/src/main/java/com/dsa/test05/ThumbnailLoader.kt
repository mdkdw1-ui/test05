package com.dsa.test05

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.webkit.CookieManager
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

enum class ThumbnailCandidateKind { CUSTOM, HQ, MQ, DEFAULT }

data class ThumbnailCandidate(val url: String, val kind: ThumbnailCandidateKind)

/**
 * 썸네일 후보 URL·폴백 순서·캐시 파일 유효성 판단을 담당하는 순수 로직입니다.
 * (Android 의존성이 없어 JUnit 단위 테스트로 검증합니다.)
 */
object ThumbnailRules {
    /**
     * 유튜브가 비공개/삭제 영상에 돌려주는 404 자리표시 JPEG은 120x90에 약 1,097바이트입니다.
     * 실제 썸네일(가장 작은 default.jpg도 보통 2KB 이상)만 통과하도록 하한을 둡니다.
     */
    const val MIN_VALID_BYTES: Long = 1_200L
    const val MIN_VALID_DIMENSION: Int = 90
    const val LOW_RES_PLACEHOLDER_MAX_BYTES: Long = 1_500L

    /** Studio DOM에서 얻은 썸네일 주소를 http(s) 절대 주소로 정리합니다. 잘못된 값이면 null. */
    fun normalizeCustomUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        val url = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> return null
        }
        return url.takeIf { runCatching { URL(it) }.isSuccess }
    }

    /** 원격 후보 순서: 저장된 썸네일 URL(있으면) → hqdefault → mqdefault → default. */
    fun candidateUrls(videoId: String, customUrl: String?): List<ThumbnailCandidate> {
        if (!YouTubeParser.isValidVideoId(videoId)) return emptyList()
        val list = ArrayList<ThumbnailCandidate>(4)
        normalizeCustomUrl(customUrl)?.let {
            list.add(ThumbnailCandidate(it, ThumbnailCandidateKind.CUSTOM))
        }
        list.add(ThumbnailCandidate("https://i.ytimg.com/vi/$videoId/hqdefault.jpg", ThumbnailCandidateKind.HQ))
        list.add(ThumbnailCandidate("https://i.ytimg.com/vi/$videoId/mqdefault.jpg", ThumbnailCandidateKind.MQ))
        list.add(ThumbnailCandidate("https://i.ytimg.com/vi/$videoId/default.jpg", ThumbnailCandidateKind.DEFAULT))
        return list
    }

    /** 디코딩한 이미지가 실제 썸네일인지 판단합니다. 404 자리표시 이미지는 걸러냅니다. */
    fun isUsable(width: Int, height: Int, byteCount: Long): Boolean {
        if (width < MIN_VALID_DIMENSION || height < MIN_VALID_DIMENSION) return false
        if (byteCount < MIN_VALID_BYTES) return false
        if (width <= 120 && height <= 90 && byteCount < LOW_RES_PLACEHOLDER_MAX_BYTES) return false
        return true
    }

    fun isUsableCacheFile(exists: Boolean, sizeBytes: Long): Boolean =
        exists && sizeBytes >= MIN_VALID_BYTES

    fun cacheFileName(videoId: String): String =
        if (YouTubeParser.isValidVideoId(videoId)) "$videoId.jpg" else ""
}

/**
 * 썸네일 로더.
 * 우선순위: ① 메모리 캐시 → ② local filesDir/thumbnails/{videoId}.jpg →
 * ③ 저장된 thumbnailUrl(WebView 쿠키 + Studio Referer) → ④ 공개 URL 폴백(hq→mq→default).
 * 성공한 이미지는 로컬 파일로도 저장해 로그인 없이도 다음에 바로 표시합니다.
 */
object ThumbnailLoader {
    private const val DIR_NAME = "thumbnails"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val executor = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val bitmapCache: LruCache<String, Bitmap> = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val cacheSize = (maxKb / 10).coerceIn(2 * 1024, 24 * 1024) // 2MB ~ 24MB
        object : LruCache<String, Bitmap>(cacheSize) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }
    private val loadInFlight = ConcurrentHashMap.newKeySet<String>()
    private val cacheInFlight = ConcurrentHashMap.newKeySet<String>()

    private data class LoadTag(val videoId: String, val thumbnailUrl: String)

    fun load(
        imageView: ImageView,
        videoId: String,
        thumbnailUrl: String? = null,
        isPrivate: Boolean = false
    ) {
        val custom = thumbnailUrl.orEmpty()
        val tag = LoadTag(videoId, custom)
        imageView.tag = tag
        val placeholderRes = if (isPrivate) R.drawable.bg_thumb_private else R.drawable.bg_thumb_placeholder

        if (!YouTubeParser.isValidVideoId(videoId)) {
            imageView.setImageResource(placeholderRes)
            return
        }
        bitmapCache.get(videoId)?.let { cached ->
            if (!cached.isRecycled) {
                imageView.setImageBitmap(cached)
                return
            }
            bitmapCache.remove(videoId)
        }
        imageView.setImageResource(placeholderRes)

        val lockKey = "$videoId|$custom|${System.identityHashCode(imageView)}"
        if (!loadInFlight.add(lockKey)) return

        val context = imageView.context.applicationContext
        val candidates = ThumbnailRules.candidateUrls(videoId, custom)
        // CookieManager는 메인 스레드에서 읽어야 안전합니다.
        val cookies = HashMap<String, String>()
        candidates.forEach { candidate ->
            if (candidate.kind == ThumbnailCandidateKind.CUSTOM) {
                val cookie = cookieFor(candidate.url)
                if (!cookie.isNullOrBlank()) cookies[candidate.url] = cookie
            }
        }
        val dir = thumbDir(context)
        val cacheFile = File(dir, ThumbnailRules.cacheFileName(videoId))

        executor.execute {
            var decoded: Bitmap? = null
            try {
                // ① 로컬 캐시 파일
                if (cacheFile.exists()) {
                    if (ThumbnailRules.isUsableCacheFile(true, cacheFile.length())) {
                        val fromFile = decodeFile(cacheFile, cacheFile.length())
                        if (fromFile != null) decoded = fromFile else cacheFile.delete()
                    } else {
                        cacheFile.delete()
                    }
                }
                // ② 저장된 썸네일 URL → ③ 공개 URL 폴백
                if (decoded == null) {
                    for (candidate in candidates) {
                        val bytes = downloadBytes(candidate.url, cookies[candidate.url], refererFor(candidate.kind))
                            ?: continue
                        val bmp = decodeBytes(bytes) ?: continue
                        if (!ThumbnailRules.isUsable(bmp.width, bmp.height, bytes.size.toLong())) {
                            bmp.recycle()
                            continue
                        }
                        decoded = bmp
                        saveCache(cacheFile, bytes)
                        break
                    }
                }
            } finally {
                loadInFlight.remove(lockKey)
            }

            val bmp = decoded
            if (bmp != null) {
                bitmapCache.put(videoId, bmp)
                mainHandler.post {
                    if (imageView.tag == tag && !bmp.isRecycled) {
                        imageView.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    /**
     * 수집된 thumbnailUrl들을 백그라운드에서 내려받아 로컬 캐시에 저장합니다.
     * 이미 유효한 캐시가 있으면 건너뜁니다. onDone은 모두 끝난 뒤 메인 스레드에서 호출됩니다.
     */
    fun prefetch(
        context: Context,
        entries: List<Pair<String, String?>>,
        onDone: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val dir = thumbDir(appContext)
        val jobs = ArrayList<Triple<String, String, String?>>()
        val seen = HashSet<String>()

        for ((videoId, rawUrl) in entries) {
            if (!YouTubeParser.isValidVideoId(videoId)) continue
            if (!seen.add(videoId)) continue
            val customUrl = ThumbnailRules.normalizeCustomUrl(rawUrl) ?: continue
            val file = File(dir, ThumbnailRules.cacheFileName(videoId))
            if (ThumbnailRules.isUsableCacheFile(file.exists(), file.length())) continue
            if (!cacheInFlight.add(videoId)) continue
            jobs.add(Triple(videoId, customUrl, cookieFor(customUrl)))
        }

        if (jobs.isEmpty()) {
            onDone?.let { mainHandler.post(it) }
            return
        }

        val remaining = AtomicInteger(jobs.size)
        val finishOne = Runnable {
            if (remaining.decrementAndGet() == 0) {
                onDone?.let { mainHandler.post(it) }
            }
        }

        for ((videoId, url, cookie) in jobs) {
            executor.execute {
                try {
                    val file = File(dir, ThumbnailRules.cacheFileName(videoId))
                    if (!ThumbnailRules.isUsableCacheFile(file.exists(), file.length())) {
                        val bytes = downloadBytes(url, cookie, "https://studio.youtube.com/")
                        if (bytes != null) {
                            val bmp = decodeBytes(bytes)
                            if (bmp != null && ThumbnailRules.isUsable(bmp.width, bmp.height, bytes.size.toLong())) {
                                bmp.recycle()
                                saveCache(file, bytes)
                            } else {
                                bmp?.recycle()
                            }
                        }
                    }
                } finally {
                    cacheInFlight.remove(videoId)
                    finishOne.run()
                }
            }
        }
    }

    /** 테스트/디버그용: 메모리 썸네일 캐시를 비웁니다. */
    fun clearMemoryCache() {
        bitmapCache.evictAll()
    }

    // ---------------------------------------------------------------- v1.42 저장공간·캐시 정리

    /** 디스크 썸네일 캐시: (파일 개수, 전체 바이트). */
    fun diskStats(context: Context): Pair<Int, Long> {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        val files = dir.listFiles() ?: return 0 to 0L
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.isFile && f.name.endsWith(".jpg", ignoreCase = true)) {
                count++
                bytes += f.length()
            }
        }
        return count to bytes
    }

    /** 디스크 썸네일 캐시 파일과 메모리 캐시를 모두 비우고 지운 파일 수를 돌려줍니다. */
    fun clearDiskCache(context: Context): Int {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        val files = dir.listFiles() ?: run {
            bitmapCache.evictAll()
            return 0
        }
        var removed = 0
        for (f in files) {
            if (f.isFile && f.delete()) removed++
        }
        bitmapCache.evictAll()
        return removed
    }

    /** 메모리 썸네일 캐시에 들어 있는 개수(정리 화면 표시용). */
    fun memoryEntryCount(): Int = try {
        bitmapCache.snapshot().size
    } catch (_: Exception) {
        0
    }

    /** 메모리 썸네일 캐시 사용량(KB, 정리 화면 표시용). */
    fun memoryUsageKb(): Long = try {
        bitmapCache.size().toLong()
    } catch (_: Exception) {
        0L
    }

    private fun thumbDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun cookieFor(url: String): String? = try {
        CookieManager.getInstance().getCookie(url)
    } catch (_: Exception) {
        null
    }

    private fun refererFor(kind: ThumbnailCandidateKind): String =
        if (kind == ThumbnailCandidateKind.CUSTOM) "https://studio.youtube.com/" else "https://www.youtube.com/"

    private fun decodeBytes(bytes: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }

    private fun decodeFile(file: File, size: Long): Bitmap? = try {
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        if (bmp == null) {
            null
        } else if (!ThumbnailRules.isUsable(bmp.width, bmp.height, size)) {
            bmp.recycle()
            null
        } else {
            bmp
        }
    } catch (_: Exception) {
        null
    }

    private fun saveCache(file: File, bytes: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp-${System.nanoTime()}")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } catch (_: Exception) {
            // 캐시 저장 실패는 무시합니다. 메모리에는 이미 표시됩니다.
        }
    }

    private fun downloadBytes(urlStr: String, cookie: String?, referer: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_UA)
                setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                setRequestProperty("Referer", referer)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            val c = conn
            if (c.responseCode !in 200..299) return null
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) return null
                    out.write(buf, 0, n)
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) null else bytes
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
