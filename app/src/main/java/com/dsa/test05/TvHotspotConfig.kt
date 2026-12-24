package com.dsa.test05

import android.content.Context

data class TvHotspotConfig(
    val enabled: Boolean = false,
    val shareMyInternetHotspot: Boolean = false,
    val port: Int = DEFAULT_PORT
) {
    companion object {
        const val DEFAULT_PORT = 18080
        val RESERVED_PORTS = setOf(1080, 2080, 10808, 19819)
    }
}

class TvHotspotStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tv_hotspot_prefs", Context.MODE_PRIVATE)
    fun load(): TvHotspotConfig {
        val p = prefs.getInt("port", TvHotspotConfig.DEFAULT_PORT)
        val safe = if (p in 1024..65535 && p !in TvHotspotConfig.RESERVED_PORTS) p else TvHotspotConfig.DEFAULT_PORT
        return TvHotspotConfig(prefs.getBoolean("enabled", false), prefs.getBoolean("share_my_internet_hotspot", false), safe)
    }
    fun save(cfg: TvHotspotConfig) {
        val safe = if (cfg.port in 1024..65535 && cfg.port !in TvHotspotConfig.RESERVED_PORTS) cfg.port else TvHotspotConfig.DEFAULT_PORT
        prefs.edit().putBoolean("enabled", cfg.enabled).putBoolean("share_my_internet_hotspot", cfg.shareMyInternetHotspot).putInt("port", safe).apply()
    }
}
