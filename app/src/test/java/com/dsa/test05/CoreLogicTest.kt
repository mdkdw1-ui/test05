package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeParserTest {

    @Test
    fun parsesAllCommonYouTubeLinkForms() {
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(
            "dQw4w9WgXcQ",
            YouTubeParser.extractVideoId("https://www.youtube.com/watch?feature=share&v=dQw4w9WgXcQ&t=42s")
        )
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("https://youtu.be/dQw4w9WgXcQ?si=abc123&t=10"))
        assertEquals("abcdefghijk", YouTubeParser.extractVideoId("https://www.youtube.com/shorts/abcdefghijk?feature=share"))
        assertEquals("abcdefghijk", YouTubeParser.extractVideoId("https://www.youtube.com/live/abcdefghijk?feature=share"))
        assertEquals("abcdefghijk", YouTubeParser.extractVideoId("https://www.youtube.com/embed/abcdefghijk"))
        assertEquals("abcdefghijk", YouTubeParser.extractVideoId("https://www.youtube.com/v/abcdefghijk"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun parsesSchemeLessAndBareIds() {
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("youtu.be/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId("  dQw4w9WgXcQ  "))
        assertEquals("https://youtu.be/dQw4w9WgXcQ", YouTubeParser.extractUrlFromSharedText("youtu.be/dQw4w9WgXcQ"))
    }

    @Test
    fun extractsFromMixedShareTextAndPicksYouTubeUrlOverOtherUrls() {
        val shared = "좋은 영상! https://youtu.be/dQw4w9WgXcQ ㅎㅎ"
        assertEquals("https://youtu.be/dQw4w9WgXcQ", YouTubeParser.extractUrlFromSharedText(shared))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId(shared))

        val twoUrls = "참고 https://example.com/a/b 그리고 https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", YouTubeParser.extractUrlFromSharedText(twoUrls))
        assertEquals("dQw4w9WgXcQ", YouTubeParser.extractVideoId(twoUrls))
    }

    @Test
    fun trimsTrailingPunctuation() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            YouTubeParser.extractUrlFromSharedText("(https://youtu.be/dQw4w9WgXcQ).")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            YouTubeParser.extractUrlFromSharedText("https://www.youtube.com/watch?v=dQw4w9WgXcQ\"")
        )
    }

    @Test
    fun rejectsInvalidOrNonVideoLinks() {
        assertEquals("", YouTubeParser.extractVideoId("https://example.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("", YouTubeParser.extractVideoId("https://youtu.be/abc"))
        assertEquals("", YouTubeParser.extractVideoId("https://www.youtube.com/playlist?list=PL1234567890abcdef"))
        assertEquals("", YouTubeParser.extractVideoId(""))
        assertEquals("", YouTubeParser.extractVideoId(null))
        assertEquals("", YouTubeParser.extractUrlFromSharedText(null))
        assertEquals("", YouTubeParser.extractUrlFromSharedText("   "))
    }

    @Test
    fun extractsPlaylistId() {
        assertEquals("PL1234567890abcdef", YouTubeParser.extractPlaylistId("https://www.youtube.com/playlist?list=PL1234567890abcdef"))
        val parsed = YouTubeParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL1234567890abcdef")
        assertEquals("dQw4w9WgXcQ", parsed.videoId)
        assertEquals("PL1234567890abcdef", parsed.playlistId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", parsed.url)
    }

    @Test
    fun parseReturnsCanonicalUrlAndEmptyForGarbage() {
        val parsed = YouTubeParser.parse("공유 https://youtu.be/dQw4w9WgXcQ?si=xyz")
        assertEquals("dQw4w9WgXcQ", parsed.videoId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", parsed.url)

        val empty = YouTubeParser.parse("유튜브 아님")
        assertEquals("", empty.videoId)
        assertEquals("", empty.playlistId)
    }

    @Test
    fun watchUrlUsesCanonicalWhenPossibleAndFallbackOtherwise() {
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", YouTubeParser.watchUrl("dQw4w9WgXcQ", "https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("https://example.com/v", YouTubeParser.watchUrl("", "https://example.com/v"))
        assertEquals("", YouTubeParser.watchUrl("bad", ""))
    }
}

class VideoRulesTest {

    private fun video(
        id: String,
        videoId: String,
        folderId: String = "f1",
        title: String = "제목 $id",
        memo: String = "",
        recordedDate: String = "",
        isPrivate: Boolean = false,
        watched: Boolean = false,
        createdAt: Long = 1000L,
        lastPositionMs: Long = 0L,
        durationMs: Long = 0L
    ) = TravelVideo(
        id = id, folderId = folderId, url = "https://www.youtube.com/watch?v=$videoId",
        videoId = videoId, title = title, memo = memo, recordedDate = recordedDate,
        isPrivate = isPrivate, watched = watched, lastPositionMs = lastPositionMs,
        durationMs = durationMs, createdAt = createdAt
    )

    @Test
    fun duplicateDetectionIsGlobalAndCanExcludeSelf() {
        val videos = listOf(video("row1", "dQw4w9WgXcQ", folderId = "f1"))
        assertEquals("row1", VideoRules.findDuplicate(videos, "dQw4w9WgXcQ")?.id)
        assertNull(VideoRules.findDuplicate(videos, "dQw4w9WgXcQ", excludeRowId = "row1"))
        assertNull(VideoRules.findDuplicate(videos, "abcdefghijk"))
        assertNull(VideoRules.findDuplicate(videos, "bad"))
    }

    @Test
    fun normalizeVideoIdFallsBackToUrl() {
        assertEquals("dQw4w9WgXcQ", VideoRules.normalizeVideoId("", "https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", VideoRules.normalizeVideoId("broken", "https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", VideoRules.normalizeVideoId("dQw4w9WgXcQ", ""))
        assertEquals("", VideoRules.normalizeVideoId("x", "https://example.com"))
    }
}

class VideoQueryTest {

    private val folders = listOf(
        TripFolder(id = "jeju", name = "제주도 2026"),
        TripFolder(id = "la", name = "LA 여행")
    )

    private val videos = listOf(
        TravelVideo(
            id = "1", folderId = "jeju", url = "https://www.youtube.com/watch?v=aaaaaaaaaaa",
            videoId = "aaaaaaaaaaa", title = "제주 바다 LA01", memo = "노을", recordedDate = "2026.05.02",
            isPrivate = true, watched = false, createdAt = 300L
        ),
        TravelVideo(
            id = "2", folderId = "jeju", url = "https://www.youtube.com/watch?v=bbbbbbbbbbb",
            videoId = "bbbbbbbbbbb", title = "제주 카페 LA02", memo = "커피", recordedDate = "2026.05.01",
            isPrivate = false, watched = true, createdAt = 100L
        ),
        TravelVideo(
            id = "3", folderId = "la", url = "https://www.youtube.com/watch?v=ccccccccccc",
            videoId = "ccccccccccc", title = "LA 공항", memo = "도착", recordedDate = "2026.01.10",
            isPrivate = false, watched = false, createdAt = 200L
        ),
        TravelVideo(
            id = "4", folderId = "jeju", url = "https://www.youtube.com/watch?v=ddddddddddd",
            videoId = "ddddddddddd", title = "제주 마지막", memo = "", recordedDate = "",
            isPrivate = false, watched = false, createdAt = 200L
        )
    )

    @Test
    fun filtersByFolderAndAllFolders() {
        val jeju = VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, folderId = "jeju")
        assertEquals(listOf("1", "4", "2"), jeju.map { it.id })

        val all = VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, folderId = null)
        assertEquals(4, all.size)
        // createdAt 이 같으면(3, 4) 제목 가나다순으로 정렬됩니다.
        assertEquals(listOf("1", "3", "4", "2"), all.map { it.id })
    }

    @Test
    fun filtersByPrivateAndUnwatched() {
        val privateOnly = VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, privateOnly = true, folderId = "jeju")
        assertEquals(listOf("1"), privateOnly.map { it.id })

        val unwatched = VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, unwatchedOnly = true, folderId = "jeju")
        assertEquals(listOf("1", "4"), unwatched.map { it.id })

        val both = VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, privateOnly = true, unwatchedOnly = true)
        assertEquals(listOf("1"), both.map { it.id })
    }

    @Test
    fun searchesByTokensAcrossFieldsAndFolderName() {
        assertEquals(listOf("1"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "노을").map { it.id })
        // 폴더 이름(제주도 2026)도 검색 대상이라 제주 폴더의 모든 영상이 검색됩니다.
        assertEquals(listOf("1", "4", "2"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "제주", folderId = "jeju").map { it.id })
        assertEquals(listOf("2"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "제주 커피").map { it.id })
        assertEquals(listOf("3"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "la 여행").map { it.id })
        assertEquals(listOf("4"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "ddddddddddd").map { it.id })
        assertTrue(VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC, searchQuery = "없는단어").isEmpty())
    }

    @Test
    fun sortsByCreatedDateTitleAndRecordedDate() {
        assertEquals(listOf("1", "3", "4", "2"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_DESC).map { it.id })
        assertEquals(listOf("2", "3", "4", "1"), VideoQuery.filterAndSort(videos, folders, SortMode.DATE_ASC).map { it.id })

        val byTitle = VideoQuery.filterAndSort(videos, folders, SortMode.TITLE_ASC).map { it.title }
        assertEquals(byTitle.sortedBy { it.lowercase() }, byTitle)

        val recordedDesc = VideoQuery.filterAndSort(videos, folders, SortMode.RECORDED_DESC).map { it.id }
        assertEquals(listOf("1", "2", "3", "4"), recordedDesc)

        val recordedAsc = VideoQuery.filterAndSort(videos, folders, SortMode.RECORDED_ASC).map { it.id }
        assertEquals(listOf("3", "2", "1", "4"), recordedAsc)
    }

    @Test
    fun recordedDateSortUsesDigitsOnlySoDotsAndDashesMatch() {
        val withDashes = listOf(
            TravelVideo(folderId = "f", url = "", videoId = "aaaaaaaaaaa", title = "A", recordedDate = "2026-05-02", createdAt = 1),
            TravelVideo(folderId = "f", url = "", videoId = "bbbbbbbbbbb", title = "B", recordedDate = "2026.5.10", createdAt = 2)
        )
        assertEquals(listOf("B", "A"), VideoQuery.sort(withDashes, SortMode.RECORDED_DESC).map { it.title })
    }
}

