package com.dsa.test05

import java.util.Locale

/**
 * Netscape `cookies.txt` 한 줄(7탭 컬럼)을 표현합니다.
 *
 * 보안: [toString] 에는 쿠키 값을 절대 넣지 않습니다. 로그·진단·크래시 리포트에
 * 이 객체가 찍혀도 쿠키 원문이 새지 않도록 값은 항상 `<redacted>` 로 대체합니다.
 */
data class NetscapeCookie(
    val domain: String,
    val includeSubdomains: Boolean,
    val path: String,
    val secure: Boolean,
    val expires: Long,
    val name: String,
    val value: String
) {
    override fun toString(): String =
        "NetscapeCookie(domain=$domain, name=$name, secure=$secure, value=<redacted>)"
}

/**
 * WebView `CookieManager.getCookie(url)` 가 주는 `"name=value; name2=value2"` 문자열을
 * yt-dlp 가 읽는 **Netscape HTTP Cookie File** 형식으로 변환하는 순수 Kotlin 로직입니다.
 *
 * - Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 * - 쿠키 값은 메모리에서만 다루며 파일·SharedPreferences·로그·토스트에 저장/출력하지 않습니다.
 * - `myplay` `YouTubeLoginActivity.kt` 와 같은 필수 인증 쿠키 기준을 씁니다
 *   (LOGIN_INFO 또는 SAPISID 가 있어야 로그인 완료).
 */
object NetscapeCookieFormatter {

    const val HEADER = "# Netscape HTTP Cookie File"
    const val ONE_YEAR_SECONDS: Long = 365L * 24L * 60L * 60L
    const val DOMAIN_YOUTUBE = ".youtube.com"
    const val DOMAIN_GOOGLE = ".google.com"

    /** WebView 쿠키를 읽어 올 YouTube/Google URL 목록(고정 순서). */
    val COOKIE_URLS: List<String> = listOf(
        "https://www.youtube.com",
        "https://m.youtube.com",
        "https://studio.youtube.com",
        "https://youtube.com",
        "https://accounts.google.com"
    )

    /** myplay 기준 필수 인증 쿠키 이름 목록. */
    val AUTH_COOKIE_NAMES: Set<String> = setOf(
        "LOGIN_INFO",
        "SAPISID",
        "__Secure-3PAPISID",
        "__Secure-1PAPISID",
        "SID",
        "HSID",
        "SSID",
        "APISID",
        "__Secure-3PSID",
        "__Secure-1PSID",
        "SIDCC"
    )

    /** `__Secure-`/`__Host-` 외에도 항상 secure=TRUE 로 기록할 인증 쿠키들. */
    private val SECURE_COOKIE_NAMES: Set<String> = setOf(
        "SAPISID",
        "SID",
        "HSID",
        "SSID",
        "APISID",
        "LOGIN_INFO",
        "SIDCC"
    )

    /**
     * URL 의 호스트를 Netscape 도메인(`.youtube.com` / `.google.com`)으로 매핑합니다.
     * YouTube·Google 계열이 아닌 호스트나 잘못된 URL 은 null 을 돌려줍니다.
     */
    fun domainForUrl(url: String?): String? {
        val host = hostOf(url) ?: return null
        return when {
            host == "youtube.com" || host.endsWith(".youtube.com") -> DOMAIN_YOUTUBE
            host == "google.com" || host.endsWith(".google.com") -> DOMAIN_GOOGLE
            else -> null
        }
    }

