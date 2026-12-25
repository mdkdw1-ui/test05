package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvStatusRulesTest {

    private fun snap(
        running: Boolean = true,
        dlnaRunning: Boolean = true,
        dlnaError: String = "",
        lastError: String = "",
        lanUrls: List<String> = listOf("http://192.168.43.1:18080/"),
        active: Int = 0,
        servedMb: Double = 0.0,
        share: Boolean = false,
        title: String = ""
    ) = TvStatusSnapshot(
        running = running,
        port = 18080,
        lanUrls = lanUrls,
        dlnaRunning = dlnaRunning,
        dlnaError = dlnaError,
        activeClients = active,
        servedMb = servedMb,
        currentTitle = title,
        lastError = lastError,
        shareMode = share
    )

    @Test
    fun badgeLabelReflectsRunningAndShareMode() {
        assertEquals("TV 연결", TvStatusRules.badgeLabel(running = false, shareMode = false))
        assertEquals("TV 연결", TvStatusRules.badgeLabel(running = false, shareMode = true))
        assertEquals("● TV 중계 ON", TvStatusRules.badgeLabel(running = true, shareMode = false))
        assertEquals("● TV 중계 ON(공유)", TvStatusRules.badgeLabel(running = true, shareMode = true))
    }

    @Test
    fun primaryUrlAndM3uUrlNormalizeTrailingSlash() {
        val s1 = snap(lanUrls = listOf("http://192.168.43.1:18080/"))
        assertEquals("http://192.168.43.1:18080/", s1.primaryUrl)
        assertEquals("http://192.168.43.1:18080/playlist.m3u", s1.m3uUrl)
        val s2 = snap(lanUrls = listOf("http://10.0.0.5:18080"))
        assertEquals("http://10.0.0.5:18080/", s2.primaryUrl)
        assertEquals("http://10.0.0.5:18080/playlist.m3u", s2.m3uUrl)
        val s3 = snap(lanUrls = emptyList())
        assertEquals("", s3.primaryUrl)
        assertEquals("", s3.m3uUrl)
    }

    @Test
    fun dlnaLabelShowsErrorWhenOff() {
        assertEquals("켜짐", TvStatusRules.dlnaLabel(true, ""))
        assertEquals("켜짐", TvStatusRules.dlnaLabel(true, "old error"))
        assertEquals("꺼짐", TvStatusRules.dlnaLabel(false, ""))
        val withErr = TvStatusRules.dlnaLabel(false, "SSDP 시작 실패: BindException")
        assertTrue(withErr.startsWith("꺼짐 ("))
        assertTrue(withErr.contains("SSDP"))
    }

    @Test
    fun formatMbUsesOneDecimalAndClampsNegative() {
        assertEquals("0.0MB", TvStatusRules.formatMb(0.0))
        assertEquals("12.3MB", TvStatusRules.formatMb(12.34))
        assertEquals("0.0MB", TvStatusRules.formatMb(-5.0))
    }

    @Test
    fun headerLineHiddenWhenStoppedAndDetailedWhenRunning() {
        assertEquals("", TvStatusRules.headerLine(snap(running = false)))
        val line = TvStatusRules.headerLine(snap(active = 2, servedMb = 15.25))
        assertTrue(line.startsWith("📺 TV 중계 ON"))
        assertTrue(line.contains("192.168.43.1:18080"))
        assertTrue(line.contains("DLNA 켜짐"))
        assertTrue(line.contains("클라이언트 2"))
        assertTrue(line.contains("15.3MB"))
    }

    @Test
    fun headerLineOmitsZeroClientsAndZeroTransfer() {
        val line = TvStatusRules.headerLine(snap(active = 0, servedMb = 0.0, dlnaRunning = false))
        assertFalse(line.contains("클라이언트"))
        assertFalse(line.contains("0.0MB"))
        assertTrue(line.contains("DLNA 꺼짐"))
    }

    @Test
    fun dialogLinesListAllKeyFacts() {
        val lines = TvStatusRules.dialogLines(
            snap(active = 1, servedMb = 2.5, title = "옌타이 바다 산책", share = true),
            "Wi-Fi"
        )
        val text = lines.joinToString("\n")
        assertTrue(text.contains("실행 중 (0.0.0.0:18080)"))
        assertTrue(text.contains("경로: Wi-Fi"))
        assertTrue(text.contains("모드: MyInternet 공유"))
        assertTrue(text.contains("TV 주소: http://192.168.43.1:18080/"))
        assertTrue(text.contains("M3U 주소: http://192.168.43.1:18080/playlist.m3u"))
        assertTrue(text.contains("DLNA/UPnP: 켜짐"))
        assertTrue(text.contains("TV 재생 방식: 단일 MP4 우선"))
        assertTrue(text.contains("현재 영상: 옌타이 바다 산책"))
    }

    @Test
    fun dialogLinesShowStoppedStateAndErrors() {
        val lines = TvStatusRules.dialogLines(
            snap(running = false, lanUrls = emptyList(), dlnaRunning = false, lastError = "포트 바인딩 실패"),
            ""
        )
        val text = lines.joinToString("\n")
        assertTrue(text.contains("서버: 꺼짐"))
        assertTrue(text.contains("TV 주소: 없음"))
        assertTrue(text.contains("M3U 주소: 없음"))
        assertTrue(text.contains("최근 오류: 포트 바인딩 실패"))
        assertFalse(text.contains("경로:"))
    }

    @Test
    fun copyTextIncludesHeaderAndStatusLines() {
        val text = TvStatusRules.copyText(snap(active = 1, title = "영상 A"), "Wi-Fi")
        assertTrue(text.startsWith("[여행 동영상 TV 중계 상태]"))
        assertTrue(text.contains("M3U 주소:"))
        assertTrue(text.contains("📺 TV 중계 ON"))
        assertFalse(text.endsWith("\n"))
    }

    @Test
    fun warningsOnlyAppearWhileRunning() {
        assertTrue(TvStatusRules.warnings(snap(running = false, dlnaError = "err", lastError = "err2")).isEmpty())
        assertTrue(TvStatusRules.warnings(snap()).isEmpty())
        val w = TvStatusRules.warnings(snap(dlnaRunning = false, dlnaError = "SSDP 시작 실패", lastError = "해석 실패"))
        assertEquals(2, w.size)
        assertTrue(w[0].contains("DLNA"))
        assertTrue(w[1].contains("최근 TV 오류"))
        // DLNA 가 켜져 있으면 오래된 dlnaError 는 경고로 내지 않습니다.
        assertTrue(TvStatusRules.warnings(snap(dlnaRunning = true, dlnaError = "old")).isEmpty())
    }

    @Test
    fun sanitizesMultilineErrorsIntoSingleLine() {
        val w = TvStatusRules.warnings(snap(dlnaRunning = false, dlnaError = "첫 줄\n둘째 줄"))
        assertTrue(w.single().contains("첫 줄 둘째 줄"))
    }
}
