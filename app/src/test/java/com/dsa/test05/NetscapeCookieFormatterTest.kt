package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetscapeCookieFormatterTest {

    private val now = 1_800_000_000L

    private fun lines(cookiesTxt: String): List<List<String>> =
        cookiesTxt.trimEnd('\n').split('\n').drop(1).map { it.split('\t') }

    // ---------------------------------------------------------------- 도메인 매핑

    @Test
    fun domainForUrlMapsOnlyYouTubeAndGoogleHosts() {
        assertEquals(".youtube.com", NetscapeCookieFormatter.domainForUrl("https://www.youtube.com"))
        assertEquals(".youtube.com", NetscapeCookieFormatter.domainForUrl("https://m.youtube.com"))
        assertEquals(".youtube.com", NetscapeCookieFormatter.domainForUrl("https://studio.youtube.com/"))
        assertEquals(".youtube.com", NetscapeCookieFormatter.domainForUrl("https://youtube.com"))
        assertEquals(".youtube.com", NetscapeCookieFormatter.domainForUrl("HTTPS://WWW.YOUTUBE.COM:443/path"))
        assertEquals(".google.com", NetscapeCookieFormatter.domainForUrl("https://accounts.google.com"))
        assertEquals(".google.com", NetscapeCookieFormatter.domainForUrl("https://google.com"))

        val bad = listOf(
            null, "", "   ", "www.youtube.com", "ftp://www.youtube.com",
            "javascript:alert(1)", "https://evil.com", "https://youtube.com.evil.com",
            "https://evil-youtube.com", "https://notgoogle.com", "https://user@youtube.com",
            "https://[::1]/"
        )
        bad.forEach { url ->
            assertNull("should reject: $url", NetscapeCookieFormatter.domainForUrl(url))
        }
    }

    // ---------------------------------------------------------------- 헤더 파싱

    @Test
    fun parseCookieHeaderSplitsPairsAndKeepsEqualsInValue() {
        val parsed = NetscapeCookieFormatter.parseCookieHeader(
            "SAPISID=abc123; HSID=def==; LOGIN_INFO=token%3D%3D; empty=; broken; =noname"
        )
        assertEquals(
            listOf(
                "SAPISID" to "abc123",
                "HSID" to "def==",
                "LOGIN_INFO" to "token%3D%3D",
                "empty" to ""
            ),
            parsed
        )
    }

    @Test
    fun parseCookieHeaderDropsInjectionCharactersAndBlankInput() {
        assertTrue(NetscapeCookieFormatter.parseCookieHeader(null).isEmpty())
        assertTrue(NetscapeCookieFormatter.parseCookieHeader("   ").isEmpty())

        val parsed = NetscapeCookieFormatter.parseCookieHeader(
            "GOOD=ok; BAD\nNAME=x; BADVALUE=a\tb; BADVALUE2=a\r\nInjected: 1; #comment=x; ALSO=good"
        )
        assertEquals(listOf("GOOD" to "ok", "ALSO" to "good"), parsed)
    }

    // ---------------------------------------------------------------- 병합·중복 제거

    @Test
    fun mergeCombinesMultipleUrlsAndDedupesPerDomain() {
        val raw = mapOf(
            "https://www.youtube.com" to "SAPISID=YOUTUBE_SECRET; HSID=h1; VISITOR_INFO1_LIVE=v1",
            "https://m.youtube.com" to "SAPISID=YOUTUBE_SECRET; LOGIN_INFO=L1; HSID=h2",
            "https://studio.youtube.com" to "SIDCC=c1; SAPISID=DUPLICATE_SECRET",
            "https://accounts.google.com" to "SAPISID=GOOGLE_SECRET; LOGIN_INFO=GL; NID=n1"
        )
        val merged = NetscapeCookieFormatter.merge(raw)
        val youtube = merged.filter { it.domain == ".youtube.com" }
        val google = merged.filter { it.domain == ".google.com" }

        // .youtube.com: SAPISID(첫 값 유지), HSID(첫 값 유지), VISITOR_INFO1_LIVE, LOGIN_INFO, SIDCC
        assertEquals(
            listOf("SAPISID", "HSID", "VISITOR_INFO1_LIVE", "LOGIN_INFO", "SIDCC"),
            youtube.map { it.name }
        )
        assertEquals("YOUTUBE_SECRET", youtube.first { it.name == "SAPISID" }.value)
        assertEquals("h1", youtube.first { it.name == "HSID" }.value)
        assertEquals(1, youtube.count { it.name == "SAPISID" })

        // .google.com 도메인은 같은 이름이라도 별도로 유지
        assertEquals(listOf("SAPISID", "LOGIN_INFO", "NID"), google.map { it.name })
        assertEquals("GOOGLE_SECRET", google.first { it.name == "SAPISID" }.value)

        assertEquals(8, merged.size)
        assertTrue(merged.all { it.domain == ".youtube.com" || it.domain == ".google.com" })
    }

    @Test
    fun mergeFillsEmptyValueFromLaterUrlAndIgnoresUnknownHosts() {
        val raw = mapOf(
            "https://www.youtube.com" to "SAPISID=; HSID=h1",
            "https://m.youtube.com" to "SAPISID=REAL_SECRET",
            "https://evil.example.com" to "SAPISID=EVIL_SECRET; TRACKER=1",
            "https://youtube.com.evil.com" to "SAPISID=EVIL2"
        )
        val merged = NetscapeCookieFormatter.merge(raw)
        assertEquals(listOf("SAPISID", "HSID"), merged.map { it.name })
        assertEquals("REAL_SECRET", merged.first { it.name == "SAPISID" }.value)
        assertFalse(merged.any { it.value.contains("EVIL") })
    }

    // ---------------------------------------------------------------- Netscape 형식

    @Test
    fun formatProducesHeaderAndSevenTabColumns() {
        val raw = mapOf(
            "https://www.youtube.com" to "SAPISID=abc; VISITOR_INFO1_LIVE=vv; __Secure-3PSID=sec3",
            "https://accounts.google.com" to "LOGIN_INFO=li; NID=nid"
        )
        val txt = NetscapeCookieFormatter.buildCookiesTxt(raw, nowEpochSeconds = now)
        val split = txt.trimEnd('\n').split('\n')
        assertEquals("# Netscape HTTP Cookie File", split[0])
        assertEquals(5, split.size - 1)

        val rows = lines(txt)
        rows.forEach { cols ->
            assertEquals("7 columns: $cols", 7, cols.size)
            assertEquals("/", cols[2])
            assertEquals(now + NetscapeCookieFormatter.ONE_YEAR_SECONDS, cols[4].toLong())
            assertTrue(cols[5].isNotEmpty())
            assertTrue(cols[1] == "TRUE" || cols[1] == "FALSE")
            assertTrue(cols[3] == "TRUE" || cols[3] == "FALSE")
            assertTrue(cols[0] == ".youtube.com" || cols[0] == ".google.com")
        }
        // includeSubdomains 는 도메인 쿠키라 TRUE
        assertTrue(rows.all { it[1] == "TRUE" })

        val sapisid = rows.first { it[5] == "SAPISID" }
        assertEquals(listOf(".youtube.com", "TRUE", "/", "TRUE", "${now + 31_536_000L}", "SAPISID", "abc"), sapisid)

        val visitor = rows.first { it[5] == "VISITOR_INFO1_LIVE" }
        assertEquals("FALSE", visitor[3])

        assertEquals(".google.com", rows.first { it[5] == "LOGIN_INFO" }[0])
        assertEquals(".google.com", rows.first { it[5] == "NID" }[0])
    }

    @Test
    fun formatMarksSecureFlagForSecurePrefixAndAuthCookies() {
        val names = listOf(
            "__Secure-3PSID", "__Secure-1PSID", "__Secure-3PAPISID", "__Secure-1PAPISID",
            "__Host-abc", "SAPISID", "SID", "HSID", "SSID", "APISID", "LOGIN_INFO", "SIDCC"
        )
        val nonSecureNames = listOf("VISITOR_INFO1_LIVE", "PREF", "YSC", "GPS")
        val header = (names + nonSecureNames).joinToString("; ") { "$it=v_$it" }
        val txt = NetscapeCookieFormatter.buildCookiesTxt(mapOf("https://www.youtube.com" to header), now)
        val rows = lines(txt)
        names.forEach { name ->
            val row = rows.first { it[5] == name }
            assertEquals("$name should be secure", "TRUE", row[3])
        }
        nonSecureNames.forEach { name ->
            val row = rows.first { it[5] == name }
            assertEquals("$name should not be secure", "FALSE", row[3])
        }
    }

    @Test
    fun buildCookiesTxtReturnsEmptyWhenNoCookies() {
        assertEquals("", NetscapeCookieFormatter.buildCookiesTxt(emptyMap(), now))
        assertEquals("", NetscapeCookieFormatter.buildCookiesTxt(mapOf("https://www.youtube.com" to null), now))
        assertEquals("", NetscapeCookieFormatter.buildCookiesTxt(mapOf("https://evil.com" to "SAPISID=x"), now))
        assertEquals("", NetscapeCookieFormatter.buildCookiesTxt(mapOf("https://www.youtube.com" to "broken"), now))
    }

    // ---------------------------------------------------------------- 인증 쿠키 판별

    @Test
    fun hasYouTubeAuthCookieRequiresLoginInfoOrSapisid() {
        fun entries(vararg names: String) = names.map {
            NetscapeCookie(".youtube.com", true, "/", true, 0L, it, "v")
        }
        assertTrue(NetscapeCookieFormatter.hasYouTubeAuthCookie(entries("SAPISID")))
        assertTrue(NetscapeCookieFormatter.hasYouTubeAuthCookie(entries("LOGIN_INFO")))
        assertTrue(NetscapeCookieFormatter.hasYouTubeAuthCookie(entries("HSID", "SAPISID", "SID")))
        assertFalse(NetscapeCookieFormatter.hasYouTubeAuthCookie(entries("SID", "HSID", "SSID", "APISID", "SIDCC")))
        assertFalse(NetscapeCookieFormatter.hasYouTubeAuthCookie(entries("__Secure-3PSID", "__Secure-1PSID")))
        assertFalse(NetscapeCookieFormatter.hasYouTubeAuthCookie(emptyList()))

        // 헤더 문자열에서도 같은 기준
        val loggedIn = NetscapeCookieFormatter.merge(
            mapOf("https://www.youtube.com" to "VISITOR_INFO1_LIVE=x; SAPISID=SECRET")
        )
        assertTrue(NetscapeCookieFormatter.hasYouTubeAuthCookie(loggedIn))
        val loggedOut = NetscapeCookieFormatter.merge(
            mapOf("https://www.youtube.com" to "VISITOR_INFO1_LIVE=x; PREF=f1")
        )
        assertFalse(NetscapeCookieFormatter.hasYouTubeAuthCookie(loggedOut))
    }

    @Test
    fun authCookieNameListMatchesMyplayEssentials() {
        assertEquals(
            setOf(
                "LOGIN_INFO", "SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID",
                "SID", "HSID", "SSID", "APISID", "__Secure-3PSID", "__Secure-1PSID", "SIDCC"
            ),
            NetscapeCookieFormatter.AUTH_COOKIE_NAMES
        )
    }

    // ---------------------------------------------------------------- 보안(값 비노출)

    @Test
    fun cookieToStringRedactsValue() {
        val cookie = NetscapeCookie(".youtube.com", true, "/", true, 0L, "SAPISID", "SUPER_SECRET_VALUE")
        val text = cookie.toString() + cookie.hashCode()
        assertFalse(text.contains("SUPER_SECRET_VALUE"))
        assertTrue(cookie.toString().contains("redacted"))
    }

    @Test
    fun countByDomainReportsOnlyCounts() {
        val merged = NetscapeCookieFormatter.merge(
            mapOf(
                "https://www.youtube.com" to "SAPISID=a; HSID=b",
                "https://accounts.google.com" to "LOGIN_INFO=c"
            )
        )
        assertEquals(mapOf(".youtube.com" to 2, ".google.com" to 1), NetscapeCookieFormatter.countByDomain(merged))
    }

    @Test
    fun formatSkipsUnsafeEntriesAndUnknownDomains() {
        val cookies = listOf(
            NetscapeCookie(".youtube.com", true, "/", true, 0L, "SAPISID", "bad\tvalue"),
            NetscapeCookie(".youtube.com", true, "/", true, 0L, "BAD\nNAME", "x"),
            NetscapeCookie("evil.com", true, "/", true, 0L, "SAPISID", "x"),
            NetscapeCookie(".youtube.com", true, "/", true, 0L, "HSID", "safe")
        )
        val txt = NetscapeCookieFormatter.format(cookies, now)
        val rows = lines(txt)
        assertEquals(1, rows.size)
        assertEquals("HSID", rows[0][5])
        assertEquals("safe", rows[0][6])
    }
}
