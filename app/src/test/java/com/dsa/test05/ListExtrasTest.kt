package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListExtrasTest {

    private fun video(
        id: String,
        folderId: String = "f1",
        title: String = "영상 $id",
        watched: Boolean = false,
        lastPositionMs: Long = 60_000L,
        durationMs: Long = 600_000L,
        lastWatchedAt: Long = 0L,
        createdAt: Long = 1_000L,
        recordedDate: String = ""
    ) = TravelVideo(
        id = id,
        folderId = folderId,
        url = "https://www.youtube.com/watch?v=$id",
        videoId = id,
        title = title,
        watched = watched,
        lastPositionMs = lastPositionMs,
        durationMs = durationMs,
        lastWatchedAt = lastWatchedAt,
        createdAt = createdAt,
        recordedDate = recordedDate
    )

    // ---------------------------------------------------------------- 이어보기 카드

    @Test
    fun mostRecentResumePicksLatestWatchedInProgress() {
        val a = video("aaaaaaaaaaa", lastWatchedAt = 100L)
        val b = video("bbbbbbbbbbb", lastWatchedAt = 300L)
        val c = video("ccccccccccc", lastWatchedAt = 200L)
        assertEquals("bbbbbbbbbbb", ResumeRules.mostRecentResume(listOf(a, b, c))?.id)
    }

    @Test
    fun mostRecentResumeIgnoresWatchedTooShortTooLongAndInvalidDuration() {
        val watched = video("aaaaaaaaaaa", watched = true, lastWatchedAt = 900L)
        val tooShort = video("bbbbbbbbbbb", lastPositionMs = 4_999L, lastWatchedAt = 900L)
        val almostDone = video("ccccccccccc", lastPositionMs = 570_000L, durationMs = 600_000L, lastWatchedAt = 900L)
        val noDuration = video("ddddddddddd", durationMs = 0L, lastWatchedAt = 900L)
        val valid = video("eeeeeeeeeee", lastPositionMs = 100_000L, lastWatchedAt = 10L)
        assertEquals("eeeeeeeeeee", ResumeRules.mostRecentResume(listOf(watched, tooShort, almostDone, noDuration, valid))?.id)
    }

    @Test
    fun mostRecentResumeRespectsFolderFilter() {
        val f1 = video("aaaaaaaaaaa", folderId = "f1", lastWatchedAt = 500L)
        val f2 = video("bbbbbbbbbbb", folderId = "f2", lastWatchedAt = 100L)
        assertEquals("aaaaaaaaaaa", ResumeRules.mostRecentResume(listOf(f1, f2), "f1")?.id)
        assertEquals("bbbbbbbbbbb", ResumeRules.mostRecentResume(listOf(f1, f2), "f2")?.id)
        assertNull(ResumeRules.mostRecentResume(listOf(f1, f2), "f3"))
        assertEquals("aaaaaaaaaaa", ResumeRules.mostRecentResume(listOf(f1, f2), null)?.id)
    }

    @Test
    fun mostRecentResumeReturnsNullWhenNothingInProgress() {
        assertNull(ResumeRules.mostRecentResume(emptyList()))
        assertNull(ResumeRules.mostRecentResume(listOf(video("aaaaaaaaaaa", watched = true, lastWatchedAt = 999L))))
    }

    @Test
    fun countResumeCountsPerFolder() {
        val list = listOf(
            video("aaaaaaaaaaa", folderId = "f1", lastWatchedAt = 1L),
            video("bbbbbbbbbbb", folderId = "f1", lastWatchedAt = 1L),
            video("ccccccccccc", folderId = "f2", lastWatchedAt = 1L),
            video("ddddddddddd", folderId = "f1", watched = true, lastWatchedAt = 1L)
        )
        assertEquals(3, ResumeRules.countResume(list))
        assertEquals(2, ResumeRules.countResume(list, "f1"))
        assertEquals(1, ResumeRules.countResume(list, "f2"))
    }

    @Test
    fun formatClockHandlesMinutesAndHours() {
        assertEquals("00:00", ResumeRules.formatClock(0L))
        assertEquals("00:59", ResumeRules.formatClock(59_000L))
        assertEquals("01:00", ResumeRules.formatClock(60_000L))
        assertEquals("12:34", ResumeRules.formatClock(754_000L))
        assertEquals("1:02:03", ResumeRules.formatClock(3_723_000L))
        assertEquals("00:00", ResumeRules.formatClock(-5L))
    }

    @Test
    fun cardHeadlineAndDetailStrings() {
        val v = video("aaaaaaaaaaa", title = "옌타이 바다", lastPositionMs = 120_000L, durationMs = 600_000L)
        val head = ResumeRules.cardHeadline(v)
        assertTrue(head.startsWith("▶ 이어보기"))
        assertTrue(head.contains("02:00"))
        assertTrue(head.contains("20%"))
        assertEquals("옌타이 바다", ResumeRules.cardDetail(v, null))
        assertEquals("옌타이 바다 · 📁 옌타이 2026", ResumeRules.cardDetail(v, "옌타이 2026"))
        assertEquals("옌타이 바다", ResumeRules.cardDetail(v, "  "))
    }

    // ---------------------------------------------------------------- 목록 필터·정렬

    @Test
    fun resumeOnlyFilterKeepsOnlyInProgressVideos() {
        val inProgress = video("aaaaaaaaaaa", lastPositionMs = 100_000L)
        val fresh = video("bbbbbbbbbbb", lastPositionMs = 0L)
        val watched = video("ccccccccccc", watched = true, lastPositionMs = 100_000L)
        val out = VideoQuery.filterAndSort(
            videos = listOf(inProgress, fresh, watched),
            folders = emptyList(),
            sortMode = SortMode.DATE_DESC,
            resumeOnly = true
        )
        assertEquals(listOf("aaaaaaaaaaa"), out.map { it.id })
    }

    @Test
    fun resumeOnlyCombinesWithOtherFiltersAndSearch() {
        val a = video("aaaaaaaaaaa", title = "바다 산책", lastPositionMs = 100_000L)
        val b = video("bbbbbbbbbbb", title = "바다 야경", lastPositionMs = 0L)
        val out = VideoQuery.filterAndSort(
            videos = listOf(a, b),
            folders = emptyList(),
            sortMode = SortMode.TITLE_ASC,
            searchQuery = "바다",
            resumeOnly = true
        )
        assertEquals(listOf("aaaaaaaaaaa"), out.map { it.id })
    }

    @Test
    fun recentWatchedSortPutsLatestWatchedFirstAndUnwatchedLast() {
        val never = video("aaaaaaaaaaa", lastWatchedAt = 0L, createdAt = 9_000L)
        val old = video("bbbbbbbbbbb", lastWatchedAt = 100L)
        val recent = video("ccccccccccc", lastWatchedAt = 500L)
        val out = VideoQuery.sort(listOf(never, old, recent), SortMode.RECENT_WATCHED)
        assertEquals(listOf("ccccccccccc", "bbbbbbbbbbb", "aaaaaaaaaaa"), out.map { it.id })
    }

    @Test
    fun sortModeDefaultFallsBackSafelyByName() {
        // 새 정렬 모드가 추가돼도 기존 저장값(DATE_DESC 등)은 그대로 해석됩니다.
        assertEquals(SortMode.DATE_DESC, SortMode.valueOf("DATE_DESC"))
        assertEquals(SortMode.RECENT_WATCHED, SortMode.valueOf("RECENT_WATCHED"))
    }
}
