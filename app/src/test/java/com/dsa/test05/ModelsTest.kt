package com.dsa.test05

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {

    @Test
    fun backupRoundTripPreservesNewFields() {
        val folder = TripFolder(
            id = "jeju", name = "제주도 2026", dateText = "2026.05",
            location = "제주", coverVideoId = "dQw4w9WgXcQ", createdAt = 1234L
        )
        val video = TravelVideo(
            id = "row1", folderId = "jeju", url = "https://youtu.be/dQw4w9WgXcQ",
            videoId = "dQw4w9WgXcQ", title = "제주 바다", memo = "노을",
            recordedDate = "2026.05.01", isPrivate = true, watched = true,
            lastPositionMs = 12345L, durationMs = 60000L, lastWatchedAt = 999L,
            createdAt = 5678L
        )
        val json = BackupPayload(listOf(folder), listOf(video)).toJsonString()
        val root = JSONObject(json)
        assertEquals(2, root.getInt("version"))

        val restored = BackupPayload.fromJsonString(json).normalized()
        assertEquals(1, restored.folders.size)
        assertEquals(1, restored.videos.size)
        val f = restored.folders.first()
        assertEquals("jeju", f.id)
        assertEquals("제주도 2026", f.name)
        assertEquals("2026.05", f.dateText)
        assertEquals("제주", f.location)
        val v = restored.videos.first()
        assertEquals("row1", v.id)
        assertEquals("jeju", v.folderId)
        assertEquals("dQw4w9WgXcQ", v.videoId)
        assertEquals("제주 바다", v.title)
        assertEquals("노을", v.memo)
        assertEquals("2026.05.01", v.recordedDate)
        assertTrue(v.isPrivate)
        assertTrue(v.watched)
        assertEquals(12345L, v.lastPositionMs)
        assertEquals(60000L, v.durationMs)
        assertEquals(999L, v.lastWatchedAt)
        assertEquals(5678L, v.createdAt)
    }

    @Test
    fun migratesLegacyOneZeroNinePayloadWithoutNewFields() {
        val legacy = """
            {
              "version": 1,
              "exportedAt": 1700000000000,
              "folders": [
                {"id":"f1","name":"LA 여행","dateRange":"2025.02","location":"LA","createdAt":1000}
              ],
              "videos": [
                {"id":"v1","folderId":"f1","url":"https://youtu.be/dQw4w9WgXcQ","videoId":"dQw4w9WgXcQ","title":"LA01","createdAt":2000}
              ]
            }
        """.trimIndent()
        val data = BackupPayload.fromJsonString(legacy).normalized()
        assertEquals(1, data.folders.size)
        assertEquals("2025.02", data.folders.first().dateText)
        val v = data.videos.first()
        assertFalse(v.watched)
        assertEquals(0L, v.lastPositionMs)
        assertEquals(0L, v.durationMs)
        assertEquals(0L, v.lastWatchedAt)
        assertFalse(v.isPrivate)
        assertEquals("LA01", v.title)
        assertEquals("", v.thumbnailUrl)
    }

    @Test
    fun backupRoundTripPreservesThumbnailUrlAndAllowsBlank() {
        val video = TravelVideo(
            id = "row1", folderId = "f1", url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            videoId = "dQw4w9WgXcQ", title = "비공개 LA01", isPrivate = true,
            thumbnailUrl = "https://i9.ytimg.com/vi_webp/dQw4w9WgXcQ/mqdefault_6s.webp?sqp=abc&rs=def",
            createdAt = 1000L
        )
        val json = BackupPayload(listOf(TripFolder(id = "f1", name = "LA")), listOf(video)).toJsonString()
        val restored = BackupPayload.fromJsonString(json).normalized().videos.first()
        assertEquals(
            "https://i9.ytimg.com/vi_webp/dQw4w9WgXcQ/mqdefault_6s.webp?sqp=abc&rs=def",
            restored.thumbnailUrl
        )

        val blank = video.copy(thumbnailUrl = "")
        val blankRestored = TravelVideo.fromJson(blank.toJson())
        assertEquals("", blankRestored.thumbnailUrl)
    }

    @Test
    fun normalizedSanitizesThumbnailUrl() {
        val raw = """
            {
              "folders": [{"id":"f1","name":"LA","createdAt":10}],
              "videos": [
                {"id":"v1","folderId":"f1","url":"https://youtu.be/dQw4w9WgXcQ","videoId":"dQw4w9WgXcQ","title":"프로토콜 상대 주소","thumbnailUrl":"//i9.ytimg.com/vi/dQw4w9WgXcQ/hq.jpg","createdAt":1},
                {"id":"v2","folderId":"f1","url":"https://youtu.be/aaaaaaaaaaa","videoId":"aaaaaaaaaaa","title":"잘못된 주소","thumbnailUrl":"javascript:alert(1)","createdAt":2},
                {"id":"v3","folderId":"f1","url":"https://youtu.be/bbbbbbbbbbb","videoId":"bbbbbbbbbbb","title":"빈 주소","createdAt":3},
                {"id":"v4","folderId":"f1","url":"https://youtu.be/ccccccccccc","videoId":"ccccccccccc","title":"다른 영상 주소","thumbnailUrl":"https://i9.ytimg.com/vi/dQw4w9WgXcQ/hq.jpg","createdAt":4}
              ]
            }
        """.trimIndent()
        val data = BackupPayload.fromJsonString(raw).normalized()
        assertEquals("https://i9.ytimg.com/vi/dQw4w9WgXcQ/hq.jpg", data.videos[0].thumbnailUrl)
        assertEquals("", data.videos[1].thumbnailUrl)
        assertEquals("", data.videos[2].thumbnailUrl)
        // videoId와 맞지 않는 썸네일 주소는 다른 영상의 것으로 남지 않게 비웁니다.
        assertEquals("", data.videos[3].thumbnailUrl)
    }

    @Test
    fun normalizedRepairsOrphansDuplicateIdsAndMissingFields() {
        val raw = """
            {
              "folders": [
                {"id":"f1","name":"제주","createdAt":10},
                {"id":"f1","name":"중복 ID 폴더","createdAt":20},
                {"id":"f3","name":"  ","createdAt":30}
              ],
              "videos": [
                {"id":"v1","folderId":"missing-folder","url":"https://youtu.be/dQw4w9WgXcQ","videoId":"","title":"","createdAt":1},
                {"id":"v1","folderId":"f1","url":"https://www.youtube.com/shorts/abcdefghijk","videoId":"bad","title":"둘째","lastPositionMs":99999,"durationMs":1000,"createdAt":2},
                {"id":"v3","folderId":"f1","url":"","videoId":"","title":"빈 행","createdAt":3},
                {"id":"v4","folderId":"f1","url":"","videoId":"ccccccccccc","title":"주소만 없음","createdAt":4}
              ]
            }
        """.trimIndent()
        val data = BackupPayload.fromJsonString(raw).normalized()

        // 폴더: 중복 id 보정, 빈 이름 보정
        assertEquals(3, data.folders.size)
        assertEquals(3, data.folders.map { it.id }.toSet().size)
        assertEquals("여행", data.folders[2].name)
        assertNotEquals("f1", data.folders[1].id)
        assertNotNull(data.folders.firstOrNull { it.id == "f1" })

        // 영상: 빈 행 제거(3개만 남음), 중복 row id 보정, url에서 videoId 추출, 빈 제목 보정, 주소 복구, 위치 clamp
        assertEquals(3, data.videos.size)
        assertEquals(3, data.videos.map { it.id }.toSet().size)

        val first = data.videos[0]
        assertEquals("f1", first.folderId) // 없는 폴더 → 첫 폴더로 복구
        assertEquals("dQw4w9WgXcQ", first.videoId) // url에서 추출
        assertEquals("여행 동영상 dQw4w9WgXcQ", first.title)

        val second = data.videos[1]
        assertEquals("abcdefghijk", second.videoId)
        assertEquals("1000", second.durationMs.toString())
        assertEquals(1000L, second.lastPositionMs) // duration 이하로 보정

        val third = data.videos[2]
        assertEquals("ccccccccccc", third.videoId)
        assertEquals("https://www.youtube.com/watch?v=ccccccccccc", third.url)
        assertEquals("주소만 없음", third.title)
    }

    @Test
    fun normalizedCreatesRecoveryFolderWhenFoldersAreEmptyButVideosExist() {
        val raw = """
            {
              "folders": [],
              "videos": [
                {"id":"v1","folderId":"","url":"https://youtu.be/dQw4w9WgXcQ","videoId":"dQw4w9WgXcQ","title":"복구 영상"}
              ]
            }
        """.trimIndent()
        val data = BackupPayload.fromJsonString(raw).normalized()
        assertEquals(1, data.folders.size)
        assertEquals("복구된 여행", data.folders.first().name)
        assertEquals(data.folders.first().id, data.videos.first().folderId)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidJsonStringIsRejected() {
        BackupPayload.fromJsonString("not-a-json")
    }

    @Test
    fun resumePointAndProgressCalculation() {
        val base = TravelVideo(folderId = "f", url = "", videoId = "dQw4w9WgXcQ", title = "t")
        assertFalse(base.hasResumePoint)
        val partial = base.copy(lastPositionMs = 30_000L, durationMs = 100_000L)
        assertTrue(partial.hasResumePoint)
        assertEquals(30, partial.progressPercent)
        val tooEarly = base.copy(lastPositionMs = 2_000L, durationMs = 100_000L)
        assertFalse(tooEarly.hasResumePoint)
        val almostDone = base.copy(lastPositionMs = 96_000L, durationMs = 100_000L)
        assertFalse(almostDone.hasResumePoint)
        val watched = partial.copy(watched = true)
        assertFalse(watched.hasResumePoint)
    }
}
