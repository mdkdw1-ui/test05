package com.dsa.test05

import java.util.Locale

/**
 * 빠른 첫 로딩을 위한 순수 규칙(Android 의존성 없음, JVM 단위 테스트 대상).
 * - ExoPlayer 초기 버퍼: 스트림 URL 을 받자마자 첫 프레임이 뜨도록 가볍게 유지합니다.
 * - 다음 영상 인메모리 프리페치 캐시: `expire=` 또는 최대 30분 TTL, LRU 최대 20개.
 */
object FastStartupRules {

    /** ExoPlayer DefaultLoadControl 버퍼 값(ms) — myplay 스타일의 빠른 첫 프레임 설정. */
    const val MIN_BUFFER_MS = 6_000
    const val MAX_BUFFER_MS = 25_000
    const val BUFFER_FOR_PLAYBACK_MS = 250
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 1_200

    /**
     * v1.21: 백그라운드 자동 프리페치(목록 진입 `POST /private-prefetch`, 다음 영상 `GET /private-resolve`)
     * 기본 OFF 스위치. 1vCPU/1GB 서버 보호를 위해 false 이면 두 경로 모두 네트워크 요청을 전혀 보내지 않습니다.
     * (인메모리 [StreamPrefetchCache] 와 ExoPlayer 빠른 버퍼는 이 스위치와 무관하게 항상 동작합니다.)
     */
    const val BACKGROUND_PREFETCH_ENABLED = false

    /** 폰 직접 인증 InnerTube(Stage -1) 프리페치: 서버 부하 0 이므로 기본 ON. */
    const val PHONE_PREFETCH_ENABLED = true
    const val PHONE_PREFETCH_MAX_VIDEOS = 6

    /** 목록 진입 시 서버 `/private-prefetch` 로 데울 상위 영상 수. */
    const val PREFETCH_MAX_VIDEOS = 3

    /** 인메모리 프리페치 캐시 최대 개수(LRU). */
    const val PREFETCH_MAX_ENTRIES = 20

    /** 프리페치 캐시 최대 TTL: 30분. */
    const val PREFETCH_MAX_TTL_MS = 30 * 60 * 1000L

    /** URL `expire=` 만료 시각에서 안전 여유(1분)를 빼고 캐시합니다. */
    const val PREFETCH_EXPIRY_MARGIN_MS = 60_000L

    private val EXPIRE_REGEX = Regex("""[?&]expire=(\d+)(?:&|$)""")
    private const val MIN_VALID_EXPIRE_SEC = 946_684_800L      // 2000-01-01
    private const val MAX_VALID_EXPIRE_SEC = 4_102_444_800L   // 2100-01-01

    /** googlevideo URL 의 `expire=<unix seconds>` 를 ms 로 변환합니다. 없거나 이상하면 null. */
    fun parseExpireMs(url: String?): Long? {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = EXPIRE_REGEX.find(text) ?: return null
        val sec = match.groupValues[1].toLongOrNull() ?: return null
        if (sec !in MIN_VALID_EXPIRE_SEC..MAX_VALID_EXPIRE_SEC) return null
        return sec * 1000L
    }

    /**
     * 영상/오디오 URL 의 expire 를 기준으로 캐시 TTL(ms)을 계산합니다.
     * - expire 가 없으면 최대 30분
     * - expire 가 있으면 `min(30분, expire - 1분 여유 - now)`
     * - 이미 만료됐거나 1분 여유가 없으면 0 (캐시하지 않음)
     */
    fun ttlForUrls(videoUrl: String?, audioUrl: String?, nowMs: Long): Long {
        val expires = listOfNotNull(parseExpireMs(videoUrl), parseExpireMs(audioUrl))
        if (expires.isEmpty()) return PREFETCH_MAX_TTL_MS
        val earliest = expires.min()
        val remaining = earliest - PREFETCH_EXPIRY_MARGIN_MS - nowMs
        if (remaining <= 0L) return 0L
        return minOf(PREFETCH_MAX_TTL_MS, remaining)
    }

