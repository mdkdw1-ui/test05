package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * 스트림 출처: Stage 1 평문 URL 직접 재생 vs Stage 2 가로채기(HD) vs 서버 yt-dlp vs 폰 직접 인증 InnerTube.
 * v1.48: PHONE_FAST 는 TVHTML5/MWEB 360p(itag=18) progressive 로 즉시 재생을 시작하고
 *        뒤에서 서버 HD(720p+)가 도착하면 현재 위치를 유지한 채 교체 대기하는 임시 출처입니다.
 */
enum class StreamSource { DIRECT, CAPTURED, SERVER, PHONE, PHONE_FAST }

/** Stage 1 의 streamingData 에서 뽑은 itag 메타데이터(Stage 2 후보 교차 매칭용). */
data class StreamMeta(
    val itag: Int,
    val height: Int,
    val bitrate: Int,
    val qualityLabel: String,
    val mimeType: String,
    val audioSampleRate: Int = 0
) {
    val isAudio: Boolean get() = mimeType.startsWith("audio/", ignoreCase = true)
    val isVideo: Boolean get() = mimeType.startsWith("video/", ignoreCase = true)
}

/** 표준 YouTube itag 정보(streamingData 메타데이터가 없을 때의 폴백). */
data class ItagInfo(
    val itag: Int,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val isMuxed: Boolean,
    val height: Int,
    val bitrate: Int,
    val qualityLabel: String,
    val mimeType: String,
    val codecFamily: String
)

/**
 * googlevideo `videoplayback` 요청에서 분류한 후보 하나.
 * `url` 은 ExoPlayer 재생용 내부 값이며 진단·토스트·클립보드에는 절대 쓰지 않습니다.
 */
data class CapturedCandidate(
    val itag: Int,
    val url: String,
    val mime: String,
    val isAudio: Boolean,
    val isVideo: Boolean,
    val isMuxed: Boolean,
    val height: Int,
    val qualityLabel: String,
    val bitrate: Int,
    val codecFamily: String
)

/** Stage 2 가로채기 한 틱의 판정 결과. */
data class CaptureTick(
    val shouldFinalize: Boolean,
    val status: String,
    val hasPlayablePair: Boolean
)

/** 사용자에게 보여주고 클립보드로 복사할 짧은 진단 정보(쿠키·토큰·전체 URL 없음). */
data class PlaybackDiagnostics(
    val id: String = "",
    val stage: String = "",
    val status: String = "",
    val cipherCount: Int = 0,
    val maxAvailHeight: Int = 0,
    val capturedItags: List<Int> = emptyList(),
    val sabrSeen: Boolean = false,
    val error: String = "",
    /** 1/2: www.youtube.com 시도인지 m.youtube.com 시도인지(0 = 아직 시도 전). */
    val extractAttempt: Int = 0,
    /** watch 페이지 호스트 토큰: www / m / other / "" (전체 URL 없음). */
    val pageUrlHost: String = "",
    /** ytInitialPlayerResponse 추출 성공 여부. */
    val extractFound: Boolean = false,
    /** 숨김 WebView 의 <video> 상태: playing / paused / missing. */
    val videoPlayState: String = "missing",
    /** 3중 캡처(WebView + ServiceWorker + performance)를 합친 videoplayback 총 요청 수. */
    val captureCount: Int = 0,
    /** WebViewClient.shouldInterceptRequest 경로로 본 videoplayback 요청 수. */
    val webCaptureCount: Int = 0,
    /** ServiceWorkerClient.shouldInterceptRequest 경로로 본 videoplayback 요청 수. */
    val swCaptureCount: Int = 0,
    /** performance resource API(+currentSrc) 경로로 새로 수집한 videoplayback 요청 수. */
    val perfCaptureCount: Int = 0,
    /** ServiceWorkerController 사용 가능·등록 성공 여부. */
    val swSupported: Boolean = false,
    /** performance.getEntriesByType('resource') 총 항목 수(숫자만). */
    val resEntryCount: Int = 0,
    /** player_response / movie_player 에서 본 실제 요청 호스트 토큰: googlevideo / other / none. */
    val playerHost: String = "none",
    /** 다음 영상 프리페치 캐시 히트 여부 토큰: HIT / MISS / none(사용 안 함). */
    val prefetch: String = "none",
    /** Stage -1(폰 직접 인증 InnerTube) 결과 토큰: OK_1080p_480ms / CIPHER_ONLY_390ms / TIMEOUT_4500ms / NO_COOKIE / none. */
    val phoneIT: String = "none",
    /** loadCurrentVideo() 부터 첫 ExoPlayer STATE_READY 까지 걸린 시간(ms). */
    val startupMs: Long = 0L
) {
    fun toShortLog(): String {
        val safeId = CapturedStreamRules.sanitizeVideoId(id)
        val safeStage = CapturedStreamRules.sanitizeToken(stage)
        val safeStatus = CapturedStreamRules.sanitizeToken(status)
        // v1.44: error= 는 32자에서 잘리면 ERROR_CODE_IO_BAD_HTTP_STATUS_403 같은 토큰이
        // ERROR_CODE_IO_BAD_HTTP_STATUS_40 처럼 잘려 원인을 잃습니다. 160자까지 보존합니다.
        val safeError = CapturedStreamRules.sanitizeToken(error, CapturedStreamRules.MAX_ERROR_TOKEN_LEN)
        val safeHost = CapturedStreamRules.normalizeHostToken(pageUrlHost)
        val safePlay = CapturedStreamRules.normalizePlayState(videoPlayState)
        val safeAttempt = extractAttempt.coerceIn(0, 2)
        val safeCaptures = captureCount.coerceAtLeast(0)
        val safeWeb = webCaptureCount.coerceAtLeast(0)
        val safeSw = swCaptureCount.coerceAtLeast(0)
        val safePerf = perfCaptureCount.coerceAtLeast(0)
        val safeRes = resEntryCount.coerceAtLeast(0)
        val safePlayerHost = CapturedStreamRules.normalizePlayerHost(playerHost)
        val safePrefetch = FastStartupRules.normalizePrefetchToken(prefetch)
        val safePhoneIT = PhoneInnerTubeResolver.normalizeDiagToken(phoneIT)
        val safeStartupMs = startupMs.coerceAtLeast(0L)
        val itags = capturedItags.distinct().take(16).joinToString(",")
        return "id=$safeId stage=$safeStage status=$safeStatus cipherCount=$cipherCount " +
            "maxAvailHeight=$maxAvailHeight capturedItags=$itags sabrSeen=$sabrSeen error=$safeError " +
            "extractAttempt=$safeAttempt pageUrlHost=$safeHost extractFound=$extractFound " +
            "videoPlayState=$safePlay captureCount=$safeCaptures webCaptureCount=$safeWeb " +
            "swCaptureCount=$safeSw perfCaptureCount=$safePerf swSupported=$swSupported " +
            "resEntryCount=$safeRes playerHost=$safePlayerHost prefetch=$safePrefetch phoneIT=$safePhoneIT startupMs=$safeStartupMs"
    }
}

