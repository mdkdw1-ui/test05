package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.util.Locale

/**
 * v1.43: 재생 경로 기억(route cache) 순수 규칙 — Android 의존성 없음(JVM 단위 테스트 대상).
 *
 * - 키: `netKey|videoId` (netKey = wifi / cell / eth / other)
 * - 영속 저장(전용 SharedPreferences `playback_route_prefs`, LRU 최대 100개):
 *   - `proxyOnly`  : `/private-proxy` 로만 재생되는 영상 → 다음부터 프록시 직행 (TTL 24h)
 *   - `phoneStable`: PHONE 경로가 2MB 이상 안정적으로 흘렀음 → 서버 워밍 생략 (TTL 24h)
 * - 메모리 전용(영속 안 함): `/private-proxy` 실패는 10분(`srvProxyFailedUntil`) 동안 기억해 Stage 1 로 직행.
 * - `/private-proxy` 실패 시나 사용자가 "다시 시도"를 누르면 해당 `netKey|videoId` 키를 즉시 삭제합니다.
 * - [TravelStorage] 백업 JSON 과 `server_prefs`(서버 주소·토큰)와 완전히 분리된 저장소를 사용하며
 *   스트림 URL·쿠키·토큰 같은 비밀값은 전혀 저장하지 않습니다.
 */
object PlaybackRouteRules {

    /** 전용 SharedPreferences 이름(백업 JSON·server_prefs 와 분리). */
    const val PREFS_NAME = "playback_route_prefs"
    private const val KEY_ENTRIES = "route_entries"

    /** proxyOnly / phoneStable 영속 TTL: 24시간. */
    const val ENTRY_TTL_MS = 24L * 60L * 60L * 1000L

    /** /private-proxy 실패 메모리 유지: 10분. */
    const val SRV_PROXY_FAIL_MS = 10L * 60L * 1000L

    /** LRU 최대 항목 수. */
    const val MAX_ENTRIES = 100

    const val NET_WIFI = "wifi"
    const val NET_CELL = "cell"
    const val NET_ETH = "eth"
    const val NET_OTHER = "other"

    private val VALID_NET_KEYS = setOf(NET_WIFI, NET_CELL, NET_ETH, NET_OTHER)

    /**
     * 현재 네트워크 전송 계층을 netKey 로 분류합니다.
     * 우선순위: wifi → eth → cell → other (Wi-Fi 에 붙어 있으면 cell 동반이어도 wifi).
     */
    fun netKeyOf(hasWifi: Boolean, hasEthernet: Boolean, hasCellular: Boolean): String = when {
        hasWifi -> NET_WIFI
        hasEthernet -> NET_ETH
        hasCellular -> NET_CELL
        else -> NET_OTHER
    }

    /** 알 수 없는 값을 `other` 로 정규화합니다. */
    fun normalizeNetKey(raw: String?): String {
        val v = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return if (v in VALID_NET_KEYS) v else NET_OTHER
    }

    fun isSupportedVideoId(videoId: String?): Boolean =
        YouTubeParser.isValidVideoId(videoId?.trim().orEmpty())

    /** `netKey|videoId` 키를 만듭니다. 영상 ID 가 유효하지 않으면 null. */
    fun buildKey(netKey: String?, videoId: String?): String? {
        val id = videoId?.trim().orEmpty()
        if (!isSupportedVideoId(id)) return null
        return "${normalizeNetKey(netKey)}|$id"
    }

    /** `netKey|videoId` 키를 분해합니다. 형식이 어긋나면 null. */
    fun parseKey(key: String?): Pair<String, String>? {
        val k = key?.trim().orEmpty()
        val idx = k.lastIndexOf('|')
        if (idx <= 0 || idx >= k.length - 1) return null
        val net = normalizeNetKey(k.substring(0, idx))
        val id = k.substring(idx + 1).trim()
        if (!isSupportedVideoId(id)) return null
        return net to id
    }

    /**
     * DNS 응답 주소 구성 태그(첫 반환 계열 + 전체 구성): `v6`, `v4`, `v6/dual`, `v4/dual`, `err`.
     * IPv6 경로가 병목인지 로그만으로 판단하기 위한 순수 분류입니다(원본 IP 는 절대 기록하지 않음).
     */
    fun dnsFamilyTag(firstIsV6: Boolean, hasV6: Boolean, hasV4: Boolean, isError: Boolean = false): String = when {
        isError || (!hasV6 && !hasV4) -> "err"
        hasV6 && hasV4 -> if (firstIsV6) "v6/dual" else "v4/dual"
        hasV6 -> "v6"
        else -> "v4"
    }

    fun prefsEntriesKey(): String = KEY_ENTRIES
}

/** 영속 저장 백엔드(테스트에서는 메모리 구현을 주입). */
interface RoutePrefsBackend {
    fun read(): String?
    fun write(json: String?)
}

/** JVM 단위 테스트용 메모리 백엔드. */
class InMemoryRoutePrefsBackend : RoutePrefsBackend {
    @Volatile
    var stored: String? = null
        private set

    override fun read(): String? = stored

