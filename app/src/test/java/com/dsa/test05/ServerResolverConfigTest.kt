package com.dsa.test05

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerResolverConfigTest {

    // ---------------------------------------------------------------- URL 정규화

    @Test
    fun normalizeBaseUrlStripsTrailingSlashesAndNormalizesScheme() {
        assertEquals("https://example.com", ServerResolverRules.normalizeBaseUrl("https://example.com/"))
        assertEquals("https://example.com", ServerResolverRules.normalizeBaseUrl("  HTTPS://Example.com///  "))
        assertEquals("http://example.com:8080", ServerResolverRules.normalizeBaseUrl("http://example.com:8080/"))
        assertEquals("https://example.com/api", ServerResolverRules.normalizeBaseUrl("https://example.com/api/"))
        assertEquals("http://10.0.0.5:8000/v1", ServerResolverRules.normalizeBaseUrl("http://10.0.0.5:8000/v1//"))
        assertEquals("https://[::1]:8443/base", ServerResolverRules.normalizeBaseUrl("https://[::1]:8443/base/"))
    }

    @Test
    fun normalizeBaseUrlRejectsBadSchemesAndMalformedUrls() {
        val bad = listOf(
            null,
            "",
            "   ",
            "example.com",
            "ftp://example.com",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://",
            "http:///path",
            "https://exa mple.com",
            "https://example.com/?token=abc",
            "https://example.com/#frag",
            "https://user:pass@example.com",
            "https://example.com:99999",
            "https://example.com:0",
            "https://example.com:abc",
            "https://evil.com\\@good.com",
            "https://exa<mple.com",
            "https://example.com/\nHeader: x"
        )
        bad.forEach { raw ->
            assertNull("should reject: $raw", ServerResolverRules.normalizeBaseUrl(raw))
        }
        assertNull(ServerResolverRules.normalizeBaseUrl("https://" + "a".repeat(600) + ".com"))
    }

    @Test
    fun normalizeTokenRejectsWhitespaceAndControlCharacters() {
        assertEquals("abc-123_XYZ", ServerResolverRules.normalizeToken("  abc-123_XYZ  "))
        assertEquals("", ServerResolverRules.normalizeToken(""))
        assertEquals("", ServerResolverRules.normalizeToken("abc def"))
        assertEquals("", ServerResolverRules.normalizeToken("abc\r\nX-Evil: 1"))
        assertEquals("", ServerResolverRules.normalizeToken("a".repeat(600)))
    }

    // ---------------------------------------------------------------- 활성 조건

    @Test
    fun isActiveRequiresEnabledValidUrlAndToken() {
        val ok = ServerResolverConfig(enabled = true, baseUrl = "https://example.com/", apiToken = "tok-123")
        assertTrue(ServerResolverRules.isActive(ok))

        assertFalse(ServerResolverRules.isActive(ok.copy(enabled = false)))
        assertFalse(ServerResolverRules.isActive(ok.copy(baseUrl = "ftp://example.com")))
        assertFalse(ServerResolverRules.isActive(ok.copy(baseUrl = "")))
        assertFalse(ServerResolverRules.isActive(ok.copy(apiToken = "")))
        assertFalse(ServerResolverRules.isActive(ok.copy(apiToken = "   ")))
        assertFalse(ServerResolverRules.isActive(ok.copy(apiToken = "bad token")))
    }

    // ---------------------------------------------------------------- 요청 URL 조합

    @Test
    fun buildResolveUrlCombinesQueryAndNormalizesBase() {
        assertEquals(
            "https://example.com/private-resolve?video_id=dQw4w9WgXcQ&max_height=2160",
            ServerResolverRules.buildResolveUrl("https://example.com/", "dQw4w9WgXcQ")
        )
        assertEquals(
            "http://example.com:8000/api/private-resolve?video_id=abc_-123XYZ&max_height=720",
            ServerResolverRules.buildResolveUrl("http://example.com:8000/api/", "abc_-123XYZ", 720)
        )
        assertEquals(
            "https://example.com/private-resolve?video_id=dQw4w9WgXcQ&max_height=4320",
            ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXcQ", 99999)
        )
        assertEquals(
            "https://example.com/private-resolve?video_id=dQw4w9WgXcQ&max_height=144",
            ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXcQ", 10)
        )
        assertEquals(
            "https://example.com/private-resolve?video_id=dQw4w9WgXcQ&max_height=2160",
            ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXcQ", 0)
        )
    }

    @Test
    fun buildResolveUrlRejectsInvalidVideoIdOrBase() {
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "short", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXcQ1", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXc ", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "dQw4w9WgXcQ&x=1", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com", "한글한글한글한글한", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("https://example.com/../evil", "../etc/passwd", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("ftp://example.com", "dQw4w9WgXcQ", 2160))
        assertNull(ServerResolverRules.buildResolveUrl("", "dQw4w9WgXcQ", 2160))
    }

    @Test
    fun buildTestUrlIsHarmlessEndpointWithoutVideoId() {
        assertEquals(
            "https://example.com/private-resolve",
            ServerResolverRules.buildTestUrl("https://example.com/")
        )
        assertNull(ServerResolverRules.buildTestUrl("nonsense"))
    }

    @Test
    fun sanitizeMaxHeightClampsToAllowedRange() {
        assertEquals(2160, ServerResolverRules.sanitizeMaxHeight(-1))
        assertEquals(2160, ServerResolverRules.sanitizeMaxHeight(0))
        assertEquals(144, ServerResolverRules.sanitizeMaxHeight(100))
        assertEquals(1080, ServerResolverRules.sanitizeMaxHeight(1080))
        assertEquals(4320, ServerResolverRules.sanitizeMaxHeight(8000))
    }

    // ---------------------------------------------------------------- 헤더 필터링

    @Test
    fun sanitizeHeadersKeepsOnlySafePlaybackHeaders() {
        val filtered = ServerResolverRules.sanitizeHeaders(
            mapOf(
                "user-agent" to "Mozilla/5.0 Test",
                "REFERER" to "https://www.youtube.com/",
                "Origin" to "https://www.youtube.com",
                "Cookie" to "SAPISID=secret",
                "Authorization" to "Bearer secret",
                "X-API-Key" to "secret-token",
                "Range" to "bytes=0-",
                "X-Evil" to "bad\r\nInjected: 1"
            )
        )
        assertEquals(setOf("User-Agent", "Referer", "Origin"), filtered.keys)
        assertEquals("Mozilla/5.0 Test", filtered["User-Agent"])
        assertEquals("https://www.youtube.com/", filtered["Referer"])
        assertEquals("https://www.youtube.com", filtered["Origin"])
    }

    @Test
    fun sanitizeHeadersDropsBlankAndUnsafeValues() {
        val filtered = ServerResolverRules.sanitizeHeaders(
            mapOf(
                "User-Agent" to "  ",
                "Referer" to "https://x.y/\nInjected: 1",
                "Origin" to "https://www.youtube.com",
                "Other" to "x"
            )
        )
        assertEquals(mapOf("Origin" to "https://www.youtube.com"), filtered)
        assertTrue(ServerResolverRules.sanitizeHeaders(null as Map<String, String>?).isEmpty())
        assertTrue(ServerResolverRules.sanitizeHeaders(null as JSONObject?).isEmpty())
    }

    @Test
    fun sanitizeHeadersFromJsonObjectFiltersSecrets() {
        val obj = JSONObject().apply {
            put("User-Agent", "UA-1")
            put("Cookie", "SAPISID=secret")
            put("X-API-Key", "tok")
            put("Origin", "https://www.youtube.com")
        }
        val filtered = ServerResolverRules.sanitizeHeaders(obj)
        assertEquals(mapOf("User-Agent" to "UA-1", "Origin" to "https://www.youtube.com"), filtered)
        assertFalse(filtered.keys.any { it.equals("Cookie", true) })
    }

    // ---------------------------------------------------------------- 백업 분리

    @Test
    fun backupPayloadNeverIncludesServerSettings() {
        val payload = BackupPayload(
            folders = listOf(TripFolder(name = " 테스트", dateText = "2026.12")),
            videos = listOf(TravelVideo(folderId = "f", url = "https://youtu.be/dQw4w9WgXcQ", videoId = "dQw4w9WgXcQ", title = "t"))
        )
        val json = payload.toJsonString()
        listOf("server", "apiToken", "api_token", "baseUrl", "server_prefs", "X-API-Key").forEach {
            assertFalse("backup must not contain $it", json.contains(it, ignoreCase = true))
        }
        val root = JSONObject(json)
        assertEquals(setOf("version", "exportedAt", "folders", "videos"), root.keys().asSequence().toSet())
        // 백업 JSON 계약은 여전히 버전 2
        assertNotNull(root.opt("folders"))
    }

    // ---------------------------------------------------------------- 목록 프리페치 URL/본문

    @Test
    fun buildPrefetchUrlNormalizesBaseAndRejectsBadBase() {
        assertEquals(
            "https://example.com/private-prefetch",
            ServerResolverRules.buildPrefetchUrl("https://example.com/")
        )
        assertEquals(
            "http://example.com:8000/api/private-prefetch",
            ServerResolverRules.buildPrefetchUrl("http://example.com:8000/api/")
        )
        assertNull(ServerResolverRules.buildPrefetchUrl(null))
        assertNull(ServerResolverRules.buildPrefetchUrl(""))
        assertNull(ServerResolverRules.buildPrefetchUrl("ftp://example.com"))
        assertNull(ServerResolverRules.buildPrefetchUrl("https://example.com/?x=1"))
        assertNull(ServerResolverRules.buildPrefetchUrl("not-a-url"))
    }

    @Test
    fun buildPrefetchBodyKeepsValidIdsDedupedAndCapped() {
        assertNull(ServerResolverRules.buildPrefetchBody(null))
        assertNull(ServerResolverRules.buildPrefetchBody(emptyList()))
        assertNull(ServerResolverRules.buildPrefetchBody(listOf("short", "bad id", "../x", "")))

        val body = ServerResolverRules.buildPrefetchBody(
            listOf("dQw4w9WgXcQ", "dQw4w9WgXcQ", "bad", "abc_-123XYZ", "  dQw4w9WgXcQ  "),
            maxHeight = 1080
        )
        assertNotNull(body)
        val root = JSONObject(body!!)
        val arr = root.getJSONArray("video_ids")
        assertEquals(2, arr.length())
        assertEquals("dQw4w9WgXcQ", arr.getString(0))
        assertEquals("abc_-123XYZ", arr.getString(1))
        // 서버 필드명 호환 별칭도 같은 배열로 들어갑니다.
        assertEquals(arr.toString(), root.getJSONArray("videoIds").toString())
        assertEquals(1080, root.getInt("max_height"))

        val many = (0 until 15).map { "videoID%04d".format(it) }
        val capped = JSONObject(ServerResolverRules.buildPrefetchBody(many)!!)
        assertEquals(ServerResolverRules.MAX_PREFETCH_IDS, capped.getJSONArray("video_ids").length())
        assertEquals(2160, capped.getInt("max_height"))
        // 11번째 이후 ID 는 잘립니다.
        assertEquals("videoID0009", capped.getJSONArray("video_ids").getString(9))
    }
}
