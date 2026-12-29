package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

/** HTTP 응답(또는 네트워크 실패) 요약. 본문에는 서버 응답만 담기며 로그·진단에 쓰지 않습니다. */
data class ServerHttpResult(
    val statusCode: Int = 0,
    val body: String = "",
    val timedOut: Boolean = false,
    val ioError: Boolean = false
)

/** 실제 네트워크 호출을 단위 테스트에서 대체할 수 있게 분리한 함수형 인터페이스. */
fun interface ServerHttpFetcher {
    fun fetch(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult
}

/** POST 요청을 단위 테스트에서 대체할 수 있게 분리한 함수형 인터페이스. */
fun interface ServerHttpPoster {
    fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult
}

/**
 * Stage 0(서버 yt-dlp) 해석 결과.
 * - [Failure.status] 는 진단에 넣어도 안전한 고정 코드만 가집니다(SERVER_401 등).
 * - [Failure.serverError] 도 영문/숫자/`_` 토큰만 남깁니다. 서버 주소·토큰·스트림 URL 은 절대 담지 않습니다.
 */
sealed class ServerResolveOutcome {
    data class Success(
        val selection: StreamSelection,
        val height: Int,
        val qualityLabel: String,
        val kind: String,
        val qualities: List<QualityOption>,
        val httpHeaders: Map<String, String>,
        /** v1.47: PHONE InnerTube 성공 결과를 캐시에서 되살릴 때 클라이언트 태그 유지(서버 Stage 0 은 빈 값). */
        val client: String = ""
    ) : ServerResolveOutcome()

    data class Failure(
        val status: String,
        val httpStatus: Int = 0,
        val serverError: String = ""
    ) : ServerResolveOutcome()
}

/** 설정 화면 `연결 테스트` 결과(짧은 한글 안내). */
data class ServerConnectionTestResult(
    val ok: Boolean,
    val status: String,
    val message: String
)

/**
 * 설정 화면 `내 쿠키 서버로 전송` 결과.
 * [message]·[status] 에는 쿠키 원문·토큰·서버 주소가 절대 들어가지 않습니다.
 */
data class CookieUploadResult(
    val ok: Boolean,
    val status: String,
    val message: String
)

/**
 * 목록 진입 프리페치 `POST /private-prefetch` 결과(조용한 실패 무시용).
 * [status] 는 진단에 넣어도 안전한 고정 코드만 가지며 서버 주소·토큰·영상 목록은 담지 않습니다.
 */
data class PrefetchOutcome(
    val queued: Boolean,
    val status: String,
    val requested: Int = 0
)

/**
 * myapi `GET /private-resolve?video_id=<11자>&max_height=<높이>` Stage 0 클라이언트.
 *
 * - 요청: `X-API-Key: {token}`, connect 8초 / read 65초 (서버 60초 타임아웃 + 5초 여유)
 * - 응답 JSON 계약:
 *   `{ok, videoId, height, qualityLabel, kind("merged"|"progressive"), videoUrl, audioUrl, httpHeaders, qualities}`
 * - 실패(401/503/COOKIE_REQUIRED/YTDLP_ERROR/손상 JSON/타임아웃/네트워크 오류)는 모두
 *   안전한 고정 상태 코드로 변환해 호출부가 기존 Stage 1 → Stage 2 → 웹 폴백으로 이어 가게 합니다.
 */
object PrivateResolveClient {

    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 65_000
    const val TEST_CONNECT_TIMEOUT_MS = 8_000
    const val TEST_READ_TIMEOUT_MS = 8_000
    const val UPLOAD_CONNECT_TIMEOUT_MS = 8_000
    const val UPLOAD_READ_TIMEOUT_MS = 15_000
    const val PREFETCH_CONNECT_TIMEOUT_MS = 5_000
    const val PREFETCH_READ_TIMEOUT_MS = 5_000

    const val STATUS_OK = "SERVER_OK"
    const val STATUS_401 = "SERVER_401"
    const val STATUS_DISABLED = "SERVER_DISABLED"
    const val STATUS_COOKIE_REQUIRED = "SERVER_COOKIE_REQUIRED"
    const val STATUS_ERROR = "SERVER_ERROR"
    const val STATUS_TIMEOUT = "SERVER_TIMEOUT"
    const val STATUS_NOT_FOUND = "SERVER_404"
    /** v1.51: 유튜브에서 삭제·제거된 영상(서버 응답의 삭제 오류 문구로 확인). */
    const val STATUS_VIDEO_DELETED = DeletedVideoRules.STATUS_VIDEO_DELETED
    const val STATUS_COOKIE_OK = "COOKIE_OK"
    const val STATUS_COOKIE_MISSING_AUTH = "COOKIE_MISSING_AUTH"
    const val STATUS_COOKIE_INVALID = "COOKIE_INVALID"
    const val STATUS_COOKIE_TOO_LARGE = "COOKIE_TOO_LARGE"
    const val STATUS_PREFETCH_QUEUED = "PREFETCH_QUEUED"
    const val STATUS_PREFETCH_404 = "PREFETCH_404"
    const val STATUS_PREFETCH_TIMEOUT = "PREFETCH_TIMEOUT"
    const val STATUS_PREFETCH_DISABLED = "PREFETCH_DISABLED"
    const val STATUS_PREFETCH_ERROR = "PREFETCH_ERROR"
    const val STATUS_PREFETCH_SKIPPED = "PREFETCH_SKIPPED"

    const val HEADER_CONTENT_TYPE = "Content-Type"
    const val CONTENT_TYPE_JSON_UTF8 = "application/json; charset=utf-8"
    const val MSG_MISSING_AUTH = "YouTube 로그인 쿠키가 부족합니다. 로그인 후 다시 시도하세요."

    const val KIND_MERGED = "merged"
    const val KIND_PROGRESSIVE = "progressive"

    private const val MAX_BODY_CHARS = 512 * 1024
    private const val MAX_ERROR_TOKEN_LEN = 24
    private const val MAX_STREAM_URL_LEN = 8192

    /**
     * 서버에서 영상 스트림을 해석합니다(블로킹 — 백그라운드 스레드에서 호출).
     * 반환값에는 서버 주소·토큰·스트림 URL 이 진단용 문자열로 들어가지 않습니다.
     */
    fun resolve(
        config: ServerResolverConfig,
        videoId: String,
        maxHeight: Int = ServerResolverRules.DEFAULT_MAX_HEIGHT,
        fetcher: ServerHttpFetcher = UrlConnectionServerFetcher
    ): ServerResolveOutcome {
        if (!ServerResolverRules.isActive(config)) {
            return ServerResolveOutcome.Failure(STATUS_DISABLED)
        }
        val url = ServerResolverRules.buildResolveUrl(config.baseUrl, videoId, maxHeight)
            ?: return ServerResolveOutcome.Failure(STATUS_ERROR)
        val token = ServerResolverRules.normalizeToken(config.apiToken)
        val headers = mapOf(ServerResolverRules.HEADER_API_KEY to token)
        val result = try {
            fetcher.fetch(url, headers, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        } catch (_: SocketTimeoutException) {
            return ServerResolveOutcome.Failure(STATUS_TIMEOUT)
        } catch (_: IOException) {
            return ServerResolveOutcome.Failure(STATUS_ERROR)
        } catch (_: Exception) {
            return ServerResolveOutcome.Failure(STATUS_ERROR)
        }
        if (result.timedOut) return ServerResolveOutcome.Failure(STATUS_TIMEOUT)
        if (result.ioError) return ServerResolveOutcome.Failure(STATUS_ERROR)
        return parseResponse(result.statusCode, result.body)
    }

    /**
     * 서버 응답(HTTP 코드 + 본문)을 순수하게 해석합니다.
     * - 401 → SERVER_401
     * - 503 → SERVER_DISABLED (서버 기능 꺼짐/토큰 미설정)
     * - `{ok:false, error}` → COOKIE_REQUIRED / UNAUTHORIZED / DISABLED / 그 외 SERVER_ERROR
     * - 손상 JSON → SERVER_ERROR
     */
    fun parseResponse(statusCode: Int, body: String?): ServerResolveOutcome {
        if (statusCode == 401) {
            return ServerResolveOutcome.Failure(STATUS_401, statusCode, "UNAUTHORIZED")
        }
        if (statusCode == 503) {
            val err = extractErrorToken(body).ifBlank { "DISABLED" }
            return ServerResolveOutcome.Failure(STATUS_DISABLED, statusCode, err)
        }
        val root = try {
            JSONObject(body.orEmpty())
        } catch (_: Exception) {
            return ServerResolveOutcome.Failure(
                STATUS_ERROR,
                statusCode,
                if (statusCode in 200..299) "" else "HTTP_$statusCode"
            )
        }
        if (!root.optBoolean("ok", false)) {
            val err = CapturedStreamRules.sanitizeToken(root.optString("error", ""), MAX_ERROR_TOKEN_LEN)
                .uppercase(Locale.ROOT)
            val status = when (err) {
                "COOKIE_REQUIRED" -> STATUS_COOKIE_REQUIRED
                "UNAUTHORIZED" -> STATUS_401
                "DISABLED" -> STATUS_DISABLED
                else -> STATUS_ERROR
            }
            // v1.51: 삭제된 영상만 별도 상태로 올립니다. 쿠키 만료·로그인·타임아웃·일시적 오류는 제외합니다.
            if (status == STATUS_ERROR) {
                val detail = root.optString("detail", "")
                val errIsDeleted = err.contains("VIDEO_DELETED") || err == "DELETED" ||
                    err.contains("VIDEO_REMOVED") || err == "REMOVED" || err == "NO_LONGER_AVAILABLE"
                if (errIsDeleted || DeletedVideoRules.isDeletedErrorText(detail)) {
                    return ServerResolveOutcome.Failure(STATUS_VIDEO_DELETED, statusCode, "VIDEO_DELETED")
                }
            }
            return ServerResolveOutcome.Failure(status, statusCode, err)
        }
        if (statusCode !in 200..299) {
            return ServerResolveOutcome.Failure(STATUS_ERROR, statusCode, "HTTP_$statusCode")
        }

        val videoUrl = safeStreamUrl(root.optString("videoUrl", ""))
            ?: return ServerResolveOutcome.Failure(STATUS_ERROR, statusCode, "NO_FORMAT")
        val audioUrl = safeStreamUrl(root.optString("audioUrl", ""))
        val rawKind = root.optString("kind", "").trim().lowercase(Locale.ROOT)
        val kind = when (rawKind) {
            KIND_MERGED -> KIND_MERGED
            KIND_PROGRESSIVE -> KIND_PROGRESSIVE
            else -> if (audioUrl != null) KIND_MERGED else KIND_PROGRESSIVE
        }
        val height = root.optInt("height", 0).let { if (it > 0) it else 0 }
        val rawLabel = root.optString("qualityLabel", "").trim()
            .let { CapturedStreamRules.sanitizeToken(it, 16) }
        val label = rawLabel.ifBlank { if (height > 0) "${height}p" else "" }
        val qualities = parseQualities(root.optJSONArray("qualities"), height, label)
        val headers = ServerResolverRules.sanitizeHeaders(root.optJSONObject("httpHeaders"))
        val autoHeight = qualities.firstOrNull()?.height ?: height
        val autoLabel = qualities.firstOrNull()?.label ?: label

        val selection: StreamSelection = when (kind) {
            KIND_MERGED -> {
                val audio = audioUrl
                    ?: return ServerResolveOutcome.Failure(STATUS_ERROR, statusCode, "NO_FORMAT")
                StreamSelection.Merged(
                    videoUrl = videoUrl,
                    audioUrl = audio,
                    height = height,
                    qualityLabel = label,
                    videoCodec = "",
                    audioCodec = "",
                    qualities = qualities,
                    autoHeight = autoHeight,
                    autoLabel = autoLabel,
                    source = StreamSource.SERVER,
                    httpHeaders = headers
                )
            }
            else -> StreamSelection.Progressive(
                url = videoUrl,
                height = height,
                qualityLabel = label,
                codec = "",
                qualities = qualities,
                autoHeight = autoHeight,
                autoLabel = autoLabel,
                source = StreamSource.SERVER,
                httpHeaders = headers
            )
        }
        return ServerResolveOutcome.Success(
            selection = selection,
            height = height,
            qualityLabel = label,
            kind = kind,
            qualities = qualities,
            httpHeaders = headers
        )
    }

    /**
     * 설정 화면 `연결 테스트`: 영상 ID 없이 `/private-resolve` 에 무해한 요청을 보내
     * 인증(401/200/400 INVALID_ID) · 비활성(503) · 주소 오류(404) · 네트워크 오류를 즉시 판별합니다.
     */
    fun testConnection(
        config: ServerResolverConfig,
        fetcher: ServerHttpFetcher = UrlConnectionServerFetcher
    ): ServerConnectionTestResult {
        val base = ServerResolverRules.normalizeBaseUrl(config.baseUrl)
            ?: return ServerConnectionTestResult(
                false, "BAD_CONFIG", "서버 주소를 http:// 또는 https://로 입력하세요"
            )
        val token = ServerResolverRules.normalizeToken(config.apiToken)
        if (token.isEmpty()) {
            return ServerConnectionTestResult(false, "BAD_CONFIG", "API 토큰을 입력하세요")
        }
        val url = ServerResolverRules.buildTestUrl(base)
            ?: return ServerConnectionTestResult(false, "BAD_CONFIG", "서버 주소를 확인하세요")
        val headers = mapOf(ServerResolverRules.HEADER_API_KEY to token)
        val result = try {
            fetcher.fetch(url, headers, TEST_CONNECT_TIMEOUT_MS, TEST_READ_TIMEOUT_MS)
        } catch (_: SocketTimeoutException) {
            return ServerConnectionTestResult(
                false, STATUS_TIMEOUT, "연결 시간 초과 · 서버가 응답하지 않습니다"
            )
        } catch (_: Exception) {
            return ServerConnectionTestResult(
                false, STATUS_ERROR, "서버에 연결할 수 없습니다 · 주소를 확인하세요"
            )
        }
        if (result.timedOut) {
            return ServerConnectionTestResult(
                false, STATUS_TIMEOUT, "연결 시간 초과 · 서버가 응답하지 않습니다"
            )
        }
        if (result.ioError) {
            return ServerConnectionTestResult(
                false, STATUS_ERROR, "서버에 연결할 수 없습니다 · 주소를 확인하세요"
            )
        }
        return interpretTestResponse(result.statusCode, result.body)
    }

    /** 연결 테스트 HTTP 응답 해석(순수 로직). */
    fun interpretTestResponse(statusCode: Int, body: String?): ServerConnectionTestResult {
        val err = extractErrorToken(body)
        if (statusCode == 401 || err == "UNAUTHORIZED") {
            return ServerConnectionTestResult(false, STATUS_401, "토큰이 올바르지 않습니다 (401)")
        }
        if (statusCode == 503 || err == "DISABLED") {
            return ServerConnectionTestResult(
                false, STATUS_DISABLED, "서버에서 기능이 꺼져 있습니다 (503 · 서버 토큰 미설정)"
            )
        }
        if (statusCode == 404) {
            return ServerConnectionTestResult(
                false, STATUS_ERROR, "주소를 확인하세요 (404 · /private-resolve 없음)"
            )
        }
        if (statusCode == 403) {
            return ServerConnectionTestResult(false, STATUS_401, "접근이 거부되었습니다 (403)")
        }
        return if (statusCode in 200..299 || statusCode == 400 || statusCode == 422) {
            // 200(정상) 또는 400 INVALID_ID(인증은 통과, 빈 video_id 거부) → 연결·인증 성공
            ServerConnectionTestResult(true, STATUS_OK, "연결 성공 · 서버 인증 확인됨")
        } else {
            ServerConnectionTestResult(false, STATUS_ERROR, "서버 응답 오류 ($statusCode)")
        }
    }

    private fun extractErrorToken(body: String?): String {
        if (body.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(body)
            CapturedStreamRules.sanitizeToken(obj.optString("error", ""), MAX_ERROR_TOKEN_LEN)
                .uppercase(Locale.ROOT)
        } catch (_: Exception) {
            ""
        }
    }

    // ---------------------------------------------------------------- 쿠키 업로드

    /**
     * WebView 에서 추출한 Netscape `cookies.txt` 텍스트를 서버 `POST /private-cookies` 로 전송합니다
     * (블로킹 — 백그라운드 스레드에서 호출).
     *
     * - 요청: `X-API-Key: {token}`, `Content-Type: application/json; charset=utf-8`,
     *   본문 `{"cookiesTxt": "..."}`
     * - 반환 메시지에는 쿠키 원문·토큰·서버 주소가 절대 포함되지 않습니다.
     */
    fun uploadCookies(
        config: ServerResolverConfig,
        cookiesTxt: String,
        poster: ServerHttpPoster = UrlConnectionServerPoster
    ): CookieUploadResult {
        val base = ServerResolverRules.normalizeBaseUrl(config.baseUrl)
            ?: return CookieUploadResult(
                false, "BAD_CONFIG", "서버 주소를 http:// 또는 https://로 입력하세요"
            )
        val token = ServerResolverRules.normalizeToken(config.apiToken)
        if (token.isEmpty()) {
            return CookieUploadResult(false, "BAD_CONFIG", "API 토큰을 입력하세요")
        }
        if (cookiesTxt.isBlank() || !cookiesTxt.startsWith(NetscapeCookieFormatter.HEADER)) {
            return CookieUploadResult(false, STATUS_COOKIE_MISSING_AUTH, MSG_MISSING_AUTH)
        }
        val url = ServerResolverRules.buildCookiesUrl(base)
            ?: return CookieUploadResult(false, "BAD_CONFIG", "서버 주소를 확인하세요")
        val headers = mapOf(
            ServerResolverRules.HEADER_API_KEY to token,
            HEADER_CONTENT_TYPE to CONTENT_TYPE_JSON_UTF8
        )
        val body = try {
            JSONObject().put("cookiesTxt", cookiesTxt).toString()
        } catch (_: Exception) {
            return CookieUploadResult(false, STATUS_COOKIE_INVALID, "쿠키 형식이 올바르지 않습니다")
        }
        val result = try {
            poster.post(url, headers, body, UPLOAD_CONNECT_TIMEOUT_MS, UPLOAD_READ_TIMEOUT_MS)
        } catch (_: SocketTimeoutException) {
            return CookieUploadResult(
                false, STATUS_TIMEOUT, "연결 시간 초과 · 서버가 응답하지 않습니다"
            )
        } catch (_: Exception) {
            return CookieUploadResult(
                false, STATUS_ERROR, "서버에 연결할 수 없습니다 · 주소를 확인하세요"
            )
        }
        if (result.timedOut) {
            return CookieUploadResult(
                false, STATUS_TIMEOUT, "연결 시간 초과 · 서버가 응답하지 않습니다"
            )
        }
        if (result.ioError) {
            return CookieUploadResult(
                false, STATUS_ERROR, "서버에 연결할 수 없습니다 · 주소를 확인하세요"
            )
        }
        return interpretCookieUploadResponse(result.statusCode, result.body)
    }

    /** `POST /private-cookies` HTTP 응답 해석(순수 로직). 메시지에 쿠키·토큰을 넣지 않습니다. */
    fun interpretCookieUploadResponse(statusCode: Int, body: String?): CookieUploadResult {
        val err = extractErrorToken(body)
        if (statusCode == 401 || err == "UNAUTHORIZED") {
            return CookieUploadResult(false, STATUS_401, "토큰 불일치 (401)")
        }
        if (statusCode == 503 || err == "DISABLED") {
            return CookieUploadResult(false, STATUS_DISABLED, "서버 토큰 미설정 (503)")
        }
        if (statusCode == 404) {
            return CookieUploadResult(false, STATUS_NOT_FOUND, "서버 업데이트 필요 (git pull)")
        }
        if (err == "MISSING_AUTH") {
            return CookieUploadResult(false, STATUS_COOKIE_MISSING_AUTH, MSG_MISSING_AUTH)
        }
        if (err == "INVALID_COOKIES") {
            return CookieUploadResult(false, STATUS_COOKIE_INVALID, "쿠키 형식이 올바르지 않습니다 (400)")
        }
        if (statusCode == 413 || err == "TOO_LARGE") {
            return CookieUploadResult(false, STATUS_COOKIE_TOO_LARGE, "쿠키 파일이 너무 큽니다 (413)")
        }
        if (statusCode == 500 || err == "STORE_FAILED") {
            return CookieUploadResult(false, STATUS_ERROR, "서버에 쿠키를 저장하지 못했습니다 (500)")
        }
        if (statusCode == 403) {
            return CookieUploadResult(false, STATUS_401, "접근이 거부되었습니다 (403)")
        }
        if (statusCode in 200..299) {
            val root = try {
                JSONObject(body.orEmpty())
            } catch (_: Exception) {
                null
            }
            if (root != null && root.optBoolean("ok", false)) {
                val count = root.optInt("cookieCount", 0).coerceAtLeast(0)
                return CookieUploadResult(true, STATUS_COOKIE_OK, "쿠키 ${count}개 서버 전송 완료!")
            }
            return CookieUploadResult(false, STATUS_ERROR, "서버 응답을 확인할 수 없습니다")
        }
        return CookieUploadResult(false, STATUS_ERROR, "서버 응답 오류 ($statusCode)")
    }

    // ---------------------------------------------------------------- 목록 프리페치

    /**
     * 목록 진입 시 서버 캐시를 미리 데우는 `POST /private-prefetch` (블로킹 — 백그라운드 스레드에서 호출).
     *
     * - 요청: `X-API-Key: {token}`, `Content-Type: application/json; charset=utf-8`,
     *   본문 `{"video_ids": [..], "videoIds": [..], "max_height": 2160}`
     * - 실패(구버전 404 · 401 · 503 · 타임아웃 · 네트워크 오류 · 손상 응답)는 모두 예외 없이
     *   조용히 무시할 수 있는 고정 상태 코드로만 돌려줍니다.
     * - 반환값에는 서버 주소·토큰·영상 목록이 들어가지 않습니다.
     */
    fun prefetch(
        config: ServerResolverConfig,
        videoIds: List<String>,
        maxHeight: Int = ServerResolverRules.DEFAULT_MAX_HEIGHT,
        poster: ServerHttpPoster = UrlConnectionServerPoster
    ): PrefetchOutcome {
        if (!ServerResolverRules.isActive(config)) {
            return PrefetchOutcome(false, STATUS_PREFETCH_SKIPPED)
        }
        val url = ServerResolverRules.buildPrefetchUrl(config.baseUrl)
            ?: return PrefetchOutcome(false, STATUS_PREFETCH_SKIPPED)
        val body = ServerResolverRules.buildPrefetchBody(videoIds, maxHeight)
            ?: return PrefetchOutcome(false, STATUS_PREFETCH_SKIPPED)
        val token = ServerResolverRules.normalizeToken(config.apiToken)
        val headers = mapOf(
            ServerResolverRules.HEADER_API_KEY to token,
            HEADER_CONTENT_TYPE to CONTENT_TYPE_JSON_UTF8
        )
        val requested = videoIds.map { it.trim() }
            .filter { YouTubeParser.isValidVideoId(it) }
            .distinct()
            .take(ServerResolverRules.MAX_PREFETCH_IDS)
            .size
        return try {
            val result = poster.post(url, headers, body, PREFETCH_CONNECT_TIMEOUT_MS, PREFETCH_READ_TIMEOUT_MS)
            interpretPrefetchResponse(
                result.statusCode,
                result.timedOut,
                result.ioError,
                result.body,
                requested
            )
        } catch (_: SocketTimeoutException) {
            PrefetchOutcome(false, STATUS_PREFETCH_TIMEOUT, requested)
        } catch (_: Exception) {
            PrefetchOutcome(false, STATUS_PREFETCH_ERROR, requested)
        }
    }

    /** `POST /private-prefetch` HTTP 응답 해석(순수 로직). 실패는 모두 queued=false 로 조용히 돌려줍니다. */
    fun interpretPrefetchResponse(
        statusCode: Int,
        timedOut: Boolean = false,
        ioError: Boolean = false,
        body: String? = null,
        requested: Int = 0
    ): PrefetchOutcome {
        if (timedOut) return PrefetchOutcome(false, STATUS_PREFETCH_TIMEOUT, requested)
        if (ioError) return PrefetchOutcome(false, STATUS_PREFETCH_ERROR, requested)
        if (statusCode == 404) return PrefetchOutcome(false, STATUS_PREFETCH_404, requested)
        if (statusCode == 401 || statusCode == 403) return PrefetchOutcome(false, STATUS_401, requested)
        if (statusCode == 503) return PrefetchOutcome(false, STATUS_PREFETCH_DISABLED, requested)
        if (statusCode !in 200..299) return PrefetchOutcome(false, STATUS_PREFETCH_ERROR, requested)
        val root = try {
            JSONObject(body.orEmpty())
        } catch (_: Exception) {
            null
        }
        // 200 HTML 등 구버전/프록시 응답처럼 ok:true 가 아니면 조용히 실패로 처리합니다.
        val ok = root?.optBoolean("ok", false) ?: false
        return if (ok) PrefetchOutcome(true, STATUS_PREFETCH_QUEUED, requested)
        else PrefetchOutcome(false, STATUS_PREFETCH_ERROR, requested)
    }

    private fun safeStreamUrl(raw: String?): String? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty() || url.length > MAX_STREAM_URL_LEN) return null
        if (url.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val lower = url.lowercase(Locale.ROOT)
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return null
        return url
    }

    private fun parseQualities(
        arr: JSONArray?,
        currentHeight: Int,
        currentLabel: String
    ): List<QualityOption> {
        val byHeight = LinkedHashMap<Int, QualityOption>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val h = o.optInt("height", 0)
                if (h <= 0) continue
                val rawLabel = CapturedStreamRules.sanitizeToken(o.optString("label", ""), 16)
                val label = rawLabel.ifBlank { "${h}p" }
                if (!byHeight.containsKey(h)) byHeight[h] = QualityOption(h, label)
            }
        }
        if (currentHeight > 0 && !byHeight.containsKey(currentHeight)) {
            byHeight[currentHeight] = QualityOption(
                currentHeight,
                currentLabel.ifBlank { "${currentHeight}p" }
            )
        }
        return byHeight.values.sortedByDescending { it.height }
    }
}

