package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrefetchCacheTest {

    private val now = 1_800_000_000_000L
    private val nowSec = now / 1000L
    private val vid = "dQw4w9WgXcQ"
    private val vid2 = "abc_-123XYZ"
    private val vid3 = "dQw4w9WgXc1"
    private val vid4 = "dQw4w9WgXc2"

    @Before
    fun setUp() {
        StreamPrefetchCache.clear()
    }

    private fun url(expireSec: Long?, itag: Int = 137, sig: String = "STREAM_SECRET"): String {
        val base = "https://rr1.googlevideo.com/videoplayback?itag=$itag"
        val exp = if (expireSec != null) "&expire=$expireSec" else ""
        return "$base$exp&sig=$sig"
    }

    private fun success(
        videoUrl: String = url(nowSec + 3600, 137),
        audioUrl: String? = url(nowSec + 3600, 140, "AUDIO_SECRET")
    ): ServerResolveOutcome.Success {
        val qualities = listOf(QualityOption(1080, "1080p"), QualityOption(720, "720p"))
        val selection: StreamSelection = if (audioUrl != null) {
            StreamSelection.Merged(
                videoUrl = videoUrl,
                audioUrl = audioUrl,
                height = 1080,
                qualityLabel = "1080p",
                videoCodec = "",
                audioCodec = "",
                qualities = qualities,
                autoHeight = 1080,
                autoLabel = "1080p",
                source = StreamSource.SERVER,
                httpHeaders = mapOf("User-Agent" to "UA")
            )
        } else {
            StreamSelection.Progressive(
                url = videoUrl,
                height = 1080,
                qualityLabel = "1080p",
                codec = "",
                qualities = qualities,
                autoHeight = 1080,
                autoLabel = "1080p",
                source = StreamSource.SERVER,
                httpHeaders = emptyMap()
            )
        }
        return ServerResolveOutcome.Success(
            selection = selection,
            height = 1080,
            qualityLabel = "1080p",
            kind = if (audioUrl != null) "merged" else "progressive",
            qualities = qualities,
            httpHeaders = mapOf("User-Agent" to "UA")
        )
    }

    // ---------------------------------------------------------------- v1.21 백그라운드 프리페치 기본 OFF

    @Test
    fun backgroundPrefetchIsOffByDefaultForServerProtection() {
        // 1vCPU/1GB 서버 보호: 목록 POST /private-prefetch · 다음 영상 GET /private-resolve 자동 호출 0.
        assertFalse(FastStartupRules.BACKGROUND_PREFETCH_ENABLED)
        assertFalse(FastStartupRules.isBackgroundPrefetchAllowed())
    }

    // ---------------------------------------------------------------- ExoPlayer 빠른 첫 프레임 값

    @Test
    fun fastStartupRulesMatchSpec() {
        assertEquals(10_000, FastStartupRules.MIN_BUFFER_MS)
        assertEquals(30_000, FastStartupRules.MAX_BUFFER_MS)
        assertEquals(1_000, FastStartupRules.BUFFER_FOR_PLAYBACK_MS)
        assertEquals(2_000, FastStartupRules.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertEquals(3, FastStartupRules.PREFETCH_MAX_VIDEOS)
        assertEquals(20, FastStartupRules.PREFETCH_MAX_ENTRIES)
        assertEquals(30 * 60 * 1000L, FastStartupRules.PREFETCH_MAX_TTL_MS)
    }

    // ---------------------------------------------------------------- expire= 파싱 / TTL

    @Test
    fun parseExpireMsReadsGooglevideoExpireParam() {
        assertEquals(nowSec * 1000L, FastStartupRules.parseExpireMs(url(nowSec)))
        assertEquals(nowSec * 1000L, FastStartupRules.parseExpireMs("https://x/videoplayback?expire=$nowSec"))
        assertNull(FastStartupRules.parseExpireMs("https://x/videoplayback?itag=137"))
        assertNull(FastStartupRules.parseExpireMs("https://x/videoplayback?expire=abc"))
        assertNull(FastStartupRules.parseExpireMs("https://x/videoplayback?expire=999"))
        assertNull(FastStartupRules.parseExpireMs(""))
        assertNull(FastStartupRules.parseExpireMs(null))
    }

    @Test
    fun ttlUsesExpireWithMarginAndCapsAt30Minutes() {
        // expire 없음 → 최대 30분
        assertEquals(1_800_000L, FastStartupRules.ttlForUrls(url(null), url(null, 140), now))
        assertEquals(1_800_000L, FastStartupRules.ttlForUrls(null, null, now))
        // 2시간 뒤 만료 → 최대 30분으로 제한
        assertEquals(1_800_000L, FastStartupRules.ttlForUrls(url(nowSec + 7200), null, now))
        // 10분 뒤 만료 → 10분 - 1분 여유 = 9분
        assertEquals(540_000L, FastStartupRules.ttlForUrls(url(nowSec + 600), null, now))
        // 영상/오디오 중 더 빨리 만료되는 쪽 기준
        assertEquals(
            340_000L,
            FastStartupRules.ttlForUrls(url(nowSec + 3600), url(nowSec + 400, 140), now)
        )
        // 1분 여유가 없거나 이미 만료 → 캐시하지 않음
        assertEquals(0L, FastStartupRules.ttlForUrls(url(nowSec + 30), null, now))
        assertEquals(0L, FastStartupRules.ttlForUrls(url(nowSec - 10), null, now))
    }

    // ---------------------------------------------------------------- 인메모리 프리페치 캐시

    @Test
    fun cachePutGetUsesExpireTtlAndExpiresCorrectly() {
        val ttl = StreamPrefetchCache.put(vid, 2160, success(url(nowSec + 600)), now)
        assertEquals(540_000L, ttl)
        assertEquals(1, StreamPrefetchCache.size(now))

        assertNotNull(StreamPrefetchCache.get(vid, 2160, now))
        assertNotNull(StreamPrefetchCache.get(vid, 2160, now + 539_999L))
        assertNull(StreamPrefetchCache.get(vid, 2160, now + 540_000L))
        assertEquals(0, StreamPrefetchCache.size(now + 540_000L))
    }

    @Test
    fun cacheWithoutExpireKeepsAtMost30Minutes() {
        val ttl = StreamPrefetchCache.put(vid, 2160, success(url(null), url(null, 140)), now)
        assertEquals(FastStartupRules.PREFETCH_MAX_TTL_MS, ttl)
        assertNotNull(StreamPrefetchCache.get(vid, 2160, now + FastStartupRules.PREFETCH_MAX_TTL_MS - 1))
        assertNull(StreamPrefetchCache.get(vid, 2160, now + FastStartupRules.PREFETCH_MAX_TTL_MS))
    }

    @Test
    fun cacheDoesNotStoreAlreadyExpiredStreamUrl() {
        val ttl = StreamPrefetchCache.put(vid, 2160, success(url(nowSec - 5), url(nowSec - 5, 140)), now)
        assertEquals(0L, ttl)
        assertNull(StreamPrefetchCache.get(vid, 2160, now))
        assertEquals(0, StreamPrefetchCache.size(now))
    }

    @Test
    fun cacheKeySeparatesMaxHeight() {
        assertTrue(StreamPrefetchCache.put(vid, 2160, success(), now) > 0L)
        assertNotNull(StreamPrefetchCache.get(vid, 2160, now))
        assertNull(StreamPrefetchCache.get(vid, 1080, now))

        assertTrue(StreamPrefetchCache.put(vid, 1080, success(), now) > 0L)
        assertNotNull(StreamPrefetchCache.get(vid, 1080, now))
        assertEquals(2, StreamPrefetchCache.size(now))
    }

    @Test
    fun cacheIsLruWithMax20Entries() {
        val ids = (0 until 20).map { "vid%08d".format(it) }
        ids.forEachIndexed { index, id ->
            assertTrue(StreamPrefetchCache.put(id, 2160, success(), now + index) > 0L)
        }
        assertEquals(20, StreamPrefetchCache.size(now))

        // 가장 오래 안 쓴 vid00000000 을 한 번 읽어 최근 사용으로 올립니다.
        assertNotNull(StreamPrefetchCache.get(ids[0], 2160, now + 100))
        assertTrue(StreamPrefetchCache.put("vid00000020", 2160, success(), now + 101) > 0L)

        assertEquals(20, StreamPrefetchCache.size(now + 101))
        // 이제 가장 오래 안 쓴 vid00000001 이 밀려나고, 방금 읽은 vid00000000 과 새 항목은 남습니다.
        assertNull(StreamPrefetchCache.get(ids[1], 2160, now + 102))
        assertNotNull(StreamPrefetchCache.get(ids[0], 2160, now + 102))
        assertNotNull(StreamPrefetchCache.get("vid00000020", 2160, now + 102))
        assertNotNull(StreamPrefetchCache.get(ids[19], 2160, now + 102))
    }

    @Test
    fun cacheInvalidateRemovesAllHeightsOfThatVideoOnly() {
        StreamPrefetchCache.put(vid, 2160, success(), now)
        StreamPrefetchCache.put(vid, 1080, success(), now)
        StreamPrefetchCache.put(vid2, 2160, success(), now)

        StreamPrefetchCache.invalidate(vid)
        assertNull(StreamPrefetchCache.get(vid, 2160, now))
        assertNull(StreamPrefetchCache.get(vid, 1080, now))
        assertNotNull(StreamPrefetchCache.get(vid2, 2160, now))

        // 잘못된 ID 는 아무것도 지우지 않고 캐시되지도 않습니다.
        StreamPrefetchCache.invalidate("nope")
        StreamPrefetchCache.invalidate("")
        assertNotNull(StreamPrefetchCache.get(vid2, 2160, now))
        assertEquals(0L, StreamPrefetchCache.put("bad", 2160, success(), now))
        assertNull(StreamPrefetchCache.get("bad", 2160, now))
    }

    @Test
    fun cachePurgesExpiredEntriesOnSize() {
        StreamPrefetchCache.put(vid, 2160, success(url(nowSec + 120), url(nowSec + 120, 140)), now)
        StreamPrefetchCache.put(vid2, 2160, success(url(nowSec + 3600), url(nowSec + 3600, 140)), now)
        assertEquals(2, StreamPrefetchCache.size(now))
        // 2분 뒤 첫 항목은 만료(1분 여유)됐고 두 번째는 살아 있습니다.
        assertEquals(1, StreamPrefetchCache.size(now + 61_000L))
        assertNull(StreamPrefetchCache.get(vid, 2160, now + 61_000L))
        assertNotNull(StreamPrefetchCache.get(vid2, 2160, now + 61_000L))
    }

    @Test
    fun progressiveSelectionUsesItsOwnUrlExpire() {
        val ttl = StreamPrefetchCache.put(vid, 2160, success(url(nowSec + 300), audioUrl = null), now)
        assertEquals(240_000L, ttl)
        val hit = StreamPrefetchCache.get(vid, 2160, now)
        assertNotNull(hit)
        assertTrue(hit!!.selection is StreamSelection.Progressive)
    }

    @Test
    fun webFallbackSelectionIsNeverCached() {
        val outcome = success().copy(selection = StreamSelection.WebFallback("NO_STREAM"))
        assertEquals(0L, StreamPrefetchCache.put(vid, 2160, outcome, now))
        assertNull(StreamPrefetchCache.get(vid, 2160, now))
    }

    // ---------------------------------------------------------------- 다음 영상 선택 / 목록 상위 ID

    @Test
    fun nextVideoIdReturnsOnlyValidNextId() {
        assertEquals(vid2, FastStartupRules.nextVideoId(listOf(vid, vid2), 0))
        assertEquals("", FastStartupRules.nextVideoId(listOf(vid, vid2), 1))
        assertEquals("", FastStartupRules.nextVideoId(listOf(vid, vid2), 5))
        assertEquals("", FastStartupRules.nextVideoId(listOf(vid, "short"), 0))
        assertEquals("", FastStartupRules.nextVideoId(listOf(vid, "   "), 0))
        assertEquals("", FastStartupRules.nextVideoId(emptyList(), 0))
    }

    @Test
    fun topVideoIdsFiltersDedupesAndCapsAtThree() {
        val ids = listOf(vid, "bad", vid, "  $vid2  ", vid3, vid4)
        assertEquals(listOf(vid, vid2, vid3), FastStartupRules.topVideoIds(ids))
        assertEquals(listOf(vid, vid2), FastStartupRules.topVideoIds(ids, 2))
        assertEquals(listOf(vid, vid2, vid3, vid4), FastStartupRules.topVideoIds(ids, 5))
        assertTrue(FastStartupRules.topVideoIds(ids, 0).isEmpty())
        assertTrue(FastStartupRules.topVideoIds(listOf("bad", ""), 3).isEmpty())
    }

    // ---------------------------------------------------------------- 진단 누출 없음

    @Test
    fun prefetchDiagnosticsTokenNeverLeaksUrlsOrSecrets() {
        val log = PlaybackDiagnostics(
            id = vid,
            stage = "0",
            status = PrivateResolveClient.STATUS_OK,
            prefetch = "HIT"
        ).toShortLog()
        assertTrue(log.contains("prefetch=HIT"))
        listOf(
            "googlevideo.com", "STREAM_SECRET", "AUDIO_SECRET", "https://", "expire=", "sig=",
            "server.example.com", "X-API-Key", "Cookie"
        ).forEach { secret ->
            assertFalse("leaked $secret in: $log", log.contains(secret))
        }
        // 알 수 없는 값은 none 으로만 남습니다.
        assertEquals("none", FastStartupRules.normalizePrefetchToken("HIT;Cookie=1 https://evil"))
        assertEquals("MISS", FastStartupRules.normalizePrefetchToken(" miss "))
        assertFalse(
            PlaybackDiagnostics(prefetch = "https://evil.com/?sig=SECRET").toShortLog()
                .contains("evil")
        )
        assertFalse(StreamPrefetchCache.get(vid, 2160, now) != null)
    }
}
