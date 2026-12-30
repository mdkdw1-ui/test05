package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.52: 선택 모드 일괄 동작(시청 완료/미시청, 링크 복사·공유, 숨기기) 규칙 + 배선 + 버전.
 */
class BulkActionRulesTest {

    private fun video(
        id: String,
        videoId: String = "dQw4w9WgXcQ",
        title: String = "영상 $id",
        watched: Boolean = false,
        lastPositionMs: Long = 0L,
        durationMs: Long = 0L,
        url: String = "https://www.youtube.com/watch?v=$videoId"
    ) = TravelVideo(
        id = id,
        folderId = "f1",
        url = url,
        videoId = videoId,
        title = title,
        watched = watched,
        lastPositionMs = lastPositionMs,
        durationMs = durationMs
    )

    // ---------------------------------------------------------------- 시청 완료/미시청

    @Test
    fun setWatchedMarksOnlySelectedUnwatchedVideos() {
        val list = listOf(
            video("a", watched = false, lastPositionMs = 30_000L, durationMs = 100_000L),
            video("b", watched = true),
            video("c", watched = false)
        )
        val result = BulkActionRules.setWatched(list, setOf("a", "b"), watched = true, nowMs = 1_000L)
        assertEquals(listOf(0 to list[0]), result.changed)
        val a = result.videos[0]
        assertTrue(a.watched)
        assertEquals(0L, a.lastPositionMs)
        assertEquals(0L, a.durationMs)
        assertEquals(1_000L, a.lastWatchedAt)
        // 이미 시청 완료인 b 와 선택하지 않은 c 는 그대로입니다.
        assertEquals(list[1], result.videos[1])
        assertEquals(list[2], result.videos[2])
    }

    @Test
    fun setWatchedFalseRevertsOnlySelectedWatchedVideos() {
        val list = listOf(
            video("a", watched = true, lastPositionMs = 50_000L, durationMs = 100_000L),
            video("b", watched = false),
            video("c", watched = true)
        )
        val result = BulkActionRules.setWatched(list, setOf("a", "b"), watched = false, nowMs = 2_000L)
        assertEquals(1, result.changed.size)
        assertEquals("a", result.changed[0].second.id)
        assertFalse(result.videos[0].watched)
        assertEquals(0L, result.videos[0].lastPositionMs)
        assertEquals(2_000L, result.videos[0].lastWatchedAt)
        assertEquals(list[1], result.videos[1])
        assertEquals(list[2], result.videos[2])
    }

    @Test
    fun setWatchedWithNoEffectiveChangeReportsEmptyChanged() {
        val list = listOf(video("a", watched = true), video("b", watched = false))
        assertTrue(BulkActionRules.setWatched(list, setOf("a"), watched = true, nowMs = 1L).changed.isEmpty())
        assertTrue(BulkActionRules.setWatched(list, setOf("b"), watched = false, nowMs = 1L).changed.isEmpty())
        assertTrue(BulkActionRules.setWatched(list, emptySet(), watched = true, nowMs = 1L).changed.isEmpty())
        // 바뀐 항목이 없으면 목록 자체도 그대로입니다.
        assertEquals(list, BulkActionRules.setWatched(list, setOf("a"), watched = true, nowMs = 1L).videos)
    }

    // ---------------------------------------------------------------- 숨기기

    @Test
    fun hideableIdsKeepsOnlySelectedVideosWithValidYouTubeId() {
        val list = listOf(
            video("a", videoId = "dQw4w9WgXcQ"),
            video("b", videoId = "not-valid"),
            video("c", videoId = "9bZkp7q19f0"),
            video("d", videoId = "aaaaaaaaaaa")
        )
        assertEquals(setOf("dQw4w9WgXcQ"), BulkActionRules.hideableIds(list, setOf("a", "b")))
        assertEquals(setOf("dQw4w9WgXcQ", "9bZkp7q19f0"), BulkActionRules.hideableIds(list, setOf("a", "b", "c")))
        assertTrue(BulkActionRules.hideableIds(list, setOf("b")).isEmpty())
    }

    // ---------------------------------------------------------------- 링크 복사·공유

