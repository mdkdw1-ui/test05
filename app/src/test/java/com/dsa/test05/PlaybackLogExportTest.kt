package com.dsa.test05

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.44: 로그 잘림 수정·핵심 로그 압축·전체 내보내기 무절단·파일명 규칙 단위 테스트.
 */
class PlaybackLogExportTest {

    @Before
    fun setUp() {
        PlaybackDebugLog.clear()
    }

    @After
    fun tearDown() {
        PlaybackDebugLog.clear()
    }

    // ------------------------------------------------------------ error= 잘림 수정

    @Test
    fun errorTokenLongerThan32CharsIsNotTruncated() {
        // v1.43까지는 sanitizeToken 기본 32자에 걸려 ERROR_CODE_IO_BAD_HTTP_STATUS_403 이
        // ERROR_CODE_IO_BAD_HTTP_STATUS_40 으로 잘렸습니다.
        val log = PlaybackDiagnostics(
            id = "XsjtTAh-PQA",
            stage = "0",
            status = "PLAYER_ERROR",
            error = "ERROR_CODE_IO_BAD_HTTP_STATUS_403"
        ).toShortLog()
        assertTrue(log, log.contains("error=ERROR_CODE_IO_BAD_HTTP_STATUS_403 "))
        assertFalse(log, log.contains("error=ERROR_CODE_IO_BAD_HTTP_STATUS_40 "))
    }

    @Test
    fun errorTokenKeepsAtLeast120Chars() {
        val token = "ERROR_" + "X".repeat(134) // 140자
        val log = PlaybackDiagnostics(status = "PLAYER_ERROR", error = token).toShortLog()
        assertTrue(log, log.contains("error=$token "))
    }

    @Test
    fun errorTokenStillDropsUnsafeCharacters() {
        val log = PlaybackDiagnostics(
            status = "PLAYER_ERROR",
            error = "Bearer https://evil.com/?sig=SECRET Cookie=1"
        ).toShortLog()
        assertFalse(log, log.contains("://"))
        assertFalse(log, log.contains("sig="))
        assertFalse(log, log.contains("Cookie="))
        assertTrue(log, log.contains("error=Bearer"))
    }

    @Test
    fun sanitizeTokenDefaultStillCapsAt32ForOtherFields() {
        // error= 외 기존 호출부의 기본 동작(32자)은 그대로입니다.
        assertEquals(32, CapturedStreamRules.sanitizeToken("A".repeat(100)).length)
        assertEquals(32, CapturedStreamRules.sanitizeToken("A".repeat(100), 32).length)
    }

    @Test
    fun guideFallbackCauseKeepsLongErrorToken() {
        val token = "ERR_" + "Y".repeat(96) // 100자, contains no 4xx/5xx code
        val guide = PlaybackFailureGuide.explain(status = "OTHER", error = token)
        assertTrue(guide.cause.contains(token))
    }

    // ------------------------------------------------------------ 핵심 로그 압축