/**
 * 페이지 JS 의 performance resource 요약을 파싱·정규화한 결과.
 * `videoplaybackUrls` 는 ExoPlayer 재생 후보로만 쓰이며 진단·로그·토스트에 절대 쓰지 않습니다.
 */
data class PerfResourceParseResult(
    val resourceEntryCount: Int,
    val videoplaybackUrls: List<String>,
    val playerHost: String = "none"
)

/**
 * Stage 2(폰 안에서 YouTube 자체 플레이어가 복호화한 HD URL 가로채기)의 순수 Kotlin 규칙.
 * Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 */
object CapturedStreamRules {

    const val STATUS_CAPTURING = "CAPTURING"
    const val STATUS_OK = "OK"
    const val STATUS_TIMEOUT = "TIMEOUT"
    const val STATUS_TIMEOUT_BELOW_TARGET = "TIMEOUT_BELOW_TARGET"
    const val STATUS_SABR_ONLY = "SABR_ONLY"
    const val STATUS_NO_CAPTURE = "NO_CAPTURE"

    /** v1.44: error= 진단 토큰 최대 길이(기존 32자 잘림 방지, 120자 이상 보존). */
    const val MAX_ERROR_TOKEN_LEN = 160

    /** 기본 Stage 2 타임아웃/대기값(전체 약 9~10초). */
    const val DEFAULT_HARD_TIMEOUT_MS = 9_500L
    const val DEFAULT_UPGRADE_WAIT_MS = 5_000L
    const val DEFAULT_SETTLE_MS = 500L

    private val DROPPED_PLAYBACK_PARAMS = setOf("range", "rn", "rbuf")

    enum class RecordResult { ACCEPTED, SABR_SKIPPED, IGNORED, INVALID }

    enum class SabrFlag { NONE, SABR, UMP, SABR_UMP }

    /**
     * googlevideo.com(또는 그 하위 도메인)의 /videoplayback URL 인지 판별합니다.
     * 다른 도메인·비슷한 이름의 도메인·다른 경로는 모두 거절합니다.
     */
    fun isVideoplaybackUrl(rawUrl: String): Boolean {
        if (rawUrl.isBlank()) return false
        if (!rawUrl.startsWith("https://", ignoreCase = true) &&
            !rawUrl.startsWith("http://", ignoreCase = true)
        ) return false
        val host: String
        val path: String
        try {
            val uri = URI(rawUrl)
            host = uri.host?.lowercase(Locale.ROOT) ?: return false
            path = uri.path ?: return false
        } catch (_: Exception) {
            return false
        }
        if (host != "googlevideo.com" && !host.endsWith(".googlevideo.com")) return false
        return path == "/videoplayback"
    }