    private fun hostOf(url: String?): String? {
        val text = url?.trim().orEmpty()
        if (text.isEmpty() || text.length > 512) return null
        val lower = text.lowercase(Locale.ROOT)
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = lower.substring(0, schemeEnd)
        if (scheme != "https" && scheme != "http") return null
        val rest = lower.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || authority.contains('@') || authority.startsWith("[")) return null
        val host = authority.substringBefore(':').trimEnd('.')
        if (host.isEmpty() || host.length > 253) return null
        val hostOk = host.all { it.code < 128 && (it.isLetterOrDigit() || it == '.' || it == '-') }
        return if (hostOk) host else null
    }

    /**
     * `name=value; name2=value2` 쿠키 헤더를 (name, value) 목록으로 파싱합니다.
     * 형식이 깨진 항목, 값에 탭·줄바꿈·제어문자가 섞인 항목은 Netscape 파일 주입을 막기 위해 버립니다.
     */
    fun parseCookieHeader(raw: String?): List<Pair<String, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (part in raw.split(';')) {
            val piece = part.trim()
            if (piece.isEmpty()) continue
            val eq = piece.indexOf('=')
            if (eq <= 0) continue
            val name = piece.substring(0, eq).trim()
            val value = piece.substring(eq + 1).trim()
            if (!isSafeName(name) || !isSafeValue(value)) continue
            if (name.startsWith("#")) continue
            out.add(name to value)
        }
        return out
    }

    private fun isSafeName(text: String): Boolean =
        text.isNotEmpty() && text.length <= 256 &&
            text.none { it.code < 0x20 || it.code == 0x7f || it == ';' || it == '=' || it == '\t' || it == ' ' }

    private fun isSafeValue(text: String): Boolean =
        text.length <= 4096 && text.none { it.code < 0x20 || it.code == 0x7f }

    /** `__Secure-` / `__Host-` 접두사나 인증 쿠키 이름이면 secure=TRUE. */
    fun isSecureName(name: String): Boolean =
        name.startsWith("__Secure-") || name.startsWith("__Host-") || name in SECURE_COOKIE_NAMES

    /**
     * URL별 쿠키 문자열을 `.youtube.com` / `.google.com` 도메인으로 병합하고
     * (도메인, 이름) 기준 중복을 제거합니다. 먼저 나온 값을 유지하되 값이 비어 있으면
     * 뒤에 나온 비어 있지 않은 값으로 채웁니다.
     */
    fun merge(rawByUrl: Map<String, String?>): List<NetscapeCookie> {
        val merged = LinkedHashMap<String, NetscapeCookie>()
        val orderedUrls = COOKIE_URLS + rawByUrl.keys.filter { it !in COOKIE_URLS }
        for (url in orderedUrls) {
            if (!rawByUrl.containsKey(url)) continue
            val domain = domainForUrl(url) ?: continue
            for ((name, value) in parseCookieHeader(rawByUrl[url])) {
                val key = domain + "\u0000" + name
                val existing = merged[key]
                if (existing == null) {
                    merged[key] = NetscapeCookie(
                        domain = domain,
                        includeSubdomains = true,
                        path = "/",
                        secure = isSecureName(name),
                        expires = 0L,
                        name = name,
                        value = value
                    )
                } else if (existing.value.isEmpty() && value.isNotEmpty()) {
                    merged[key] = existing.copy(value = value)
                }
            }
        }
        return merged.values.toList()
    }

    /** myplay YouTubeLoginActivity 와 같은 기준: LOGIN_INFO 또는 SAPISID 가 있어야 로그인 완료. */
    fun hasYouTubeAuthCookie(cookies: List<NetscapeCookie>): Boolean =
        cookies.any { it.name == "LOGIN_INFO" || it.name == "SAPISID" }

    /**
     * URL별 쿠키 문자열을 Netscape `cookies.txt` 텍스트로 만듭니다.
     * 쿠키가 하나도 없으면 빈 문자열을 돌려줍니다.
     */
    fun buildCookiesTxt(
        rawByUrl: Map<String, String?>,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): String = format(merge(rawByUrl), nowEpochSeconds)

    /**
     * 병합된 쿠키를 Netscape HTTP Cookie File 형식으로 직렬화합니다.
     * 컬럼: `domain \t includeSubdomains \t path \t secure \t expiry \t name \t value`
     */
    fun format(
        cookies: List<NetscapeCookie>,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
    ): String {
        val valid = cookies.filter {
            (it.domain == DOMAIN_YOUTUBE || it.domain == DOMAIN_GOOGLE) &&
                isSafeName(it.name) && isSafeValue(it.value)
        }
        if (valid.isEmpty()) return ""
        val defaultExpiry = nowEpochSeconds + ONE_YEAR_SECONDS
        val sb = StringBuilder()
        sb.append(HEADER).append('\n')
        for (c in valid) {
            val expiry = if (c.expires > nowEpochSeconds) c.expires else defaultExpiry
            sb.append(c.domain)
                .append('\t').append(if (c.includeSubdomains) "TRUE" else "FALSE")
                .append('\t').append(c.path.ifBlank { "/" })
                .append('\t').append(if (c.secure) "TRUE" else "FALSE")
                .append('\t').append(expiry)
                .append('\t').append(c.name)
                .append('\t').append(c.value)
                .append('\n')
        }
        return sb.toString()
    }

    /** 쿠키 이름·값 없이 도메인별 개수만 돌려줍니다(진단용으로도 안전). */
    fun countByDomain(cookies: List<NetscapeCookie>): Map<String, Int> =
        cookies.groupingBy { it.domain }.eachCount()
}