    private fun sampleEntries(): List<String> = buildList {
        add("21:20:24.100 [NET] cellular=OK")
        add("21:20:24.791 [EJS] warm_init hash=e03ac44d sts=20802001 src=watch pre=disk seeded=true ms=1256")
        add("21:20:25.000 [EJS_S] respLen=2 hash=e03ac44d sts=20802001")
        for (i in 0 until 30) {
            add("21:20:25.${100 + i} [ITUBE] c=MWEB http=200 sts=20802001 st=CIPHER_ONLY ms=446 d=na")
        }
        add("21:20:27.273 [LOAD] id=XsjtTAh-PQA")
        add("21:20:27.283 [SRV] warm_start id=XsjtTAh-PQA")
        add("21:20:27.884 [ITUBE_EARLY] c=WEB_CREATOR st=CIPHER_ONLY ms=588")
        add("21:20:28.092 [ITUBE_EARLY] c=WEB_CREATOR ok h=720 ms=796")
        add("21:20:28.094 [PHONE_OK] id=XsjtTAh-PQA diag=OK_720p_590ms client=WEB_CREATOR")
        add("21:20:28.095 [PHONE_FAST] id=XsjtTAh-PQA c=TVHTML5 h=360 itag=18 ok=1 ms=120")
        add("21:20:28.119 [APPLY] src=PHONE h=720 sendCookie=true proxy=false cookieMs=22 origin=https://www.youtube.com")
        add("21:20:28.134 [PREP] src=PHONE h=720 startAtMs=13000 proxy=false")
        add("21:20:28.500 [UPGRADE] 360->720 posMs=12345 ms=8400")
        add("21:20:28.694 [RNG_OPEN] track=audio pos=0 len=262144 dns=v6/dual dnsMs=238 ttfbMs=552 redir=0 code=206 host=cy:rr1")
        add("21:20:28.695 [RNG_OPEN] track=video pos=0 len=262144 dns=v6/dual dnsMs=239 ttfbMs=553 redir=0 code=206 host=cy:rr1")
        for (i in 0 until 60) {
            add("21:20:29.${100 + i} [RNG] 206 track=video pos=${i * 262144}-${i * 262144 + 262143}/120000000 len=262144 dns=v6/dual dnsMs=238 ttfbMs=552 redir=0 ct=video/mp4 host=cy:rr1")
        }
        add("21:20:30.100 [PROBE_1M] code=403 len=1048576 range=0-1048575 ct=text/plain redir=0 ms=120 host=cy:rr1")
        add("21:20:30.100 [PHONE_STABLE] track=video bytes>=2097152 pos=2097152")
        add("21:20:31.000 [RNG] HTTP_403 track=video pos=524288-786431 ct=text/plain host=cy:rr1")
        add("21:20:31.005 [RNG] backoff track=audio itag=140 pos=524288 len=524288 ms=287")
        add("21:20:31.010 [RNG] 403recover n=1 step=retry track=audio itag=140 pos=524288 len=524288 backoffMs=287 code=403 host=gv:rr1 ms=45 ok=0")
        add("21:20:31.020 [RNG_RESOLVE] track=audio itag=140 ok=1 ms=820 newHost=1 newSig=1 match=itag status=OK")
        add("21:20:31.060 [PHONE_RECOVER] track=audio itag=140 pos=524288 step=resolve ok=1 ms=1460 totalResolv=1 resolvMs=820")
        add("21:20:31.050 [ROUTE] phone_stable_release id=XsjtTAh-PQA reason=phone403 pos=2097152")
        add("21:20:31.100 [SRV] proxy_failed id=XsjtTAh-PQA code=403")
        add("21:20:31.200 [RETRY] phone_cookie_toggle noCookie=true")
        add("21:20:31.500 [EXO_ERR] src=PHONE code=ERROR_CODE_IO_BAD_HTTP_STATUS http=403 track=video noCookie=true ct=text/plain host=cy:rr1 itag=136 c=WEB_CREATOR ipFam=v6")
        for (i in 0 until 20) {
            add("21:20:32.${100 + i} [FRAME] id=XsjtTAh-PQA src=PHONE ms=12345")
        }
    }

