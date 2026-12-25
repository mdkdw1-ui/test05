package com.dsa.test05

import java.util.Locale

/**
 * v1.42: TV 중계 상태를 한눈에 보여 주는 배지·요약 문자열 규칙(순수 Kotlin, JVM 테스트 대상).
 * 서버·DLNA·핫스팟의 실제 값은 [TvStatusSnapshot] 으로 모아 넘깁니다.
 */
data class TvStatusSnapshot(
    val running: Boolean = false,
    val port: Int = TvHotspotConfig.DEFAULT_PORT,
    /** detectLanUrls() 결과(첫 항목이 대표 주소, 끝에 "/" 포함). */
    val lanUrls: List<String> = emptyList(),
    val dlnaRunning: Boolean = false,
    val dlnaError: String = "",
    val activeClients: Int = 0,
    val servedMb: Double = 0.0,
    val currentTitle: String = "",
    val lastError: String = "",
    val shareMode: Boolean = false,
    val preferProgressive: Boolean = true
) {
    val primaryUrl: String
        get() {
            val raw = lanUrls.firstOrNull().orEmpty().trim()
            if (raw.isBlank()) return ""
            return if (raw.endsWith("/")) raw else "$raw/"
        }
    val m3uUrl: String
        get() {
            val base = primaryUrl
            return if (base.isBlank()) "" else "${base}playlist.m3u"
        }
}

object TvStatusRules {

    const val LABEL_OFF = "TV 연결"
    const val LABEL_ON = "● TV 중계 ON"
    const val LABEL_ON_SHARE = "● TV 중계 ON(공유)"

    /** 헤더 TV 버튼/배지 문구. */
    fun badgeLabel(running: Boolean, shareMode: Boolean): String = when {
        !running -> LABEL_OFF
        shareMode -> LABEL_ON_SHARE
        else -> LABEL_ON
    }

    fun dlnaLabel(running: Boolean, error: String): String = when {
        running -> "켜짐"
        error.isNotBlank() -> "꺼짐 (${sanitize(error, 36)})"
        else -> "꺼짐"
    }

    fun formatMb(mb: Double): String = String.format(Locale.US, "%.1fMB", mb.coerceAtLeast(0.0))

    /** 헤더 한 줄 요약(실행 중일 때). */
    fun headerLine(s: TvStatusSnapshot): String {
        if (!s.running) return ""
        return buildString {
            append("📺 TV 중계 ON")
            val url = s.primaryUrl
            if (url.isNotBlank()) append(" · ").append(url.removePrefix("http://").trimEnd('/'))
            append(" · DLNA ").append(dlnaLabel(s.dlnaRunning, s.dlnaError))
            if (s.activeClients > 0) append(" · 클라이언트 ").append(s.activeClients)
            if (s.servedMb > 0.0) append(" · ").append(formatMb(s.servedMb))
        }
    }

    /** TV 다이얼로그 상태 박스용 줄 목록(기존 박스 내용을 규칙으로 정리). */
    fun dialogLines(s: TvStatusSnapshot, routeLabel: String): List<String> = buildList {
        add("서버: ${if (s.running) "실행 중 (0.0.0.0:${s.port})" else "꺼짐"}")
        if (routeLabel.isNotBlank()) add("경로: $routeLabel")
        add("모드: ${if (s.shareMode) "MyInternet 공유" else "자동 핫스팟"}")
        add("TV 주소: ${s.primaryUrl.ifBlank { "없음" }}")
        add("M3U 주소: ${s.m3uUrl.ifBlank { "없음" }}")
        add("DLNA/UPnP: ${dlnaLabel(s.dlnaRunning, s.dlnaError)}")
        add("연결: ${s.activeClients} · 전송: ${formatMb(s.servedMb)}")
        add("TV 재생 방식: ${if (s.preferProgressive) "단일 MP4 우선" else "고화질 분리(병합)"}")
        add("현재 영상: ${s.currentTitle.ifBlank { "없음" }}")
        if (s.lastError.isNotBlank()) add("최근 오류: ${sanitize(s.lastError, 60)}")
    }

    /** "상태 복사" 버튼용 여러 줄 텍스트. */
    fun copyText(s: TvStatusSnapshot, routeLabel: String): String = buildString {
        appendLine("[여행 동영상 TV 중계 상태]")
        dialogLines(s, routeLabel).forEach { appendLine(it) }
        headerLine(s).takeIf { it.isNotBlank() }?.let { appendLine(it) }
    }.trimEnd()

    /** 사용자가 손볼 수 있는 경고(없으면 빈 목록). */
    fun warnings(s: TvStatusSnapshot): List<String> = buildList {
        if (!s.running) return@buildList
        if (s.dlnaError.isNotBlank() && !s.dlnaRunning) add("DLNA 응답기가 꺼져 있습니다: ${sanitize(s.dlnaError, 40)}")
        if (s.lastError.isNotBlank()) add("최근 TV 오류: ${sanitize(s.lastError, 40)}")
    }

    private fun sanitize(raw: String, max: Int): String =
        raw.replace('\n', ' ').replace('\r', ' ').trim().take(max)
}
