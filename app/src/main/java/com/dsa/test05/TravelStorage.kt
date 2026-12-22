package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences

class TravelStorage(context: Context) {
private val prefs: SharedPreferences =
context.getSharedPreferences("travel_video_prefs", Context.MODE_PRIVATE)

fun loadData(): TravelBackupData {
    val raw = prefs.getString(KEY_DATA, null)
    if (raw.isNullOrBlank()) {
        val defaultFolder = TripFolder(
            name = "제주도 2026",
            dateRange = "2026.05",
            location = "제주"
        )
        val initial = TravelBackupData(listOf(defaultFolder), emptyList())
        saveData(initial)
        return initial
    }
    return try {
        TravelBackupData.fromJsonString(raw)
    } catch (_: Exception) {
        TravelBackupData(emptyList(), emptyList())
    }
}

fun saveData(data: TravelBackupData) {
    prefs.edit().putString(KEY_DATA, data.toJsonString()).apply()
}

fun isPermissionPromptConsumed(key: String): Boolean =
    prefs.getBoolean("perm_asked_$key", false)

fun markPermissionPromptConsumed(key: String) {
    prefs.edit().putBoolean("perm_asked_$key", true).apply()
}

companion object {
    private const val KEY_DATA = "backup_json"
}


}
