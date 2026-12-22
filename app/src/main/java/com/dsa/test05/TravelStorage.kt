package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences

/**
 * 폴더·영상 목록을 SharedPreferences(JSON)에 저장합니다.
 * 저장할 때마다 직전 정상본을 예비 슬롯에 남겨 두고, 현재 데이터가 손상되면
 * 예비본으로 자동 복구합니다. 손상 원본은 따로 보관해 잃지 않습니다.
 */
class TravelStorage(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("travel_video_prefs", Context.MODE_PRIVATE)

    fun loadData(): BackupPayload {
        val raw = prefs.getString(KEY_DATA, null)
        if (raw.isNullOrBlank()) {
            val initial = BackupPayload(
                listOf(TripFolder(name = "제주도 2026", dateText = "2026.05", location = "제주")),
                emptyList()
            )
            saveData(initial)
            return initial
        }
        parseOrNull(raw)?.let { return it.normalized() }

        // 현재 데이터가 손상됨 → 직전 정상본 복구 시도
        val previousRaw = prefs.getString(KEY_PREV, null)
        val previous = previousRaw?.let { parseOrNull(it) }
        prefs.edit().putString(KEY_CORRUPT, raw).apply()
        if (previous != null) {
            val restored = previous.normalized()
            prefs.edit().putString(KEY_DATA, restored.toJsonString()).apply()
            return restored
        }

        val initial = BackupPayload(
            listOf(TripFolder(name = "제주도 2026", dateText = "2026.05", location = "제주")),
            emptyList()
        )
        prefs.edit().putString(KEY_DATA, initial.toJsonString()).apply()
        return initial
    }

    fun saveData(data: BackupPayload) {
        val json = data.toJsonString()
        val old = prefs.getString(KEY_DATA, null)
        val editor = prefs.edit().putString(KEY_DATA, json)
        if (!old.isNullOrBlank() && old != json) {
            editor.putString(KEY_PREV, old)
        }
        editor.apply()
    }

    private fun parseOrNull(raw: String): BackupPayload? = try {
        BackupPayload.fromJsonString(raw)
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val KEY_DATA = "backup_json"
        private const val KEY_PREV = "backup_json_prev"
        private const val KEY_CORRUPT = "backup_json_corrupt"
    }
}