    /** 진단용 prefetch 토큰: HIT / MISS / none 만 허용합니다. */
    fun normalizePrefetchToken(raw: String?): String = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "HIT" -> "HIT"
        "MISS" -> "MISS"
        else -> "none"
    }

    /** v1.21: 백그라운드 자동 프리페치 허용 여부(기본 false → 서버 부하 0). */
    fun isBackgroundPrefetchAllowed(): Boolean = BACKGROUND_PREFETCH_ENABLED

    /** 폰 직접 인증 InnerTube(Stage -1) 프리페치 허용 여부(서버 부하 0). */
    fun isPhonePrefetchAllowed(): Boolean = PHONE_PREFETCH_ENABLED

    /** 재생목록에서 다음에 재생할 영상 ID(유효한 11자 ID만). 없으면 "". */
    fun nextVideoId(playlistIds: List<String>, currentIndex: Int): String {
        val next = playlistIds.getOrNull(currentIndex + 1)?.trim().orEmpty()
        return if (YouTubeParser.isValidVideoId(next)) next else ""
    }

    /** 목록 상위/최근 영상 ID 중 유효한 것만 중복 제거해 최대 [max] 개까지 고릅니다. */
    fun topVideoIds(videoIds: List<String>, max: Int = PREFETCH_MAX_VIDEOS): List<String> {
        if (max <= 0) return emptyList()
        val out = LinkedHashSet<String>()
        for (raw in videoIds) {
            val id = raw?.trim().orEmpty()
            if (!YouTubeParser.isValidVideoId(id)) continue
            out.add(id)
            if (out.size >= max) break
        }
        return out.toList()
    }
}

/**
 * 다음 영상 스트림 해석 결과(서버 `/private-resolve`)를 프로세스 메모리에 보관하는 LRU 캐시.
 * - 키: `videoId|maxHeight`
 * - TTL: URL 의 `expire=` 기준(여유 1분) 또는 최대 30분
 * - 용량: 최대 20개(가장 오래 안 쓴 항목부터 제거)
 * - 스트림 URL 은 내부 값으로만 두며 로그·진단·토스트에 절대 쓰지 않습니다.
 */
object StreamPrefetchCache {

    private data class Entry(
        val outcome: ServerResolveOutcome.Success,
        val storedAtMs: Long,
        val expiresAtMs: Long
    )

    private val lock = Any()

    // accessOrder = true → get() 시 최근 사용으로 이동(LRU)
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {}

    private fun key(videoId: String, maxHeight: Int): String =
        "${videoId.trim()}|${ServerResolverRules.sanitizeMaxHeight(maxHeight)}"

    /**
     * 해석 결과를 캐시에 넣고 실제 TTL(ms)을 돌려줍니다.
     * URL 이 이미 만료됐거나 남은 시간이 여유(1분)보다 짧으면 캐시하지 않고 0 을 돌려줍니다.
     */
    fun put(
        videoId: String,
        maxHeight: Int,
        outcome: ServerResolveOutcome.Success,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        if (!YouTubeParser.isValidVideoId(videoId)) return 0L
        val selection = outcome.selection
        val urls: Pair<String?, String?> = when (selection) {
            is StreamSelection.Merged -> selection.videoUrl to selection.audioUrl
            is StreamSelection.Progressive -> selection.url to null
            is StreamSelection.WebFallback -> return 0L
        }
        val ttl = FastStartupRules.ttlForUrls(urls.first, urls.second, nowMs)
        if (ttl <= 0L) {
            invalidate(videoId)
            return 0L
        }
        synchronized(lock) {
            purgeExpiredLocked(nowMs)
            val k = key(videoId, maxHeight)
            entries[k] = Entry(outcome, nowMs, nowMs + ttl)
            trimLocked()
        }
        return ttl
    }

    /** 신선한 항목이 있으면 돌려주고, 만료됐으면 제거 후 null. */
    fun get(
        videoId: String,
        maxHeight: Int,
        nowMs: Long = System.currentTimeMillis()
    ): ServerResolveOutcome.Success? {
        if (!YouTubeParser.isValidVideoId(videoId)) return null
        val k = key(videoId, maxHeight)
        synchronized(lock) {
            val entry = entries[k] ?: return null
            if (nowMs >= entry.expiresAtMs) {
                entries.remove(k)
                return null
            }
            return entry.outcome
        }
    }

    fun containsFresh(
        videoId: String,
        maxHeight: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = get(videoId, maxHeight, nowMs) != null

    /** 해당 영상의 모든 화질 키를 캐시에서 지웁니다(재생 실패·403 재추출 시). */
    fun invalidate(videoId: String) {
        val id = videoId.trim()
        if (id.isEmpty()) return
        val prefix = "$id|"
        synchronized(lock) {
            val it = entries.keys.iterator()
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) it.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    /** 살아 있는 항목 수(테스트·진단용). 만료 항목은 먼저 정리합니다. */
    fun size(nowMs: Long = System.currentTimeMillis()): Int {
        synchronized(lock) {
            purgeExpiredLocked(nowMs)
            return entries.size
        }
    }

    private fun purgeExpiredLocked(nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (nowMs >= it.next().value.expiresAtMs) it.remove()
        }
    }

    private fun trimLocked() {
        while (entries.size > FastStartupRules.PREFETCH_MAX_ENTRIES) {
            val eldest = entries.entries.iterator()
            if (!eldest.hasNext()) break
            eldest.next()
            eldest.remove()
        }
    }
}
