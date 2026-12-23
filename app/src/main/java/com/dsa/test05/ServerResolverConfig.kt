package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 서버(yt-dlp) Stage 0 설정 값.
 *
 * 보안: 서버 주소와 API 토큰은 오직 앱 설정 화면에서 사용자가 입력해 폰 내부
 * `SharedPreferences("server_prefs")` 에만 저장합니다. 공개 저장소 코드·백업 JSON·
 * 로그·진단·토스트에는 절대 포함하지 않습니다.
 */
data class ServerResolverConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val apiToken: String = ""
)

/** 서버 설정·URL·헤더에 대한 순수 규칙(Android 의존성 없음, JVM 단위 테스트 대상). */
object ServerResolverRules {

    const val DEFAULT_MAX_HEIGHT = 2160
    const val MIN_MAX_HEIGHT = 144
    const val MAX_MAX_HEIGHT = 4320
    const val PATH_PRIVATE_RESOLVE = "/private-resolve"
    const val PATH_PRIVATE_COOKIES = "/private-cookies"
    const val PATH_PRIVATE_PREFETCH = "/private-prefetch"
    const val HEADER_API_KEY = "X-API-Key"
    const val MAX_PREFETCH_IDS = 10

    private const val MAX_URL_LENGTH = 512
    private const val MAX_TOKEN_LENGTH = 512
    private const val MAX_HEADER_VALUE_LENGTH = 1024
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val ALLOWED_HEADERS = setOf("user-agent", "referer", "origin")