    @Test
    fun coreLogKeepsAllCoreTagsWithin1500Chars() {
        val summary = PlaybackDiagnostics(
            id = "XsjtTAh-PQA", stage = "0", status = "PLAYER_ERROR",
            maxAvailHeight = 720, error = "ERROR_CODE_IO_BAD_HTTP_STATUS_403",
            phoneIT = "OK_720p_590ms", prefetch = "MISS", startupMs = 26712
        ).toShortLog()
        val entries = sampleEntries()
        val core = PlaybackDebugLog.buildCoreLog(summary, entries, appVersion = "1.44")

        assertTrue("length=${core.length}", core.length <= PlaybackDebugLog.CORE_LOG_MAX_CHARS)
        assertTrue(core, core.contains("error=ERROR_CODE_IO_BAD_HTTP_STATUS_403"))
        for (tag in PlaybackDebugLog.CORE_TAGS) {
            assertTrue("missing [$tag] in:\n$core", core.contains("[$tag]"))
        }
        assertTrue(core, core.contains("403"))
        assertTrue(core, core.contains("ERROR"))
        // 노이즈([NET]/[ITUBE]/[FRAME]/[EJS_S])는 빠지고, 줄 수가 원본보다 확 줄어야 합니다.
        assertFalse(core, core.contains("[NET]"))
        assertFalse(core, core.contains("[FRAME]"))
        assertFalse(core, core.contains("[ITUBE]"))
        assertFalse(core, core.contains("[EJS_S]"))
        val coreLineCount = core.lines().size
        assertTrue("coreLineCount=$coreLineCount", coreLineCount < entries.size / 2)
        // 시간순 정렬 유지
        val tsOrder = core.lines().mapNotNull { line ->
            Regex("""^(\d{2}:\d{2}:\d{2}) """).find(line)?.groupValues?.get(1)
        }
        assertEquals(tsOrder.sorted(), tsOrder)
        assertTrue(core, core.startsWith("=== 핵심 로그"))
    }

    @Test
    fun coreLogWithLongSummaryStillStaysWithinLimitAndKeepsTags() {
        val longSummary = "id=XsjtTAh-PQA status=PLAYER_ERROR error=" + "E".repeat(900) + " startupMs=12345"
        val core = PlaybackDebugLog.buildCoreLog(longSummary, sampleEntries(), appVersion = "1.44")
        assertTrue("length=${core.length}", core.length <= PlaybackDebugLog.CORE_LOG_MAX_CHARS)
        for (tag in PlaybackDebugLog.CORE_TAGS) {
            assertTrue("missing [$tag] in:\n$core", core.contains("[$tag]"))
        }
    }

    @Test
    fun coreLogWithoutCoreEventsSaysSo() {
        val entries = listOf(
            "21:20:24.100 [NET] cellular=OK",
            "21:20:24.200 [ITUBE] c=WEB http=200",
            "21:20:24.300 [FRAME] id=abc src=PHONE ms=100"
        )
        val core = PlaybackDebugLog.buildCoreLog("id=abc status=OK", entries, appVersion = "1.44")
        assertTrue(core.length <= PlaybackDebugLog.CORE_LOG_MAX_CHARS)
        assertTrue(core, core.contains("핵심 이벤트 없음"))
        assertTrue(core, core.contains("전체 3줄"))
    }

