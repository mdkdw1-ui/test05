package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SortMode { DATE_DESC, DATE_ASC, TITLE_ASC }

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
            id = obj.optString("id", UUID.randomUUID().toString()),
            name = obj.optString("name", "여행"),
            dateText = obj.optString("dateText", obj.optString("dateRange", "")),
            location = obj.optString("location", ""),
            coverVideoId = obj.optString("coverVideoId", ""),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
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
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("folderId", folderId); put("url", url); put("videoId", videoId)
        put("title", title); put("memo", memo); put("recordedDate", recordedDate)
        put("isPrivate", isPrivate); put("createdAt", createdAt)
    }
    companion object {
        fun fromJson(obj: JSONObject): TravelVideo = TravelVideo(
            id = obj.optString("id", UUID.randomUUID().toString()),
            folderId = obj.optString("folderId", ""),
            url = obj.optString("url", ""),
            videoId = obj.optString("videoId", ""),
            title = obj.optString("title", ""),
            memo = obj.optString("memo", ""),
            recordedDate = obj.optString("recordedDate", ""),
            isPrivate = obj.optBoolean("isPrivate", false),
            createdAt = obj.optLong("createdAt", System.currentTimeMillis())
        )
    }
}

data class BackupPayload(val folders: List<TripFolder>, val videos: List<TravelVideo>) {
    fun toJsonString(): String = JSONObject().apply {
        put("version", 1)
        put("exportedAt", System.currentTimeMillis())
        put("folders", JSONArray().apply { folders.forEach { put(it.toJson()) } })
        put("videos", JSONArray().apply { videos.forEach { put(it.toJson()) } })
    }.toString(2)
    companion object {
        fun fromJsonString(raw: String): BackupPayload {
            val root = JSONObject(raw)
            val folderArr = root.optJSONArray("folders") ?: JSONArray()
            val videoArr = root.optJSONArray("videos") ?: JSONArray()
            val folders = buildList {
                for (i in 0 until folderArr.length()) folderArr.optJSONObject(i)?.let { add(TripFolder.fromJson(it)) }
            }
            val videos = buildList {
                for (i in 0 until videoArr.length()) videoArr.optJSONObject(i)?.let { add(TravelVideo.fromJson(it)) }
            }
            return BackupPayload(folders, videos)
        }
    }
}