    /**
     * 서버 주소를 정리합니다.
     * - 앞뒤 공백 제거, `http://` / `https://` 만 허용(스킴은 소문자로 정규화)
     * - 끝 슬래시(`/`) 제거, 경로는 유지
     * - 쿼리(`?`)·프래그먼트(`#`)·userinfo(`@`)·공백/제어문자·잘못된 포트는 거부
     * @return 정리된 주소, 허용되지 않으면 null
     */
    fun normalizeBaseUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_URL_LENGTH) return null
        if (text.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
        val lower = text.lowercase(Locale.ROOT)
        val scheme = when {
            lower.startsWith("https://") -> "https"
            lower.startsWith("http://") -> "http"
            else -> return null
        }
        val rest = text.substring(scheme.length + 3)
        if (rest.isEmpty()) return null
        if (rest.contains('?') || rest.contains('#') || rest.contains('@') || rest.contains('\\')) return null
        val authority = rest.substringBefore('/')
        if (authority.isEmpty()) return null

        val host: String
        val portPart: String
        if (authority.startsWith("[")) {
            // IPv6 리터럴 [::1]:8080
            val end = authority.indexOf(']')
            if (end <= 1) return null
            host = authority.substring(0, end + 1)
            val tail = authority.substring(end + 1)
            if (tail.isNotEmpty() && !tail.startsWith(":")) return null
            portPart = tail.removePrefix(":")
        } else {
            host = authority.substringBefore(':')
            portPart = if (authority.contains(':')) authority.substringAfter(':') else ""
            if (host.isEmpty()) return null
            val hostOk = host.all { it.code < 128 && (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') }
            if (!hostOk) return null
        }
        if (portPart.isNotEmpty()) {
            if (portPart.length > 5 || portPart.any { !it.isDigit() }) return null
            val port = portPart.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }

        val pathRaw = rest.substringAfter('/', "")
        val pathTrimmed = pathRaw.trim('/')
        val path = if (pathTrimmed.isEmpty()) "" else "/$pathTrimmed"
        return "$scheme://${authority.lowercase(Locale.ROOT)}$path"
    }

    /** 토큰을 정리합니다(공백 제거, 줄바꿈/제어문자 포함 시 빈 값). */
    fun normalizeToken(raw: String?): String {
        val token = raw?.trim().orEmpty()
        if (token.isEmpty() || token.length > MAX_TOKEN_LENGTH) return ""
        if (token.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return ""
        return token
    }

    /** 설정이 실제로 Stage 0(서버 호출)에 쓰일 수 있는 상태인지: 켜짐 + 올바른 URL + 토큰. */
    fun isActive(config: ServerResolverConfig): Boolean =
        config.enabled && normalizeBaseUrl(config.baseUrl) != null && normalizeToken(config.apiToken).isNotEmpty()

    /** max_height 값을 144~4320 범위로 보정합니다(0 이하면 기본 2160). */
    fun sanitizeMaxHeight(value: Int): Int {
        if (value <= 0) return DEFAULT_MAX_HEIGHT
        return value.coerceIn(MIN_MAX_HEIGHT, MAX_MAX_HEIGHT)
    }

    /**
     * `{baseUrl}/private-resolve?video_id={11자}&max_height={height}` 주소를 만듭니다.
     * 영상 ID가 `^[A-Za-z0-9_-]{11}$` 가 아니거나 주소가 허용되지 않으면 null.
     */
    fun buildResolveUrl(
        baseUrl: String?,
        videoId: String?,
        maxHeight: Int = DEFAULT_MAX_HEIGHT
    ): String? {
        val base = normalizeBaseUrl(baseUrl) ?: return null
        val id = videoId?.trim().orEmpty()
        if (!VIDEO_ID_REGEX.matches(id)) return null
        val h = sanitizeMaxHeight(maxHeight)
        return "$base$PATH_PRIVATE_RESOLVE?video_id=$id&max_height=$h"
    }

    /** 연결 테스트용 무해한 요청 주소(영상 ID 없음 → 서버가 인증/비활성만 즉시 판별). */
    fun buildTestUrl(baseUrl: String?): String? {
        val base = normalizeBaseUrl(baseUrl) ?: return null
        return "$base$PATH_PRIVATE_RESOLVE"
    }

    /** 내 쿠키 업로드용 `{baseUrl}/private-cookies` 주소(POST). */
    fun buildCookiesUrl(baseUrl: String?): String? {
        val base = normalizeBaseUrl(baseUrl) ?: return null
        return "$base$PATH_PRIVATE_COOKIES"
    }

    /** 목록 진입 프리페치용 `{baseUrl}/private-prefetch` 주소(POST). */
    fun buildPrefetchUrl(baseUrl: String?): String? {
        val base = normalizeBaseUrl(baseUrl) ?: return null
        return "$base$PATH_PRIVATE_PREFETCH"
    }

    /**
     * `POST /private-prefetch` 본문 JSON 을 만듭니다.
     * - 유효한 11자 영상 ID 만 남기고 중복 제거, 최대 10개
     * - 남는 ID 가 없으면 null
     * - 서버 필드명 호환을 위해 `video_ids` 와 `videoIds` 를 같은 배열로 넣습니다.
     */
    fun buildPrefetchBody(videoIds: List<String>?, maxHeight: Int = DEFAULT_MAX_HEIGHT): String? {
        if (videoIds.isNullOrEmpty()) return null
        val ids = LinkedHashSet<String>()
        for (raw in videoIds) {
            val id = raw?.trim().orEmpty()
            if (!VIDEO_ID_REGEX.matches(id)) continue
            ids.add(id)
            if (ids.size >= MAX_PREFETCH_IDS) break
        }
        if (ids.isEmpty()) return null
        return try {
            val arr = JSONArray()
            ids.forEach { arr.put(it) }
            JSONObject()
                .put("video_ids", arr)
                .put("videoIds", arr)
                .put("max_height", sanitizeMaxHeight(maxHeight))
                .toString()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 서버 응답의 httpHeaders 중 안전한 `User-Agent` / `Referer` / `Origin` 만 남깁니다.
     * Cookie·Authorization·X-API-Key 등 다른 헤더와 CR/LF·과도하게 긴 값은 버립니다.
     */
    fun sanitizeHeaders(headers: Map<String, String>?): Map<String, String> {
        if (headers.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in headers) {
            val key = rawKey.trim().lowercase(Locale.ROOT)
            if (key !in ALLOWED_HEADERS) continue
            val value = sanitizeHeaderValue(rawValue) ?: continue
            val canonical = when (key) {
                "user-agent" -> "User-Agent"
                "referer" -> "Referer"
                else -> "Origin"
            }
            out[canonical] = value
        }
        return out
    }

    /** org.json `httpHeaders` 객체에서 안전한 헤더만 추출합니다. */
    fun sanitizeHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val raw = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.optString(key, "")
            raw[key] = value
        }
        return sanitizeHeaders(raw)
    }

    private fun sanitizeHeaderValue(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > MAX_HEADER_VALUE_LENGTH) return null
        if (value.any { it == '\r' || it == '\n' || it == '\u0000' || it.code < 0x20 && it != '\t' }) return null
        return value
    }
}

/**
 * 서버(yt-dlp) 설정 전용 저장소.
 * `server_prefs` 라는 별도 SharedPreferences 에만 저장하며, 여행 데이터 백업(TravelStorage)과
 * 완전히 분리되어 있어 백업 JSON 에는 절대 포함되지 않습니다.
 */
class ServerResolverStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ServerResolverConfig {
        val url = prefs.getString(KEY_URL, "").orEmpty()
        val token = prefs.getString(KEY_TOKEN, "").orEmpty()
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        return ServerResolverConfig(enabled = enabled, baseUrl = url, apiToken = token)
    }

    fun save(config: ServerResolverConfig) {
        val normalizedUrl = ServerResolverRules.normalizeBaseUrl(config.baseUrl) ?: config.baseUrl.trim()
        val token = config.apiToken.trim()
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_URL, normalizedUrl)
            .putString(KEY_TOKEN, token)
            .apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_ENABLED).remove(KEY_URL).remove(KEY_TOKEN).apply()
    }

    companion object {
        const val PREFS_NAME = "server_prefs"
        private const val KEY_ENABLED = "server_enabled"
        private const val KEY_URL = "server_url"
        private const val KEY_TOKEN = "server_token"
    }
}
