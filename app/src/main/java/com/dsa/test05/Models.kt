package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class SortMode { DATE_DESC, DATE_ASC, TITLE_ASC, RECORDED_DESC, RECORDED_ASC, RECENT_WATCHED }

/** 영상 목록 보기 모드: 큰 카드 / 작은 가로 카드 / 명단만. */
enum class ViewMode(val usesThumbnail: Boolean, val label: String) {
    LARGE(usesThumbnail = true, label = "크게"),
    SMALL(usesThumbnail = true, label = "작게"),
    LIST(usesThumbnail = false, label = "명단만");

    fun storedName(): String = name

    companion object {
        const val PREF_KEY = "view_mode"
        val DEFAULT = LARGE

        fun fromStoredName(raw: String?): ViewMode {
            val key = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return values().firstOrNull { it.name == key } ?: DEFAULT
        }
    }
}

data class TripFolder(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val dateText: String = "",
    val location: String = "",
    val coverVideoId: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("dateText", dateText)
        put("location", location); put("coverVideoId", coverVideoId); put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): TripFolder = TripFolder(
            id = obj.optString("id", "").trim().ifBlank { UUID.randomUUID().toString() },
            name = obj.optString("name", "").trim().ifBlank { "여행" },
            dateText = obj.optString("dateText", "").ifBlank { obj.optString("dateRange", "") }.trim(),
            location = obj.optString("location", "").trim(),
            coverVideoId = obj.optString("coverVideoId", "").trim(),
            createdAt = obj.optLong("createdAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis()
        )
    }
}

data class TravelVideo(
    val id: String = UUID.randomUUID().toString(),
    val folderId: String,
    val url: String,
    val videoId: String,
    val title: String,
    val memo: String = "",
    val recordedDate: String = "",
    val isPrivate: Boolean = false,
    val watched: Boolean = false,
    val lastPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastWatchedAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    /** YouTube Studio 등에서 수집한 썸네일 URL(서명 쿼리 포함 가능, 없으면 빈 값). */
    val thumbnailUrl: String = ""
) {
    /** 이어보기 가능한 중간 지점인지 (시청 완료 전, 5초 이상, 95% 미만). */
    val hasResumePoint: Boolean
        get() = !watched && durationMs > 0L && lastPositionMs >= 5_000L &&
            lastPositionMs < (durationMs * 0.95).toLong()

    val progressPercent: Int
        get() = if (durationMs > 0L) {
            ((lastPositionMs.toDouble() / durationMs.toDouble()) * 100.0)
                .toInt().coerceIn(0, 100)
        } else 0

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("folderId", folderId); put("url", url); put("videoId", videoId)
        put("title", title); put("memo", memo); put("recordedDate", recordedDate)
        put("isPrivate", isPrivate); put("watched", watched)
        put("lastPositionMs", lastPositionMs); put("durationMs", durationMs)
        put("lastWatchedAt", lastWatchedAt); put("createdAt", createdAt)
        if (thumbnailUrl.isNotBlank()) put("thumbnailUrl", thumbnailUrl)
    }

    companion object {
        fun fromJson(obj: JSONObject): TravelVideo = TravelVideo(
            id = obj.optString("id", "").trim().ifBlank { UUID.randomUUID().toString() },
            folderId = obj.optString("folderId", "").trim(),
            url = obj.optString("url", "").trim(),
            videoId = obj.optString("videoId", "").trim(),
            title = obj.optString("title", "").trim(),
            memo = obj.optString("memo", "").trim(),
            recordedDate = obj.optString("recordedDate", "").trim(),
            isPrivate = obj.optBoolean("isPrivate", false),
            watched = obj.optBoolean("watched", false),
            lastPositionMs = obj.optLong("lastPositionMs", 0L).coerceAtLeast(0L),
            durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L),
            lastWatchedAt = obj.optLong("lastWatchedAt", 0L).coerceAtLeast(0L),
            createdAt = obj.optLong("createdAt", 0L).takeIf { it > 0L } ?: System.currentTimeMillis(),
            thumbnailUrl = obj.optString("thumbnailUrl", "").trim()
        )
    }
}