/** 기본 네트워크 구현(HttpURLConnection). 응답 본문은 최대 512KB 까지만 읽습니다. */
object UrlConnectionServerFetcher : ServerHttpFetcher {

    private const val MAX_BODY_CHARS = 512 * 1024

    override fun fetch(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult {
        var conn: HttpURLConnection? = null
        return try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "test05-android/1.22")
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            conn = c
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = try {
                stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(4096)
                    while (sb.length < MAX_BODY_CHARS) {
                        val n = reader.read(buf, 0, minOf(buf.size, MAX_BODY_CHARS - sb.length))
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                } ?: ""
            } catch (_: Exception) {
                ""
            }
            ServerHttpResult(statusCode = code, body = body)
        } catch (_: SocketTimeoutException) {
            ServerHttpResult(timedOut = true)
        } catch (_: IOException) {
            ServerHttpResult(ioError = true)
        } catch (_: Exception) {
            ServerHttpResult(ioError = true)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * `POST /private-cookies` 기본 구현(HttpURLConnection).
 * 쿠키 본문은 요청 바이트로만 쓰고 로그·예외 메시지에 남기지 않습니다.
 */
object UrlConnectionServerPoster : ServerHttpPoster {

    private const val MAX_BODY_CHARS = 64 * 1024

    override fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult {
        var conn: HttpURLConnection? = null
        return try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                doOutput = true
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "test05-android/1.22")
                setRequestProperty(PrivateResolveClient.HEADER_CONTENT_TYPE, PrivateResolveClient.CONTENT_TYPE_JSON_UTF8)
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            conn = c
            val bytes = body.toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val responseBody = try {
                stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(2048)
                    while (sb.length < MAX_BODY_CHARS) {
                        val n = reader.read(buf, 0, minOf(buf.size, MAX_BODY_CHARS - sb.length))
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                } ?: ""
            } catch (_: Exception) {
                ""
            }
            ServerHttpResult(statusCode = code, body = responseBody)
        } catch (_: SocketTimeoutException) {
            ServerHttpResult(timedOut = true)
        } catch (_: IOException) {
            ServerHttpResult(ioError = true)
        } catch (_: Exception) {
            ServerHttpResult(ioError = true)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