    /**
     * ExoPlayer 가 처음부터 끝까지 탐색할 수 있도록 `range`, `rn`, `rbuf` 쿼리만 제거합니다.
     * `expire`, `sig`, `lsig`, `n`, `pot`, `sparams`, `id`, `itag`, `mime`, `clen`, `dur`, `lmt`,
     * `mh`, `mm`, `mn`, `ms`, `mv`, `mvi`, `pl`, `ip`, `initcwndbps`, `c`, `cver`, `requiressl`,
     * `source` 등 나머지 파라미터는 순서와 인코딩 그대로 보존합니다.
     */
    fun normalizePlaybackUrl(rawUrl: String): String? {
        if (!isVideoplaybackUrl(rawUrl)) return null
        val q = rawUrl.indexOf('?')
        if (q < 0) return rawUrl
        val base = rawUrl.substring(0, q)
        val afterQ = rawUrl.substring(q + 1)
        val hash = afterQ.indexOf('#')
        val query = if (hash >= 0) afterQ.substring(0, hash) else afterQ
        val fragment = if (hash >= 0) afterQ.substring(hash) else ""
        val kept = query.split('&').filter { seg ->
            if (seg.isEmpty()) return@filter false
            val key = seg.substringBefore('=')
            key !in DROPPED_PLAYBACK_PARAMS
        }
        return if (kept.isEmpty()) base + fragment else base + "?" + kept.joinToString("&") + fragment
    }

    /** URL 쿼리 파라미터 하나를 디코딩해 돌려줍니다(분류용으로만 사용). */
    fun queryParam(rawUrl: String, key: String): String? {
        val q = rawUrl.indexOf('?')
        if (q < 0) return null
        var query = rawUrl.substring(q + 1)
        val hash = query.indexOf('#')
        if (hash >= 0) query = query.substring(0, hash)
        for (seg in query.split('&')) {
            val eq = seg.indexOf('=')
            val k = if (eq >= 0) seg.substring(0, eq) else seg
            if (k == key) {
                val v = if (eq >= 0) seg.substring(eq + 1) else ""
                return try {
                    URLDecoder.decode(v, "UTF-8")
                } catch (_: Exception) {
                    v
                }
            }
        }
        return null
    }

    /** `sabr=1` / `ump=1` 플래그 판별. SABR/UMP 청크 URL 은 ExoPlayer 직접 재생에 쓰지 않습니다. */
    fun sabrFlag(rawUrl: String): SabrFlag {
        val sabr = queryParam(rawUrl, "sabr") == "1"
        val ump = queryParam(rawUrl, "ump") == "1"
        return when {
            sabr && ump -> SabrFlag.SABR_UMP
            sabr -> SabrFlag.SABR
            ump -> SabrFlag.UMP
            else -> SabrFlag.NONE
        }
    }

    fun isSabrOrUmp(rawUrl: String): Boolean = sabrFlag(rawUrl) != SabrFlag.NONE

    /**
     * WebView 가 실제로 보낸 요청 헤더 중 User-Agent, Referer, Origin 만 남깁니다.
     * Cookie·Authorization·토큰 등 다른 헤더는 절대 넘기지 않습니다(쿠키는 CookieManager 에서 따로 붙임).
     */
    fun filterPlaybackHeaders(headers: Map<String, String>?): Map<String, String> {
        if (headers.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            if (v.isBlank()) continue
            val canonical = when (k.lowercase(Locale.ROOT)) {
                "user-agent" -> "User-Agent"
                "referer" -> "Referer"
                "origin" -> "Origin"
                else -> null
            }
            if (canonical != null) out[canonical] = v
        }
        return out
    }