    @Test
    fun isCoreEventMatchesSpecifiedTagsAndKeywords() {
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [LOAD] id=abc"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [EJS] warm_init"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [ITUBE_EARLY] c=WEB_CREATOR"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PHONE_OK] id=abc"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PHONE_FAST] id=abc c=TVHTML5 h=360 ok=1"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [UPGRADE] 360->720 posMs=12345 ms=8400"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [APPLY] src=PHONE"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PREP] src=PHONE"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [RNG_OPEN] track=audio"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [RNG] 206 track=video"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PROBE_1M] code=206"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PHONE_STABLE] track=video"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [ROUTE] phone_stable_release"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [SRV] proxy_failed"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [RETRY] manual"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [RNG] HTTP_403 track=video"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [RNG_RESOLVE] track=audio itag=140 ok=1"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [PHONE_RECOVER] track=audio itag=140 step=resolve ok=1"))
        assertTrue(PlaybackDebugLog.isCoreEvent("21:20:28.694 [EXO_ERR] code=ERROR_CODE_IO_BAD_HTTP_STATUS"))
        assertFalse(PlaybackDebugLog.isCoreEvent("21:20:28.694 [NET] cellular=OK"))
        assertFalse(PlaybackDebugLog.isCoreEvent("21:20:28.694 [FRAME] id=abc ms=100"))
        assertFalse(PlaybackDebugLog.isCoreEvent("21:20:28.694 [ITUBE] c=MWEB http=200"))
        assertFalse(PlaybackDebugLog.isCoreEvent("21:20:28.694 [EJS_S] respLen=2"))
        // 숫자 안의 403(예: len=1403, pos=403000)은 403 이벤트가 아닙니다.
        assertFalse(PlaybackDebugLog.isCoreEvent("21:20:28.694 [ITUBE] 206 len=1403 pos=403000"))
    }

    // ------------------------------------------------------------ 전체 내보내기 무절단

    @Test
    fun fullDumpKeepsAllEntriesAndLongMessages() {
        for (i in 0 until 300) {
            PlaybackDebugLog.add("BIG", "seq=$i " + "x".repeat(480))
        }
        val dump = PlaybackDebugLog.dump("id=abc status=OK", "1.44")
        assertTrue(dump, dump.contains("=== 상세 로그 (300건) ==="))
        assertTrue(dump, dump.contains("seq=0 "))
        assertTrue(dump, dump.contains("seq=299 "))
        val last = dump.lines().last { it.contains("seq=299 ") }
        assertTrue("message was truncated: len=${last.length}", last.contains("x".repeat(480)))
        // 140건 링버퍼였던 v1.43이면 seq=0..160 이 사라져 있습니다.
        assertFalse(dump, dump.contains("…"))
    }

    @Test
    fun coreExportTextFromRingBufferStaysWithin1500() {
        for (line in sampleEntries()) {
            val m = Regex("""^\S+\s+\[([A-Za-z0-9_\-]+)]\s?(.*)$""").matchEntire(line)!!
            PlaybackDebugLog.add(m.groupValues[1], m.groupValues[2])
        }
        val summary = PlaybackDiagnostics(
            id = "XsjtTAh-PQA", status = "PLAYER_ERROR",
            error = "ERROR_CODE_IO_BAD_HTTP_STATUS_403"
        ).toShortLog()
        val core = PlaybackDebugLog.coreExportText(summary, "1.44")
        assertTrue("length=${core.length}", core.length <= PlaybackDebugLog.CORE_LOG_MAX_CHARS)
        for (tag in PlaybackDebugLog.CORE_TAGS) {
            assertTrue("missing [$tag]", core.contains("[$tag]"))
        }
    }

    @Test
    fun statsOfCountsLinesAndChars() {
        val text = "a\nbb\nccc"
        val st = PlaybackDebugLog.statsOf(text)
        assertEquals(3, st.lines)
        assertEquals(8, st.chars)
        assertEquals(PlaybackDebugLog.LogStats(0, 0), PlaybackDebugLog.statsOf(""))
    }

    // ------------------------------------------------------------ 파일명·videoId

    @Test
    fun exportFileNameMatchesRequiredPattern() {
        assertEquals(
            "test05-log-XsjtTAh-PQA-20261226-212028.txt",
            PlaybackDebugLog.exportFileName("XsjtTAh-PQA", "20261226-212028")
        )
    }

    @Test
    fun exportFileNameSanitizesBadInput() {
        // 영상 id는 허용 문자만 남기고(경로 구분자·점 제거), 형식이 어긋난 시각은 기본값으로 대체합니다.
        val bad = PlaybackDebugLog.exportFileName("../bad/id?x=1", "not a stamp")
        assertEquals("test05-log-badidx1-00000000-000000.txt", bad)
        assertFalse(bad.contains("/"))
        assertFalse(bad.contains(".."))
        assertEquals(
            "test05-log-unknown-00000000-000000.txt",
            PlaybackDebugLog.exportFileName("", "")
        )
        assertEquals(
            "test05-log-abc_123-X-20261226-010203.txt",
            PlaybackDebugLog.exportFileName("abc_123-X", "20261226-010203")
        )
    }

    @Test
    fun extractVideoIdFromSummary() {
        val summary = PlaybackDiagnostics(id = "XsjtTAh-PQA", status = "PLAYER_ERROR").toShortLog()
        assertEquals("XsjtTAh-PQA", PlaybackDebugLog.extractVideoId(summary))
        assertEquals("", PlaybackDebugLog.extractVideoId("no id token here"))
        assertEquals("", PlaybackDebugLog.extractVideoId("id=https://evil.com/x"))
    }
}
