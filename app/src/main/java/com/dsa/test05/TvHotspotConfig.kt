package com.dsa.test05

import android.content.Context

data class TvHotspotConfig(
    val enabled: Boolean = false,
    val shareMyInternetHotspot: Boolean = false,
    val port: Int = DEFAULT_PORT,
    /** TV 재생은 소리·싱크가 안정적인 단일 MP4(progressive)를 우선합니다(기본 ON). */
    val preferProgressiveForTv: Boolean = true
) {
    companion object {
        const val DEFAULT_PORT = 18080
        const val DEFAULT_PREFER_PROGRESSIVE_FOR_TV = true
        val RESERVED_PORTS = setOf(1080, 2080, 10808, 19819)
    }
}

/** TvHotspotConfig 저장·복원 규칙(순수 Kotlin — Android 의존성 없음, JVM 단위 테스트 대상). */
object TvHotspotConfigCodec {
    const val KEY_ENABLED = "enabled"
    const val KEY_SHARE_MY_INTERNET_HOTSPOT = "share_my_internet_hotspot"
    const val KEY_PORT = "port"
    const val KEY_PREFER_PROGRESSIVE_FOR_TV = "prefer_progressive_for_tv"

    fun sanitizePort(port: Int): Int =
        if (port in 1024..65535 && port !in TvHotspotConfig.RESERVED_PORTS) port else TvHotspotConfig.DEFAULT_PORT

    /** 누락된 preferProgressiveForTv(구버전 저장값)는 기본 ON 으로 복원합니다. */
    fun fromPrefs(
        enabled: Boolean,
        shareMyInternetHotspot: Boolean,
        port: Int,
        preferProgressiveForTv: Boolean?
    ): TvHotspotConfig = TvHotspotConfig(
        enabled = enabled,
        shareMyInternetHotspot = shareMyInternetHotspot,
        port = sanitizePort(port),
        preferProgressiveForTv = preferProgressiveForTv ?: TvHotspotConfig.DEFAULT_PREFER_PROGRESSIVE_FOR_TV
    )

    /** SharedPreferences 에 그대로 저장할 수 있는 원시 타입 맵(직렬화). */
    fun toPrefsMap(cfg: TvHotspotConfig): Map<String, Any> = linkedMapOf(
        KEY_ENABLED to cfg.enabled,
        KEY_SHARE_MY_INTERNET_HOTSPOT to cfg.shareMyInternetHotspot,
        KEY_PORT to sanitizePort(cfg.port),
        KEY_PREFER_PROGRESSIVE_FOR_TV to cfg.preferProgressiveForTv
    )

    /** 직렬화 맵에서 복원(누락 키는 기본값). */
    fun fromPrefsMap(map: Map<String, Any?>): TvHotspotConfig = fromPrefs(
        enabled = map[KEY_ENABLED] as? Boolean ?: false,
        shareMyInternetHotspot = map[KEY_SHARE_MY_INTERNET_HOTSPOT] as? Boolean ?: false,
        port = map[KEY_PORT] as? Int ?: TvHotspotConfig.DEFAULT_PORT,
        preferProgressiveForTv = map[KEY_PREFER_PROGRESSIVE_FOR_TV] as? Boolean
    )
}

class TvHotspotStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("tv_hotspot_prefs", Context.MODE_PRIVATE)
    fun load(): TvHotspotConfig = TvHotspotConfigCodec.fromPrefs(
        enabled = prefs.getBoolean(TvHotspotConfigCodec.KEY_ENABLED, false),
        shareMyInternetHotspot = prefs.getBoolean(TvHotspotConfigCodec.KEY_SHARE_MY_INTERNET_HOTSPOT, false),
        port = prefs.getInt(TvHotspotConfigCodec.KEY_PORT, TvHotspotConfig.DEFAULT_PORT),
        preferProgressiveForTv = if (prefs.contains(TvHotspotConfigCodec.KEY_PREFER_PROGRESSIVE_FOR_TV)) {
            prefs.getBoolean(
                TvHotspotConfigCodec.KEY_PREFER_PROGRESSIVE_FOR_TV,
                TvHotspotConfig.DEFAULT_PREFER_PROGRESSIVE_FOR_TV
            )
        } else {
            null
        }
    )
    fun save(cfg: TvHotspotConfig) {
        prefs.edit()
            .putBoolean(TvHotspotConfigCodec.KEY_ENABLED, cfg.enabled)
            .putBoolean(TvHotspotConfigCodec.KEY_SHARE_MY_INTERNET_HOTSPOT, cfg.shareMyInternetHotspot)
            .putInt(TvHotspotConfigCodec.KEY_PORT, TvHotspotConfigCodec.sanitizePort(cfg.port))
            .putBoolean(TvHotspotConfigCodec.KEY_PREFER_PROGRESSIVE_FOR_TV, cfg.preferProgressiveForTv)
            .apply()
    }
}