class ViewModeTest {

    @Test
    fun parsesStoredNameAndFallsBackToDefault() {
        assertEquals(ViewMode.LARGE, ViewMode.fromStoredName(null))
        assertEquals(ViewMode.LARGE, ViewMode.fromStoredName(""))
        assertEquals(ViewMode.LARGE, ViewMode.fromStoredName("   "))
        assertEquals(ViewMode.SMALL, ViewMode.fromStoredName("SMALL"))
        assertEquals(ViewMode.LIST, ViewMode.fromStoredName("list"))
        assertEquals(ViewMode.SMALL, ViewMode.fromStoredName("  small  "))
        assertEquals(ViewMode.LARGE, ViewMode.fromStoredName("unknown"))
        assertEquals(ViewMode.LARGE, ViewMode.DEFAULT)
    }

    @Test
    fun storedNameRoundTripsForEveryMode() {
        for (mode in ViewMode.values()) {
            assertEquals(mode, ViewMode.fromStoredName(mode.storedName()))
        }
        assertEquals("LARGE", ViewMode.LARGE.storedName())
        assertEquals("SMALL", ViewMode.SMALL.storedName())
        assertEquals("LIST", ViewMode.LIST.storedName())
    }

    @Test
    fun thumbnailUsageAndLabelsMatchModes() {
        assertTrue(ViewMode.LARGE.usesThumbnail)
        assertTrue(ViewMode.SMALL.usesThumbnail)
        assertFalse(ViewMode.LIST.usesThumbnail)
        assertEquals("크게", ViewMode.LARGE.label)
        assertEquals("작게", ViewMode.SMALL.label)
        assertEquals("명단만", ViewMode.LIST.label)
        assertEquals(3, ViewMode.values().size)
    }
}

