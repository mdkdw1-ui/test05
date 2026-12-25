package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

data class PlaybackProgress(
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long
)

/**
 * 영상별 마지막 재생 위치를 저장합니다. 웹 재생 화면이 기록하고 메인 화면이 읽어
 * 이어보기·시청 완료를 표시합니다.
 */
object PlaybackStore {
    private const val PREFS = "playback_prefs"
    private const val KEY_MAP = "progress_map"
    private const val MAX_ENTRIES = 400

    @Synchronized
    fun get(context: Context, videoId: String): PlaybackProgress? {
        if (!YouTubeParser.isValidVideoId(videoId)) return null
        val obj = readMap(prefs(context)).optJSONObject(videoId) ?: return null
        return PlaybackProgress(
            positionMs = obj.optLong("pos", 0L).coerceAtLeast(0L),
            durationMs = obj.optLong("dur", 0L).coerceAtLeast(0L),
            updatedAt = obj.optLong("ts", 0L).coerceAtLeast(0L)
        )
    }

    @Synchronized
    fun snapshot(context: Context): Map<String, PlaybackProgress> {
        val map = readMap(prefs(context))
        val out = HashMap<String, PlaybackProgress>()
        val keys = map.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = map.optJSONObject(key) ?: continue
            val dur = obj.optLong("dur", 0L)
            val pos = obj.optLong("pos", 0L)
            if (dur > 0L || pos > 0L) {
                out[key] = PlaybackProgress(pos, dur, obj.optLong("ts", 0L))
            }
        }
        return out
    }

    @Synchronized
    fun record(
        context: Context,
        videoId: String,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean = false
    ) {
        if (!YouTubeParser.isValidVideoId(videoId)) return
        val prefs = prefs(context)
        val map = readMap(prefs)
        val dur = durationMs.coerceAtLeast(0L)
        val pos = when {
            ended && dur > 0L -> dur
            dur > 0L -> positionMs.coerceIn(0L, dur)
            else -> positionMs.coerceAtLeast(0L)
        }
        map.put(
            videoId,
            JSONObject().apply {
                put("pos", pos)
                put("dur", dur)
                put("ts", System.currentTimeMillis())
            }
        )
        if (map.length() > MAX_ENTRIES) {
            val oldest = map.keys().asSequence().toList()
                .sortedBy { map.optJSONObject(it)?.optLong("ts", 0L) ?: 0L }
                .take(map.length() - MAX_ENTRIES)
            oldest.forEach { map.remove(it) }
        }
        prefs.edit().putString(KEY_MAP, map.toString()).apply()
    }

    /** v1.42: 지정한 videoId 들의 재생 기록을 한 번에 지우고 지운 개수를 돌려줍니다. */
    @Synchronized
    fun remove(context: Context, videoIds: Collection<String>): Int {
        if (videoIds.isEmpty()) return 0
        val prefs = prefs(context)
        val map = readMap(prefs)
        var removed = 0
        for (id in videoIds) {
            if (map.has(id)) {
                map.remove(id)
                removed++
            }
        }
        if (removed > 0) prefs.edit().putString(KEY_MAP, map.toString()).apply()
        return removed
    }

    @Synchronized
    fun clear(context: Context, videoId: String) {
        if (videoId.isBlank()) return
        val prefs = prefs(context)
        val map = readMap(prefs)
        if (map.has(videoId)) {
            map.remove(videoId)
            prefs.edit().putString(KEY_MAP, map.toString()).apply()
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readMap(prefs: SharedPreferences): JSONObject = try {
        JSONObject(prefs.getString(KEY_MAP, "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }
}
