package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeletedVideoRulesTest {

    private fun video(id: String, videoId: String, folderId: String = "f1") = TravelVideo(
        id = id,
        folderId = folderId,
        url = "https://www.youtube.com/watch?v=$videoId",
        videoId = videoId,
        title = "영상 $id"
    )

    // ---------------------------------------------------------------- 플레이어 응답 판정

    @Test
    fun playerStatusErrorWithDeletionReasonsIsDeleted() {
        val deletedReasons = listOf(
            "This video is no longer available because the YouTube account associated with this video has been terminated.",
            "This video has been deleted",
            "This video has been removed by the uploader",
            "Video unavailable",
            "This video is no longer available due to a copyright claim by someone",
            "The uploader has closed their YouTube account"
        )
        for (reason in deletedReasons) {
            assertTrue("deleted: $reason", DeletedVideoRules.isDeletedPlayerStatus("ERROR", reason))
        }
        // 소문자·공백 섞여도 동일
        assertTrue(DeletedVideoRules.isDeletedPlayerStatus(" error ", "  THIS VIDEO HAS BEEN REMOVED BY THE UPLOADER "))
    }

    @Test
    fun playerStatusOkIsNeverDeleted() {
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("OK", ""))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("OK", "This video is no longer available"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus(null, null))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("", ""))
    }

    @Test
    fun privateGeoLoginAndBotAreNotDeleted() {
        // 비공개·지역 제한·로그인/봇 확인은 삭제가 아니다(오판 방지).
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("UNPLAYABLE", "This video is private"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "This video is private"))
        assertFalse(
            DeletedVideoRules.isDeletedPlayerStatus(
                "UNPLAYABLE",
                "The uploader has not made this video available in your country"
            )
        )
        assertFalse(
            DeletedVideoRules.isDeletedPlayerStatus(
                "ERROR",
                "The uploader has not made this video available in your country"
            )
        )
        assertFalse(
            DeletedVideoRules.isDeletedPlayerStatus(
                "LOGIN_REQUIRED",
                "Sign in to confirm you're not a bot"
            )
        )
        assertFalse(
            DeletedVideoRules.isDeletedPlayerStatus(
                "ERROR",
                "Sign in to confirm you're not a bot"
            )
        )
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Age-restricted video"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Members-only content"))
    }

    @Test
    fun ambiguousOrEmptyErrorReasonIsNotDeleted() {
        // status ERROR 라도 사유가 비어 있거나 삭제 문구가 아니면 단정하지 않는다.
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", ""))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "   "))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Something went wrong"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Too many requests"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Network connection error"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "HTTP 403 Forbidden"))
        assertFalse(DeletedVideoRules.isDeletedPlayerStatus("ERROR", "Video unavailable. Please try again"))
    }

    // ---------------------------------------------------------------- 오류 문자열(yt-dlp 등) 판정

    @Test
    fun errorTextWithStrongDeletionMarkersIsDeleted() {
        val deletedTexts = listOf(
            "ERROR: [youtube] dQw4w9WgXcQ: Video unavailable. This video has been removed by the uploader",
            "ERROR: [youtube] dQw4w9WgXcQ: Video has been deleted",
            "ERROR: [youtube] dQw4w9WgXcQ: This video is no longer available",
            "ERROR: [youtube] dQw4w9WgXcQ: Video unavailable. This video has been removed",
            "ERROR: [youtube] x: account associated with this video has been terminated",
            "ERROR: [youtube] x: The uploader has closed their YouTube account",
            "VIDEO_DELETED",
            "video_removed",
            "Video deleted by owner"
        )
        for (text in deletedTexts) {
            assertTrue("deleted: $text", DeletedVideoRules.isDeletedErrorText(text))
        }
    }

    @Test
    fun networkCookiePrivateAndTemporaryErrorsAreNotDeleted() {
        val notDeleted = listOf(
            null,
            "",
            "   ",
            "HTTP 403 Forbidden",
            "ERROR: [youtube] x: Private video. Sign in if you've been granted access to this video",
            "ERROR: [youtube] x: Sign in to confirm you're not a bot. Use --cookies-from-browser",
            "ERROR: [youtube] x: The uploader has not made this video available in your country",
            "ERROR: [youtube] x: Video unavailable. Please try again",
            "yt-dlp timed out after 25s",
            "Read timed out",
            "Connection reset by peer",
            "Network is unreachable",
            "COOKIE_REQUIRED",
            "COOKIE_MISSING_AUTH",
            "YouTube requires sign-in/private-video cookies (server cookie file missing)",
            "HTTP Error 500: Internal Server Error",
            "DNS resolution failed"
        )
        for (text in notDeleted) {
            assertFalse("not deleted: $text", DeletedVideoRules.isDeletedErrorText(text))
        }
    }

    @Test
    fun errorTextWithDeletionMarkerAndPrivateWordingIsNotDeleted() {
        // 비공개 안내 문구가 함께 있으면 삭제로 보지 않는다(보수적).
        assertFalse(
            DeletedVideoRules.isDeletedErrorText(
                "Private video. Sign in if you've been granted access. This video is no longer available to guests."
            )
        )
    }

    // ---------------------------------------------------------------- HTTP 404 판정

    @Test
    fun youtube404IsDeletedButOther404IsNot() {
        assertTrue(
            DeletedVideoRules.isDeletedHttpStatus(404, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertTrue(
            DeletedVideoRules.isDeletedHttpStatus(404, "https://m.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertTrue(
            DeletedVideoRules.isDeletedHttpStatus(404, "https://www.youtube.com/youtubei/v1/player")
        )
        assertTrue(DeletedVideoRules.isDeletedHttpStatus(404, "https://youtu.be/dQw4w9WgXcQ"))
        // 우리 서버 API 404(엔드포인트 없음)·다른 사이트는 삭제가 아니다.
        assertFalse(
            DeletedVideoRules.isDeletedHttpStatus(
                404,
                "https://mymyplay.duckdns.org/private-resolve?video_id=dQw4w9WgXcQ"
            )
        )
        assertFalse(DeletedVideoRules.isDeletedHttpStatus(404, "https://example.com/watch?v=x"))
        assertFalse(DeletedVideoRules.isDeletedHttpStatus(404, null))
        assertFalse(DeletedVideoRules.isDeletedHttpStatus(404, "not a url"))
    }

    @Test
    fun non404YoutubeStatusIsNotDeleted() {
        // 403·5xx·타임아웃은 일시적 오류로 간주한다.
        assertFalse(
            DeletedVideoRules.isDeletedHttpStatus(403, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertFalse(
            DeletedVideoRules.isDeletedHttpStatus(500, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertFalse(
            DeletedVideoRules.isDeletedHttpStatus(429, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertFalse(
            DeletedVideoRules.isDeletedHttpStatus(200, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
    }

    // ---------------------------------------------------------------- 숨김 목록 직렬화·필터링

    @Test
    fun parseIdsValidatesAndDeduplicates() {
        val parsed = HiddenVideoRules.parseIds(
            " dQw4w9WgXcQ , 9bZkp7q19f0, bad, short, dQw4w9WgXcQ, 9bZkp7q19f0\nabc"
        )
        assertEquals(setOf("dQw4w9WgXcQ", "9bZkp7q19f0"), parsed)
        assertEquals(emptySet<String>(), HiddenVideoRules.parseIds(null))
        assertEquals(emptySet<String>(), HiddenVideoRules.parseIds("  "))
        assertEquals(emptySet<String>(), HiddenVideoRules.parseIds("bad id !@#"))
    }

    @Test
    fun serializeAndParseRoundTrip() {
        val ids = setOf("9bZkp7q19f0", "dQw4w9WgXcQ")
        val serialized = HiddenVideoRules.serializeIds(ids)
        assertEquals("9bZkp7q19f0,dQw4w9WgXcQ", serialized)
        assertEquals(ids, HiddenVideoRules.parseIds(serialized))
        assertEquals("", HiddenVideoRules.serializeIds(emptySet()))
        assertEquals("", HiddenVideoRules.serializeIds(listOf("bad", "x")))
    }

    @Test
    fun filterVisibleRemovesHiddenIdsAndKeepsOrder() {
        val videos = listOf(
            video("row1", "dQw4w9WgXcQ"),
            video("row2", "9bZkp7q19f0"),
            video("row3", "kJQP7kiw5Fk")
        )
        val hidden = setOf("9bZkp7q19f0")
        val visible = HiddenVideoRules.filterVisible(videos, hidden)
        assertEquals(listOf("row1", "row3"), visible.map { it.id })
        // 원본 리스트는 건드리지 않는다.
        assertEquals(3, videos.size)
        // 숨김이 없으면 그대로 반환
        assertEquals(videos, HiddenVideoRules.filterVisible(videos, emptySet()))
        // videoId 가 빈 항목은 숨김 목록과 무관하게 유지
        val blank = listOf(video("row4", ""))
        assertEquals(1, HiddenVideoRules.filterVisible(blank, setOf("dQw4w9WgXcQ")).size)
    }

    @Test
    fun hideAndRestorePersistedRawRoundTrip() {
        // SharedPreferences 문자열에 그대로 넣고 다시 읽는 영구 저장 왕복을 검증합니다.
        var raw: String? = null
        assertFalse(HiddenVideoRules.parseIds(raw).contains("dQw4w9WgXcQ"))
        raw = HiddenVideoRules.withId(raw, "dQw4w9WgXcQ")
        raw = HiddenVideoRules.withId(raw, "9bZkp7q19f0")
        raw = HiddenVideoRules.withId(raw, "dQw4w9WgXcQ") // 중복 추가 무해
        assertEquals("9bZkp7q19f0,dQw4w9WgXcQ", raw)
        // 재실행처럼 같은 문자열을 새로 읽어도 숨김 목록이 유지된다.
        assertEquals(setOf("9bZkp7q19f0", "dQw4w9WgXcQ"), HiddenVideoRules.parseIds(raw))
        raw = HiddenVideoRules.withoutId(raw, "9bZkp7q19f0")
        assertEquals(setOf("dQw4w9WgXcQ"), HiddenVideoRules.parseIds(raw))
        // 잘못된 ID 를 추가해도 기존 유효 ID 목록은 그대로다.
        assertEquals("dQw4w9WgXcQ", HiddenVideoRules.withId(raw, "bad"))
        assertEquals("", HiddenVideoRules.withId(null, "bad"))
    }

    @Test
    fun hiddenCountCountsOnlyHiddenVideosInList() {
        val videos = listOf(
            video("row1", "dQw4w9WgXcQ"),
            video("row2", "9bZkp7q19f0")
        )
        assertEquals(1, HiddenVideoRules.hiddenCount(videos, setOf("9bZkp7q19f0")))
        assertEquals(0, HiddenVideoRules.hiddenCount(videos, setOf("kJQP7kiw5Fk")))
        assertEquals(0, HiddenVideoRules.hiddenCount(videos, emptySet()))
        // 숨김 목록에 있지만 현재 영상 목록에 없는 ID 는 세지 않는다.
        assertEquals(1, HiddenVideoRules.hiddenCount(videos, setOf("dQw4w9WgXcQ", "kJQP7kiw5Fk")))
    }
}