class ThumbnailRulesTest {

    private val id = "dQw4w9WgXcQ"

    @Test
    fun candidateOrderIsCustomThenHqMqDefault() {
        val custom = "https://i9.ytimg.com/vi_webp/$id/mqdefault_6s.webp?sqp=abc&rs=def"
        val list = ThumbnailRules.candidateUrls(id, custom)
        assertEquals(4, list.size)
        assertEquals(custom, list[0].url)
        assertEquals(ThumbnailCandidateKind.CUSTOM, list[0].kind)
        assertEquals("https://i.ytimg.com/vi/$id/hqdefault.jpg", list[1].url)
        assertEquals(ThumbnailCandidateKind.HQ, list[1].kind)
        assertEquals("https://i.ytimg.com/vi/$id/mqdefault.jpg", list[2].url)
        assertEquals(ThumbnailCandidateKind.MQ, list[2].kind)
        assertEquals("https://i.ytimg.com/vi/$id/default.jpg", list[3].url)
        assertEquals(ThumbnailCandidateKind.DEFAULT, list[3].kind)
    }

    @Test
    fun candidateUrlsWithoutCustomOrWithInvalidVideoId() {
        assertEquals(
            listOf(ThumbnailCandidateKind.HQ, ThumbnailCandidateKind.MQ, ThumbnailCandidateKind.DEFAULT),
            ThumbnailRules.candidateUrls(id, null).map { it.kind }
        )
        assertEquals(
            listOf(ThumbnailCandidateKind.HQ, ThumbnailCandidateKind.MQ, ThumbnailCandidateKind.DEFAULT),
            ThumbnailRules.candidateUrls(id, "javascript:alert(1)").map { it.kind }
        )
        assertTrue(ThumbnailRules.candidateUrls("bad", "https://example.com/a.jpg").isEmpty())
        assertTrue(ThumbnailRules.candidateUrls("", null).isEmpty())
    }