    /**
     * watch 페이지 URL 에서 호스트 토큰만 추출합니다(www / m / other / "").
     * URL 전체·경로·쿼리는 절대 남기지 않습니다.
     */
    fun pageHostToken(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val host = try {
            URI(url).host?.lowercase(Locale.ROOT).orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when {
            host == "youtube.com" || host == "www.youtube.com" -> "www"
            host == "m.youtube.com" -> "m"
            host.isBlank() -> ""
            else -> "other"
        }
    }

    /** 진단용 pageUrlHost 값은 www / m / other 만 허용하고 나머지는 빈 값으로 버립니다. */
    fun normalizeHostToken(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "www" -> "www"
        "m" -> "m"
        "other" -> "other"
        else -> ""
    }

    /** 숨김 WebView 의 <video> 재생 상태 토큰을 playing / paused / missing 만 허용합니다. */
    fun normalizePlayState(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "playing" -> "playing"
        "paused" -> "paused"
        else -> "missing"
    }

    /**
     * Stage 1 의 ytInitialPlayerResponse 추출이 실패했더라도 videoplayback 요청이 이미 들어왔다면
     * 타임아웃으로 끝내지 않고 Stage 2(가로채기)로 즉시 승격할지 판단합니다.
     */
    fun shouldPromotePreCaptureToStage2(extractFound: Boolean, preCaptureCount: Int): Boolean =
        !extractFound && preCaptureCount > 0

    /** 진단 문자열에 들어가는 값을 영문/숫자와 `_ - . :` 로만 제한합니다(URL·쿠키·서명 차단). */
    fun sanitizeToken(value: String?, maxLen: Int = 32): String {
        if (value.isNullOrBlank()) return ""
        val sb = StringBuilder()
        for (ch in value.trim()) {
            if (sb.length >= maxLen) break
            val allowed = (ch.code < 128 && ch.isLetterOrDigit()) || ch == '_' || ch == '-' || ch == '.' || ch == ':'
            if (allowed) sb.append(ch)
        }
        return sb.toString()
    }

    fun sanitizeVideoId(value: String?): String {
        if (value.isNullOrBlank()) return ""
        val sb = StringBuilder()
        for (ch in value.trim()) {
            if (sb.length >= 16) break
            val allowed = (ch.code < 128 && ch.isLetterOrDigit()) || ch == '_' || ch == '-'
            if (allowed) sb.append(ch)
        }
        return sb.toString()
    }

    /** Stage 2 목표 해상도: 가용 최고 해상도를 4K(2160p) 상한까지 그대로 사용합니다. */
    fun targetHeightFor(maxAvailableHeight: Int): Int = when {
        maxAvailableHeight <= 0 -> 720
        maxAvailableHeight >= 2160 -> 2160
        else -> maxAvailableHeight
    }

    /** player_response 호스트 토큰은 googlevideo / other / none 만 허용합니다(URL·토큰 차단). */
    fun normalizePlayerHost(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "googlevideo" -> "googlevideo"
        "other" -> "other"
        else -> "none"
    }

    /**
     * 페이지 JS 가 돌려준 performance resource 요약을 파싱·정규화합니다.
     * - `{"n":총항목수,"u":["https://.../videoplayback?...",...],"ph":"googlevideo"}`
     * - 또는 URL 배열만 온 경우(문자열로 한 번 더 감싼 경우 포함)도 허용합니다.
     * googlevideo 의 /videoplayback 이 아닌 URL 은 모두 버리고, 정규화한 URL 은 순서를 유지한 채 중복만 제거합니다.
     */
    @Suppress("UNCHECKED_CAST")
    fun parsePerformanceResources(rawJson: String?, maxUrls: Int = 24): PerfResourceParseResult {
        if (rawJson.isNullOrBlank()) return PerfResourceParseResult(0, emptyList(), "none")
        val first: Any = try {
            JSONTokener(rawJson.trim()).nextValue()
        } catch (_: Exception) {
            return PerfResourceParseResult(0, emptyList(), "none")
        }
        val payload: Any = if (first is String) {
            try {
                JSONTokener(first).nextValue()
            } catch (_: Exception) {
                return PerfResourceParseResult(0, emptyList(), "none")
            }
        } else first
        var entryCount = 0
        var host = "none"
        val rawUrls = ArrayList<String>()
        when (payload) {
            is JSONObject -> {
                entryCount = payload.optInt("n", 0).coerceAtLeast(0)
                host = normalizePlayerHost(payload.optString("ph", "none"))
                val arr = payload.optJSONArray("u")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i, "")
                        if (u.isNotBlank()) rawUrls.add(u)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until payload.length()) {
                    val u = payload.optString(i, "")
                    if (u.isNotBlank()) rawUrls.add(u)
                }
                entryCount = rawUrls.size
            }
            else -> return PerfResourceParseResult(0, emptyList(), "none")
        }
        val unique = LinkedHashSet<String>()
        for (raw in rawUrls) {
            val normalized = normalizePlaybackUrl(raw.trim()) ?: continue
            unique.add(normalized)
            if (unique.size >= maxUrls.coerceAtLeast(1)) break
        }
        return PerfResourceParseResult(entryCount, unique.toList(), host)
    }

    fun isSupportedVideoCodec(codec: String): Boolean =
        codec == "avc1" || codec == "vp9" || codec == "av01"

    fun isSupportedAudioCodec(codec: String): Boolean = codec == "mp4a" || codec == "opus"

    fun videoCodecRank(codec: String): Int = when (codec) {
        "avc1" -> 0
        "vp9" -> 1
        "av01" -> 2
        else -> 99
    }

    fun audioCodecRank(codec: String): Int = when (codec) {
        "mp4a" -> 0
        "opus" -> 1
        else -> 99
    }

    /** mimeType 예: `video/mp4; codecs="avc1.640028"` → 코덱 패밀리(avc1/vp9/av01/mp4a/opus/vp8...). */
    fun codecFamilyFromMime(mimeType: String): String {
        val idx = mimeType.indexOf("codecs", ignoreCase = true)
        if (idx < 0) return ""
        val quoteStart = mimeType.indexOf('"', idx)
        val codecs = if (quoteStart >= 0) {
            val quoteEnd = mimeType.indexOf('"', quoteStart + 1)
            if (quoteEnd > quoteStart) mimeType.substring(quoteStart + 1, quoteEnd) else ""
        } else {
            val eq = mimeType.indexOf('=', idx)
            if (eq >= 0) mimeType.substring(eq + 1) else ""
        }
        val c = codecs.substringBefore(',').substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            c.startsWith("avc1") || c.startsWith("avc3") -> "avc1"
            c.startsWith("vp9") || c.startsWith("vp09") -> "vp9"
            c.startsWith("vp8") -> "vp8"
            c.startsWith("av01") -> "av01"
            c.startsWith("mp4a") -> "mp4a"
            c.startsWith("opus") -> "opus"
            c.startsWith("vorbis") -> "vorbis"
            else -> c.take(8)
        }
    }

    private fun video(
        itag: Int,
        height: Int,
        bitrate: Int,
        codec: String,
        container: String,
        label: String = "${height}p"
    ): ItagInfo {
        val mimeType = if (container == "webm") "video/webm; codecs=\"$codec\""
        else "video/mp4; codecs=\"$codec\""
        return ItagInfo(itag, true, false, false, height, bitrate, label, mimeType, codec.prefixIfCodec())
    }

    private fun muxed(itag: Int, height: Int, bitrate: Int): ItagInfo = ItagInfo(
        itag, true, false, true, height, bitrate, "${height}p",
        "video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"", "avc1"
    )

    private fun audio(itag: Int, bitrate: Int, codec: String, container: String): ItagInfo {
        val mimeType = "audio/$container; codecs=\"$codec.40.2\""
        return ItagInfo(itag, false, true, false, 0, bitrate, "", mimeType, codec)
    }

    private fun String.prefixIfCodec(): String = when {
        startsWith("avc1") -> "avc1"
        startsWith("vp09") -> "vp9"
        startsWith("vp9") -> "vp9"
        startsWith("av01") -> "av01"
        startsWith("mp4a") -> "mp4a"
        startsWith("opus") -> "opus"
        else -> this
    }

    private val ITAG_TABLE: Map<Int, ItagInfo> = buildMap {
        // 1080p
        put(137, video(137, 1080, 4_500_000, "avc1.640028", "mp4"))
        put(299, video(299, 1080, 6_000_000, "avc1.64002A", "mp4", "1080p60"))
        put(248, video(248, 1080, 4_000_000, "vp09.00.40.08", "webm"))
        put(399, video(399, 1080, 4_000_000, "av01.0.08M.08", "mp4"))
        put(303, video(303, 1080, 5_500_000, "vp09.00.40.08", "webm", "1080p60"))
        // 720p
        put(136, video(136, 720, 2_500_000, "avc1.4d401f", "mp4"))
        put(298, video(298, 720, 3_500_000, "avc1.4d4020", "mp4", "720p60"))
        put(247, video(247, 720, 2_200_000, "vp09.00.31.08", "webm"))
        put(398, video(398, 720, 2_200_000, "av01.0.05M.08", "mp4"))
        put(302, video(302, 720, 3_000_000, "vp09.00.31.08", "webm", "720p60"))
        // 480p
        put(135, video(135, 480, 1_100_000, "avc1.4d401e", "mp4"))
        put(244, video(244, 480, 900_000, "vp09.00.21.08", "webm"))
        put(397, video(397, 480, 900_000, "av01.0.04M.08", "mp4"))
        // 360p
        put(134, video(134, 360, 600_000, "avc1.4d401e", "mp4"))
        put(243, video(243, 360, 400_000, "vp09.00.11.08", "webm"))
        put(396, video(396, 360, 400_000, "av01.0.01M.08", "mp4"))
        // 240p / 144p
        put(133, video(133, 240, 250_000, "avc1.4d400d", "mp4"))
        put(242, video(242, 240, 200_000, "vp09.00.10.08", "webm"))
        put(395, video(395, 240, 200_000, "av01.0.00M.08", "mp4"))
        put(160, video(160, 144, 100_000, "avc1.4d400c", "mp4"))
        put(278, video(278, 144, 90_000, "vp09.00.10.08", "webm"))
        put(394, video(394, 144, 90_000, "av01.0.00M.08", "mp4"))
        // 1440p (2K)
        put(264, video(264, 1440, 10_000_000, "avc1.640032", "mp4"))
        put(271, video(271, 1440, 9_000_000, "vp09.00.50.08", "webm"))
        put(308, video(308, 1440, 12_000_000, "vp09.00.50.09", "webm", "1440p60"))
        put(400, video(400, 1440, 9_000_000, "av01.0.12M.08", "mp4"))
        // 2160p (4K)
        put(266, video(266, 2160, 22_000_000, "avc1.640033", "mp4"))
        put(313, video(313, 2160, 18_000_000, "vp09.00.51.08", "webm"))
        put(304, video(304, 2160, 20_000_000, "vp09.02.51.10", "webm", "2160p HDR"))
        put(315, video(315, 2160, 26_000_000, "vp09.00.51.09", "webm", "2160p60"))
        put(401, video(401, 2160, 18_000_000, "av01.0.14M.08", "mp4"))
        // 4320p (8K) — 분류만 지원
        put(571, video(571, 4320, 40_000_000, "av01.0.16M.08", "mp4", "4320p"))
        put(702, video(702, 4320, 60_000_000, "av01.0.16M.10", "mp4", "4320p60"))
        // progressive(muxed)
        put(17, muxed(17, 144, 60_000))
        put(18, muxed(18, 360, 500_000))
        put(22, muxed(22, 720, 2_000_000))
        put(43, ItagInfo(43, true, false, true, 360, 400_000, "360p", "video/webm; codecs=\"vp8, vorbis\"", "vp8"))
        // audio
        put(139, audio(139, 48_000, "mp4a", "mp4"))
        put(140, audio(140, 128_000, "mp4a", "mp4"))
        put(141, audio(141, 256_000, "mp4a", "mp4"))
        put(249, audio(249, 50_000, "opus", "webm"))
        put(250, audio(250, 70_000, "opus", "webm"))
        put(251, audio(251, 160_000, "opus", "webm"))
    }

    fun itagInfo(itag: Int): ItagInfo? = ITAG_TABLE[itag]

    fun itagHeight(itag: Int): Int = ITAG_TABLE[itag]?.height ?: 0

    /**
     * 가로챈 videoplayback URL 을 분류합니다.
     * streamingData 에서 얻은 itag 메타데이터가 있으면 표준 테이블보다 우선합니다.
     */
    fun classify(rawUrl: String, metas: Map<Int, StreamMeta> = emptyMap()): CapturedCandidate? {
        if (!isVideoplaybackUrl(rawUrl)) return null
        val normalized = normalizePlaybackUrl(rawUrl) ?: return null
        val itag = queryParam(rawUrl, "itag")?.trim()?.toIntOrNull() ?: 0
        val mimeParam = queryParam(rawUrl, "mime").orEmpty()
        val meta = metas[itag]
        val info = ITAG_TABLE[itag]

        val mime = meta?.mimeType?.takeIf { it.isNotBlank() }
            ?: info?.mimeType?.takeIf { it.isNotBlank() }
            ?: mimeParam
        val mimeLower = mime.lowercase(Locale.ROOT)
        val paramLower = mimeParam.lowercase(Locale.ROOT)

        val baselineVideo: Boolean
        val baselineAudio: Boolean
        when {
            info != null -> {
                baselineVideo = info.isVideo
                baselineAudio = info.isAudio
            }
            meta != null -> {
                baselineVideo = meta.isVideo
                baselineAudio = meta.isAudio
            }
            else -> {
                baselineAudio = paramLower.startsWith("audio/") || mimeLower.startsWith("audio/")
                baselineVideo = !baselineAudio && (paramLower.startsWith("video/") || mimeLower.startsWith("video/"))
            }
        }
        if (!baselineVideo && !baselineAudio) return null

        val isMuxed = info?.isMuxed == true ||
            (baselineVideo && (mime.contains("mp4a", true) || mime.contains("opus", true)))
        val isAudio = baselineAudio && !isMuxed
        val isVideo = baselineVideo
        val height = meta?.height?.takeIf { it > 0 } ?: info?.height ?: 0
        val bitrate = meta?.bitrate?.takeIf { it > 0 } ?: info?.bitrate ?: 0
        val qualityLabel = meta?.qualityLabel?.takeIf { it.isNotBlank() }
            ?: info?.qualityLabel?.takeIf { it.isNotBlank() }
            ?: if (isVideo && height > 0) "${height}p" else ""
        val codec = codecFamilyFromMime(meta?.mimeType.orEmpty())
            .ifBlank { info?.codecFamily.orEmpty() }
            .ifBlank { codecFamilyFromMime(mime) }
            .ifBlank {
                when {
                    mimeLower.startsWith("audio/mp4") -> "mp4a"
                    mimeLower.startsWith("audio/webm") -> "opus"
                    mimeLower.startsWith("video/mp4") -> "avc1"
                    mimeLower.startsWith("video/webm") -> "vp9"
                    else -> ""
                }
            }

        return CapturedCandidate(
            itag = itag,
            url = normalized,
            mime = mime,
            isAudio = isAudio,
            isVideo = isVideo,
            isMuxed = isMuxed,
            height = height,
            qualityLabel = qualityLabel,
            bitrate = bitrate,
            codecFamily = codec
        )
    }

    /**
     * Stage 2 결과와 Stage 1 저화질 대안 중 더 좋은 것을 고릅니다.
     * 해상도가 같으면 가로채기(adaptive merged) 쪽을 우선합니다.
     */
    fun chooseBetter(captured: StreamSelection?, stage1: StreamSelection?): StreamSelection? {
        val c = captured?.takeIf { it !is StreamSelection.WebFallback && it.height > 0 }
        val s = stage1?.takeIf { it !is StreamSelection.WebFallback && it.height > 0 }
        return when {
            c == null -> s
            s == null -> c
            c.height >= s.height -> c
            else -> s
        }
    }
}