    override fun write(json: String?) {
        stored = json
    }
}

/** 전용 SharedPreferences(`playback_route_prefs`) 백엔드. */
class SharedPrefsRouteBackend(context: Context) : RoutePrefsBackend {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PlaybackRouteRules.PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): String? = try {
        prefs.getString(PlaybackRouteRules.prefsEntriesKey(), null)
    } catch (_: Exception) {
        null
    }

    override fun write(json: String?) {
        try {
            val e = prefs.edit()
            if (json == null) e.remove(PlaybackRouteRules.prefsEntriesKey())
            else e.putString(PlaybackRouteRules.prefsEntriesKey(), json)
            e.apply()
        } catch (_: Exception) {
        }
    }
}

/**
 * 재생 경로 캐시(순수 로직 + LRU 100).
 * - 영속 항목: `proxyOnly`(TTL 24h), `phoneStable`(TTL 24h) — 각각 `lastUsed` 로 LRU 관리.
 * - `/private-proxy` 실패: 메모리 10분(`srvProxyFailedUntil`). 실패 시 해당 키를 영속 저장에서도 즉시 삭제.
 * - `noteProxyFailed` / `clearKey` 는 해당 `netKey|videoId` 키를 즉시 삭제합니다.
 */
class PlaybackRouteCache(
    private val backend: RoutePrefsBackend,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private data class Entry(
        var proxyOnlyAtMs: Long = 0L,
        var phoneStableAtMs: Long = 0L,
        var lastUsedMs: Long = 0L
    )

    private val lock = Any()

    /** 삽입 순서 = LRU 순서(앞 = 가장 오래 안 씀). */
    private val entries = LinkedHashMap<String, Entry>()

    /** 메모리 전용: `/private-proxy` 실패 만료 시각(ms). 프로세스가 끝나면 사라집니다. */
    private val srvProxyFailedUntil = HashMap<String, Long>()

    init {
        synchronized(lock) {
            loadLocked()
        }
    }

    private fun loadLocked() {
        entries.clear()
        val raw = try {
            backend.read()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (raw.isEmpty()) return
        try {
            val root = JSONObject(raw)
            val keys = root.keys()
            val ordered = ArrayList<Pair<Long, String>>()
            while (keys.hasNext()) {
                val k = keys.next()
                if (PlaybackRouteRules.parseKey(k) == null) continue
                val o = root.optJSONObject(k) ?: continue
                val e = Entry(
                    proxyOnlyAtMs = o.optLong("proxyOnlyAt", 0L),
                    phoneStableAtMs = o.optLong("phoneStableAt", 0L),
                    lastUsedMs = o.optLong("lastUsed", 0L)
                )
                entries[k] = e
                ordered.add(e.lastUsedMs to k)
            }
            // 저장 순서가 뒤섞여도 lastUsed 오름차순으로 LRU 순서를 복원합니다.
            entries.clear()
            ordered.sortBy { it.first }
            for ((_, k) in ordered) {
                val o = root.optJSONObject(k) ?: continue
                entries[k] = Entry(
                    proxyOnlyAtMs = o.optLong("proxyOnlyAt", 0L),
                    phoneStableAtMs = o.optLong("phoneStableAt", 0L),
                    lastUsedMs = o.optLong("lastUsed", 0L)
                )
            }
        } catch (_: Exception) {
            entries.clear()
        }
        purgeExpiredLocked(clock())
        while (entries.size > PlaybackRouteRules.MAX_ENTRIES) {
            val it = entries.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    private fun persistLocked() {
        try {
            if (entries.isEmpty()) {
                backend.write(null)
                return
            }
            val root = JSONObject()
            for ((k, e) in entries) {
                root.put(
                    k,
                    JSONObject()
                        .put("proxyOnlyAt", e.proxyOnlyAtMs)
                        .put("phoneStableAt", e.phoneStableAtMs)
                        .put("lastUsed", e.lastUsedMs)
                )
            }
            backend.write(root.toString())
        } catch (_: Exception) {
        }
    }

    private fun purgeExpiredLocked(now: Long) {
        val ttl = PlaybackRouteRules.ENTRY_TTL_MS
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (e.proxyOnlyAtMs > 0L && now - e.proxyOnlyAtMs >= ttl) e.proxyOnlyAtMs = 0L
            if (e.phoneStableAtMs > 0L && now - e.phoneStableAtMs >= ttl) e.phoneStableAtMs = 0L
            if (e.proxyOnlyAtMs <= 0L && e.phoneStableAtMs <= 0L) it.remove()
        }
        val mit = srvProxyFailedUntil.entries.iterator()
        while (mit.hasNext()) {
            if (now >= mit.next().value) mit.remove()
        }
    }

    private fun touchLocked(k: String, e: Entry, now: Long) {
        entries.remove(k)
        e.lastUsedMs = now
        entries[k] = e
    }

    private fun trimLocked() {
        while (entries.size > PlaybackRouteRules.MAX_ENTRIES) {
            val it = entries.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    fun isProxyOnly(netKey: String, videoId: String): Boolean = synchronized(lock) {
        val now = clock()
        purgeExpiredLocked(now)
        val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return false
        val e = entries[k] ?: return false
        if (e.proxyOnlyAtMs <= 0L) return false
        touchLocked(k, e, now)
        true
    }

    fun isPhoneStable(netKey: String, videoId: String): Boolean = synchronized(lock) {
        val now = clock()
        purgeExpiredLocked(now)
        val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return false
        val e = entries[k] ?: return false
        if (e.phoneStableAtMs <= 0L) return false
        touchLocked(k, e, now)
        true
    }

    fun markProxyOnly(netKey: String, videoId: String) {
        synchronized(lock) {
            val now = clock()
            purgeExpiredLocked(now)
            val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return
            val e = entries[k] ?: Entry()
            e.proxyOnlyAtMs = now
            touchLocked(k, e, now)
            trimLocked()
            persistLocked()
        }
    }

    fun markPhoneStable(netKey: String, videoId: String) {
        synchronized(lock) {
            val now = clock()
            purgeExpiredLocked(now)
            val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return
            val e = entries[k] ?: Entry()
            e.phoneStableAtMs = now
            touchLocked(k, e, now)
            trimLocked()
            persistLocked()
        }
    }

    /** `phoneStable` 만 즉시 해제합니다(탐색·후반부 PHONE 403). 항목이 비면 키도 지웁니다. */
    fun releasePhoneStable(netKey: String, videoId: String): Boolean = synchronized(lock) {
        val now = clock()
        purgeExpiredLocked(now)
        val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return false
        val e = entries[k] ?: return false
        if (e.phoneStableAtMs <= 0L) return false
        e.phoneStableAtMs = 0L
        if (e.proxyOnlyAtMs <= 0L) {
            entries.remove(k)
        } else {
            touchLocked(k, e, now)
        }
        persistLocked()
        true
    }

    /**
     * `/private-proxy` 실패: 메모리 10분 플래그를 세우고 해당 `netKey|videoId` 키를 영속 저장에서 즉시 삭제합니다.
     */
    fun noteProxyFailed(netKey: String, videoId: String) {
        synchronized(lock) {
            val now = clock()
            purgeExpiredLocked(now)
            val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return
            srvProxyFailedUntil[k] = now + PlaybackRouteRules.SRV_PROXY_FAIL_MS
            entries.remove(k)
            persistLocked()
        }
    }

    fun isSrvProxyFailed(netKey: String, videoId: String): Boolean = synchronized(lock) {
        val now = clock()
        val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return false
        val until = srvProxyFailedUntil[k] ?: return false
        if (now >= until) {
            srvProxyFailedUntil.remove(k)
            return false
        }
        true
    }

    /** 사용자가 "다시 시도"를 누른 경우: 해당 `netKey|videoId` 의 영속 항목 + 메모리 실패 플래그를 모두 삭제합니다. */
    fun clearKey(netKey: String, videoId: String) {
        synchronized(lock) {
            val k = PlaybackRouteRules.buildKey(netKey, videoId) ?: return
            srvProxyFailedUntil.remove(k)
            entries.remove(k)
            persistLocked()
        }
    }

    /** 테스트·진단용: 모든 항목(영속 + 메모리)을 비웁니다. */
    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            srvProxyFailedUntil.clear()
            persistLocked()
        }
    }

    /** 살아 있는 LRU 항목 수(테스트·진단용, 만료 항목은 먼저 정리). */
    fun size(): Int = synchronized(lock) {
        purgeExpiredLocked(clock())
        entries.size
    }

    /** LRU 순서(가장 오래 안 쓴 것 먼저)의 키 목록(테스트용). */
    fun keysInLruOrder(): List<String> = synchronized(lock) {
        purgeExpiredLocked(clock())
        entries.keys.toList()
    }
}

/** 앱 전역 [PlaybackRouteCache] 싱글턴(전용 `playback_route_prefs` 사용). */
object PlaybackRouteCacheProvider {
    @Volatile
    private var instance: PlaybackRouteCache? = null

    fun get(context: Context): PlaybackRouteCache {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val created = PlaybackRouteCache(SharedPrefsRouteBackend(context.applicationContext))
            instance = created
            return created
        }
    }

    /** 테스트에서 싱글턴을 비울 때 사용. */
    fun resetForTest() {
        synchronized(this) { instance = null }
    }
}

/**
 * 현재 활성 네트워크를 `wifi` / `cell` / `eth` / `other` 로 분류합니다(ACCESS_NETWORK_STATE 사용).
 * 실패하면 안전하게 `other`.
 */
object AndroidNetKey {
    fun current(context: Context): String = try {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return PlaybackRouteRules.NET_OTHER
        val network = cm.activeNetwork ?: return PlaybackRouteRules.NET_OTHER
        val caps = cm.getNetworkCapabilities(network) ?: return PlaybackRouteRules.NET_OTHER
        PlaybackRouteRules.netKeyOf(
            hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        )
    } catch (_: Exception) {
        PlaybackRouteRules.NET_OTHER
    }
}