data class BackupPayload(val folders: List<TripFolder>, val videos: List<TravelVideo>) {
    fun toJsonString(): String = JSONObject().apply {
        put("version", 2)
        put("exportedAt", System.currentTimeMillis())
        put("folders", JSONArray().apply { folders.forEach { put(it.toJson()) } })
        put("videos", JSONArray().apply { videos.forEach { put(it.toJson()) } })
    }.toString(2)

    /**
     * 저장·복원 데이터를 안전하게 정리합니다.
     * - 빈/중복 폴더 id 보정, 빈 이름 보정
     * - 존재하지 않는 폴더를 가리키는 영상은 첫 폴더로 복구(폴더가 없으면 복구 폴더 생성)
     * - 빈/중복 영상 행 id 보정, url에서 videoId 추출, 빈 제목 보정
     * - 재생 불가능한 빈 행(주소·ID 모두 없음) 제거
     */
    fun normalized(): BackupPayload {
        val fixedFolders = mutableListOf<TripFolder>()
        val folderIds = mutableSetOf<String>()
        for (folder in folders) {
            var f = folder
            if (f.id.isBlank() || folderIds.contains(f.id)) f = f.copy(id = UUID.randomUUID().toString())
            if (f.name.isBlank()) f = f.copy(name = "여행")
            folderIds.add(f.id)
            fixedFolders.add(f)
        }

        val validVideos = videos.filter { it.url.isNotBlank() || it.videoId.isNotBlank() }
        if (validVideos.isNotEmpty() && fixedFolders.isEmpty()) {
            val recovered = TripFolder(name = "복구된 여행")
            fixedFolders.add(recovered)
            folderIds.add(recovered.id)
        }
        val defaultFolderId = fixedFolders.firstOrNull()?.id

        val fixedVideos = mutableListOf<TravelVideo>()
        val rowIds = mutableSetOf<String>()
        for (video in validVideos) {
            var v = video
            if (v.id.isBlank() || rowIds.contains(v.id)) v = v.copy(id = UUID.randomUUID().toString())
            rowIds.add(v.id)
            val vid = VideoRules.normalizeVideoId(v.videoId, v.url)
            if (vid != v.videoId) v = v.copy(videoId = vid)
            if (v.url.isBlank() && vid.isNotBlank()) v = v.copy(url = YouTubeParser.canonicalWatchUrl(vid))
            if (v.title.isBlank()) {
                v = v.copy(title = if (vid.isNotBlank()) "여행 동영상 $vid" else "여행 동영상")
            }
            if (defaultFolderId != null && !folderIds.contains(v.folderId)) {
                v = v.copy(folderId = defaultFolderId)
            }
            val fixedThumb = ThumbnailRules.normalizeCustomUrl(v.thumbnailUrl).orEmpty()
            val cleanThumb = if (fixedThumb.isNotBlank() && vid.isNotBlank() && !fixedThumb.contains(vid)) {
                ""
            } else {
                fixedThumb
            }
            if (cleanThumb != v.thumbnailUrl) v = v.copy(thumbnailUrl = cleanThumb)
            if (v.durationMs <= 0L) {
                v = v.copy(lastPositionMs = 0L)
            } else {
                v = v.copy(lastPositionMs = v.lastPositionMs.coerceIn(0L, v.durationMs))
            }
            fixedVideos.add(v)
        }
        return BackupPayload(fixedFolders, fixedVideos)
    }

    companion object {
        fun fromJsonString(raw: String): BackupPayload {
            val trimmed = raw.trim()
            require(trimmed.startsWith("{")) { "백업 JSON 형식이 아닙니다" }
            val root = JSONObject(trimmed)
            val folderArr = root.optJSONArray("folders") ?: JSONArray()
            val videoArr = root.optJSONArray("videos") ?: JSONArray()
            val folders = buildList {
                for (i in 0 until folderArr.length()) {
                    folderArr.optJSONObject(i)?.let { add(TripFolder.fromJson(it)) }
                }
            }
            val videos = buildList {
                for (i in 0 until videoArr.length()) {
                    videoArr.optJSONObject(i)?.let { add(TravelVideo.fromJson(it)) }
                }
            }
            return BackupPayload(folders, videos)
        }
    }
}