/**
 * Stage 2 에서 가로챈 videoplayback 요청을 모아 최고 화질 비디오+오디오 쌍을 고르는 상태 기계.
 *
 * - 저화질(예: 360p) 비디오+오디오가 먼저 잡혀도 목표 해상도 미만이면 최대 [upgradeWaitMs] 동안
 *   더 높은 화질의 요청을 기다립니다.
 * - 목표 해상도 비디오(+오디오 또는 muxed)가 확보되면 [settleMs] 뒤 확정합니다.
 * - 전체 [hardTimeoutMs] 가 지나면 가진 것 중 최고를 확정하거나 실패(SABR_ONLY/TIMEOUT)로 끝냅니다.
 * - `sabr=1`/`ump=1` URL 은 후보로 쓰지 않고 `sabrSeen` 플래그만 남깁니다.
 */
class CapturedStreamBuffer(
    private val metas: Map<Int, StreamMeta> = emptyMap(),
    val targetHeight: Int = 720,
    val startMs: Long = 0L,
    private val hardTimeoutMs: Long = CapturedStreamRules.DEFAULT_HARD_TIMEOUT_MS,
    private val upgradeWaitMs: Long = CapturedStreamRules.DEFAULT_UPGRADE_WAIT_MS,
    private val settleMs: Long = CapturedStreamRules.DEFAULT_SETTLE_MS,
    private val maxCaptures: Int = 64
) {
    private val videos = LinkedHashMap<Int, CapturedCandidate>()
    private val audios = LinkedHashMap<Int, CapturedCandidate>()
    private val seenItags = LinkedHashSet<Int>()
    private var firstPairAtMs: Long? = null
    private var targetReachedAtMs: Long? = null

    var sabrSeen: Boolean = false
        private set

    fun record(rawUrl: String, nowMs: Long): CapturedStreamRules.RecordResult {
        if (!CapturedStreamRules.isVideoplaybackUrl(rawUrl)) return CapturedStreamRules.RecordResult.INVALID
        val flag = CapturedStreamRules.sabrFlag(rawUrl)
        val rawItag = CapturedStreamRules.queryParam(rawUrl, "itag")?.trim()?.toIntOrNull() ?: 0
        if (flag != CapturedStreamRules.SabrFlag.NONE) {
            sabrSeen = true
            if (rawItag > 0) seenItags.add(rawItag)
            return CapturedStreamRules.RecordResult.SABR_SKIPPED
        }
        val candidate = CapturedStreamRules.classify(rawUrl, metas)
            ?: return CapturedStreamRules.RecordResult.IGNORED
        if (candidate.itag > 0) seenItags.add(candidate.itag)
        if (candidate.isAudio) {
            val isNew = !audios.containsKey(candidate.itag)
            if (isNew && videos.size + audios.size >= maxCaptures) return CapturedStreamRules.RecordResult.IGNORED
            audios[candidate.itag] = candidate
        } else if (candidate.isVideo) {
            val isNew = !videos.containsKey(candidate.itag)
            if (isNew && videos.size + audios.size >= maxCaptures) return CapturedStreamRules.RecordResult.IGNORED
            videos[candidate.itag] = candidate
        } else {
            return CapturedStreamRules.RecordResult.IGNORED
        }
        updateProgress(nowMs)
        return CapturedStreamRules.RecordResult.ACCEPTED
    }

    private fun updateProgress(nowMs: Long) {
        val video = bestVideoInternal() ?: return
        val hasAudio = bestAudioInternal() != null
        if (!(video.isMuxed || hasAudio)) return
        if (firstPairAtMs == null) firstPairAtMs = nowMs
        if (video.height >= targetHeight && targetReachedAtMs == null) targetReachedAtMs = nowMs
    }

    fun bestVideo(): CapturedCandidate? = bestVideoInternal()

    fun bestAudio(): CapturedCandidate? = bestAudioInternal()

    private fun bestVideoInternal(): CapturedCandidate? = videos.values
        .asSequence()
        .filter { it.isVideo && it.height > 0 && CapturedStreamRules.isSupportedVideoCodec(it.codecFamily) }
        .sortedWith(VIDEO_ORDER)
        .firstOrNull()

    private fun bestAudioInternal(): CapturedCandidate? = audios.values
        .asSequence()
        .filter { it.isAudio && CapturedStreamRules.isSupportedAudioCodec(it.codecFamily) }
        .sortedWith(AUDIO_ORDER)
        .firstOrNull()

    fun isPlayable(): Boolean {
        val video = bestVideoInternal() ?: return false
        return video.isMuxed || bestAudioInternal() != null
    }

    fun seenItags(): List<Int> = seenItags.toList()

    fun hasFirstPair(): Boolean = firstPairAtMs != null

    fun tick(nowMs: Long): CaptureTick {
        val hardDeadline = startMs + hardTimeoutMs
        val video = bestVideoInternal()
        val audio = bestAudioInternal()
        val playable = video != null && (video.isMuxed || audio != null)

        if (playable && video!!.height >= targetHeight) {
            val reached = targetReachedAtMs ?: nowMs
            if (nowMs >= hardDeadline || nowMs - reached >= settleMs) {
                return CaptureTick(true, CapturedStreamRules.STATUS_OK, true)
            }
            return CaptureTick(false, CapturedStreamRules.STATUS_CAPTURING, true)
        }
        if (playable) {
            val pairAt = firstPairAtMs ?: nowMs
            val deadline = minOf(hardDeadline, pairAt + upgradeWaitMs)
            if (nowMs >= deadline) {
                return CaptureTick(true, CapturedStreamRules.STATUS_TIMEOUT_BELOW_TARGET, true)
            }
            return CaptureTick(false, CapturedStreamRules.STATUS_CAPTURING, true)
        }
        if (nowMs >= hardDeadline) {
            val status = if (sabrSeen) CapturedStreamRules.STATUS_SABR_ONLY else CapturedStreamRules.STATUS_TIMEOUT
            return CaptureTick(true, status, false)
        }
        return CaptureTick(false, CapturedStreamRules.STATUS_CAPTURING, false)
    }

    /**
     * 지금까지 모은 후보로 ExoPlayer 재생용 선택을 만듭니다.
     * 비디오(+오디오)가 없으면 null.
     */
    fun buildSelection(preferHeight: Int? = null): StreamSelection? {
        val videosSorted = videos.values
            .asSequence()
            .filter { it.isVideo && it.height > 0 && CapturedStreamRules.isSupportedVideoCodec(it.codecFamily) }
            .sortedWith(VIDEO_ORDER)
            .toList()
        val bestVideo = videosSorted.firstOrNull() ?: return null
        val chosen = preferHeight?.let { h -> videosSorted.firstOrNull { it.height == h } } ?: bestVideo
        val qualities = LinkedHashMap<Int, QualityOption>()
        for (v in videosSorted) {
            if (!qualities.containsKey(v.height)) {
                qualities[v.height] = QualityOption(v.height, labelOf(v))
            }
        }
        if (chosen.isMuxed) {
            return StreamSelection.Progressive(
                url = chosen.url,
                height = chosen.height,
                qualityLabel = labelOf(chosen),
                codec = chosen.codecFamily,
                qualities = qualities.values.toList(),
                autoHeight = bestVideo.height,
                autoLabel = labelOf(bestVideo),
                source = StreamSource.CAPTURED
            )
        }
        val audio = bestAudioInternal() ?: return null
        return StreamSelection.Merged(
            videoUrl = chosen.url,
            audioUrl = audio.url,
            height = chosen.height,
            qualityLabel = labelOf(chosen),
            videoCodec = chosen.codecFamily,
            audioCodec = audio.codecFamily,
            qualities = qualities.values.toList(),
            autoHeight = bestVideo.height,
            autoLabel = labelOf(bestVideo),
            source = StreamSource.CAPTURED
        )
    }

    private fun labelOf(c: CapturedCandidate): String =
        c.qualityLabel.ifBlank { if (c.height > 0) "${c.height}p" else "" }

    companion object {
        private val VIDEO_ORDER: Comparator<CapturedCandidate> =
            compareByDescending<CapturedCandidate> { it.height }
                .thenBy { CapturedStreamRules.videoCodecRank(it.codecFamily) }
                .thenByDescending { it.bitrate }
                .thenBy { it.itag }

        private val AUDIO_ORDER: Comparator<CapturedCandidate> =
            compareByDescending<CapturedCandidate> { it.bitrate }
                .thenBy { CapturedStreamRules.audioCodecRank(it.codecFamily) }
                .thenBy { it.itag }
    }
}