    @Test
    fun normalizesProtocolRelativeUrlAndRejectsNonHttp() {
        assertEquals(
            "https://i9.ytimg.com/vi/$id/hq.jpg",
            ThumbnailRules.normalizeCustomUrl("  //i9.ytimg.com/vi/$id/hq.jpg  ")
        )
        assertEquals("http://example.com/a.jpg", ThumbnailRules.normalizeCustomUrl("http://example.com/a.jpg"))
        assertNull(ThumbnailRules.normalizeCustomUrl(null))
        assertNull(ThumbnailRules.normalizeCustomUrl(""))
        assertNull(ThumbnailRules.normalizeCustomUrl("file:///sdcard/a.jpg"))
        assertNull(ThumbnailRules.normalizeCustomUrl("not a url"))
    }

    @Test
    fun rejectsYouTube404PlaceholderImage() {
        // 비공개/삭제 영상에 i.ytimg.com이 돌려주는 120x90, 약 1,097바이트 자리표시 이미지
        assertFalse(ThumbnailRules.isUsable(120, 90, 1097L))
        assertFalse(ThumbnailRules.isUsable(120, 90, 1499L))
        assertFalse(ThumbnailRules.isUsable(120, 90, 0L))
        // 실제 썸네일
        assertTrue(ThumbnailRules.isUsable(480, 360, 21011L))
        assertTrue(ThumbnailRules.isUsable(120, 90, 2888L))
        assertTrue(ThumbnailRules.isUsable(320, 180, 5000L))
        assertFalse(ThumbnailRules.isUsable(0, 0, 5000L))
        assertFalse(ThumbnailRules.isUsable(100, 80, 5000L))
    }

    @Test
    fun cacheDecisionUsesMinimumValidBytes() {
        assertFalse(ThumbnailRules.isUsableCacheFile(false, 5000L))
        assertFalse(ThumbnailRules.isUsableCacheFile(true, 1097L))
        assertFalse(ThumbnailRules.isUsableCacheFile(true, 0L))
        assertTrue(ThumbnailRules.isUsableCacheFile(true, 1200L))
        assertTrue(ThumbnailRules.isUsableCacheFile(true, 21011L))
    }

    @Test
    fun cacheFileNameOnlyForValidVideoId() {
        assertEquals("$id.jpg", ThumbnailRules.cacheFileName(id))
        assertEquals("", ThumbnailRules.cacheFileName("bad"))
        assertEquals("", ThumbnailRules.cacheFileName(""))
    }
}

class VersionUtilsTest {

    @Test
    fun comparesVersionNumbersNumerically() {
        assertTrue(VersionUtils.compareVersions("1.10", "1.09") > 0)
        assertTrue(VersionUtils.compareVersions("1.09", "1.10") < 0)
        assertEquals(0, VersionUtils.compareVersions("1.10", "1.10"))
        assertEquals(0, VersionUtils.compareVersions("v1.10", "1.10"))
        assertTrue(VersionUtils.compareVersions("1.10.0", "1.10") == 0)
        assertTrue(VersionUtils.compareVersions("1.10.1", "1.10") > 0)
        assertTrue(VersionUtils.compareVersions("2.0", "10.0") < 0)
        assertTrue(VersionUtils.compareVersions("1.10", "bad") > 0)
    }
}
