package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences

class TravelStorage(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("travel_video_prefs", Context.MODE_PRIVATE)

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
        return try {
            BackupPayload.fromJsonString(raw)
        } catch (_: Exception) {
            BackupPayload(emptyList(), emptyList())
        }
    }

    fun saveData(data: BackupPayload) {
        prefs.edit().putString(KEY_DATA, data.toJsonString()).apply()
    }

    companion object { private const val KEY_DATA = "backup_json" }
}