    @Test
    fun linksOnlyPrintsOneCanonicalUrlPerSelectedVideo() {
        val list = listOf(
            video("a", videoId = "dQw4w9WgXcQ"),
            video("b", videoId = "9bZkp7q19f0"),
            video("c", videoId = "aaaaaaaaaaa")
        )
        val text = BulkActionRules.linksOnly(list, setOf("b", "a"))
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ\nhttps://www.youtube.com/watch?v=9bZkp7q19f0",
            text
        )
        // 잘못된 ID 는 저장된 URL 로 대체합니다.
        val fallback = listOf(video("x", videoId = "invalid", url = "https://youtu.be/abc"))
        assertEquals("https://youtu.be/abc", BulkActionRules.linksOnly(fallback, setOf("x")))
        assertEquals("", BulkActionRules.linksOnly(list, emptySet()))
    }

    @Test
    fun shareTextJoinsTitleAndUrlBlocks() {
        val list = listOf(
            video("a", videoId = "dQw4w9WgXcQ", title = "제주도 여행"),
            video("b", videoId = "9bZkp7q19f0", title = "  "),
            video("c", videoId = "aaaaaaaaaaa", title = "숨긴 영상")
        )
        val text = BulkActionRules.shareText(list, setOf("a", "b"))
        assertEquals(
            "제주도 여행\nhttps://www.youtube.com/watch?v=dQw4w9WgXcQ\n\n" +
                "https://www.youtube.com/watch?v=9bZkp7q19f0",
            text
        )
        assertFalse(text.contains("숨긴 영상"))
        assertEquals("", BulkActionRules.shareText(list, setOf("zzz")))
    }

    // ---------------------------------------------------------------- 배선 · 버전

    @Test
    fun versionIs152AndSelectionBarWiresMoreButton() {
        val gradle = source("build.gradle.kts")
        assertTrue("app/build.gradle.kts 를 찾지 못했습니다", gradle.isNotEmpty())
        assertTrue(gradle.contains("versionCode = 152"))
        assertTrue(gradle.contains("versionName = \"1.52\""))

        val layout = source("src/main/res/layout/activity_main.xml")
        assertTrue(layout.contains("android:id=\"@+id/btnBulkMore\""))

        val activity = source("src/main/java/com/dsa/test05/MainActivity.kt")
        for (token in listOf(
            "btnBulkMore = findViewById(R.id.btnBulkMore)",
            "btnBulkMore.setOnClickListener { promptBulkMore() }",
            "btnBulkMore.isEnabled = selectedIds.isNotEmpty()",
            "private fun promptBulkMore()",
            "private fun bulkSetWatched(ids: Set<String>, watched: Boolean)",
            "BulkActionRules.setWatched(videos, ids, watched, System.currentTimeMillis())",
            "private fun bulkCopyLinks(ids: Set<String>)",
            "BulkActionRules.shareText(videos, ids)",
            "private fun promptBulkHide(ids: Set<String>)",
            "deletedStore.hideAll(hideable)",
            "deletedStore.unhide(hideable)",
            "PlaybackStore.clear(this, old.videoId)"
        )) {
            assertTrue("MainActivity.kt 에 '$token' 배선이 필요합니다", activity.contains(token))
        }

        val rules = source("src/main/java/com/dsa/test05/DeletedVideoRules.kt")
        assertTrue(rules.contains("fun hideAll(videoIds: Collection<String>): Int"))
        assertTrue(rules.contains("fun unhide(videoIds: Collection<String>): Int"))
    }

    private fun source(relative: String): String {
        val dir = moduleDir() ?: return ""
        val file = File(dir, relative)
        return if (file.exists()) file.readText() else ""
    }

    private fun moduleDir(): File? {
        var current: File? = File(".").absoluteFile
        var guard = 0
        while (current != null && guard < 8) {
            if (File(current, "src/main/AndroidManifest.xml").exists()) return current
            val nested = File(current, "app/src/main/AndroidManifest.xml")
            if (nested.exists()) return File(current, "app")
            current = current.parentFile
            guard++
        }
        return null
    }
}
