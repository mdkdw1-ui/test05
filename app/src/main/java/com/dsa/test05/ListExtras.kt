package com.dsa.test05

import java.util.Locale

/**
 * v1.42: 목록 편의 — "이어보기" 카드 후보 선택과 표시 문자열을 담는 순수 규칙.
 * Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 */
object ResumeRules {

    /** 현재 범위(폴더)에서 이어볼 만한 영상 중 가장 최근에 보던 것 하나. */
    fun mostRecentResume(videos: List<TravelVideo>, folderId: String? = null): TravelVideo? =
        videos.asSequence()
            .filter { it.hasResumePoint }
            .filter { folderId == null || it.folderId == folderId }
            .sortedWith(
                compareByDescending<TravelVideo> { it.lastWatchedAt }
                    .thenByDescending { it.lastPositionMs }
                    .thenByDescending { it.createdAt }
            )
            .firstOrNull()

    /** 범위 안의 이어보기 가능 개수. */
    fun countResume(videos: List<TravelVideo>, folderId: String? = null): Int =
        videos.count { it.hasResumePoint && (folderId == null || it.folderId == folderId) }

    /** "12:34" 또는 "1:02:03". */
    fun formatClock(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** 카드 제목 줄: "▶ 이어보기 · 12:34 지점 · 45%". */
    fun cardHeadline(video: TravelVideo): String {
        val percent = if (video.durationMs > 0L) video.progressPercent else 0
        return buildString {
            append("▶ 이어보기 · ").append(formatClock(video.lastPositionMs)).append(" 지점")
            if (percent > 0) append(" · ").append(percent).append("%")
        }
    }

    /** 카드 보조 줄: 영상 제목 · (전체 폴더 보기일 때만) 여행 폴더 이름. */
    fun cardDetail(video: TravelVideo, folderName: String? = null): String = buildString {
        append(video.title)
        if (!folderName.isNullOrBlank()) append(" · 📁 ").append(folderName)
    }
}

/**
 * v1.42: 캐시·저장공간 정리 화면에 쓰는 순수 규칙.
 */
data class CacheStats(
    val thumbDiskFiles: Int = 0,
    val thumbDiskBytes: Long = 0L,
    val memoryThumbEntries: Int = 0,
    val memoryThumbKb: Long = 0L,
    val prefetchEntries: Int = 0,
    val progressEntries: Int = 0,
    val debugLogEntries: Int = 0
)

object CacheCleanupRules {

    /** 사람이 읽는 용량: B / KB / MB / GB. */
    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        if (b < 1024L) return "${b} B"
        val kb = b / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    /** 목록에 없는(예전에 지운 영상) 재생 기록 videoId. */
    fun orphanProgressIds(progressIds: Collection<String>, knownVideoIds: Collection<String>): List<String> {
        val known = knownVideoIds.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        return progressIds.map { it.trim() }.filter { it.isNotEmpty() && it !in known }.distinct().sorted()
    }

    /** 다이얼로그 본문용 줄 목록. */
    fun summaryLines(stats: CacheStats): List<String> = listOf(
        "· 썸네일 캐시: 파일 ${stats.thumbDiskFiles}개 · ${formatBytes(stats.thumbDiskBytes)} (메모리 ${stats.memoryThumbEntries}개 · ${stats.memoryThumbKb}KB)",
        "· 스트림 메모리 캐시: ${stats.prefetchEntries}개",
        "· 이어보기 기록: ${stats.progressEntries}개",
        "· 진단 로그: ${stats.debugLogEntries}줄"
    )

    /** 한 줄 요약("썸네일 3개 · 120 KB · 스트림 1개"). */
    fun compactSummary(stats: CacheStats): String =
        "썸네일 ${stats.thumbDiskFiles}개 · ${formatBytes(stats.thumbDiskBytes)} · " +
            "스트림 ${stats.prefetchEntries}개 · 재생기록 ${stats.progressEntries}개"

    /** 삭제할 재생기록 개수(정리 버튼 라벨에 사용). */
    fun cleanupLabel(orphanCount: Int, thumbFiles: Int): String = when {
        orphanCount > 0 -> "목록에 없는 재생기록 ${orphanCount}개 지우기"
        else -> "썸네일 캐시 ${thumbFiles}개 비우기"
    }
}
