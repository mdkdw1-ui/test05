package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PlaybackRouteCacheTest {

    private val vid = "dQw4w9WgXcQ"
    private val vid2 = "abc_-123XYZ"
    private val hour = 60L * 60L * 1000L
    private val ttl = PlaybackRouteRules.ENTRY_TTL_MS
    private val failMs = PlaybackRouteRules.SRV_PROXY_FAIL_MS

    private var now = 1_800_000_000_000L
    private lateinit var backend: InMemoryRoutePrefsBackend
    private lateinit var cache: PlaybackRouteCache

    @Before
    fun setUp() {
        now = 1_800_000_000_000L
        backend = InMemoryRoutePrefsBackend()
        cache = PlaybackRouteCache(backend) { now }
    }

    private fun id(n: Int): String {
        // 11자 유효 영상 ID (dQw4w9Wg + 3자리 숫자)
        return "dQw4w9Wg" + n.toString().padStart(3, '0').takeLast(3)
    }

    // ---------------------------------------------------------------- 규칙 상수 · netKey

    @Test
    fun constantsMatchSpec() {
        assertEquals("playback_route_prefs", PlaybackRouteRules.PREFS_NAME)
        assertEquals(24L * 60L * 60L * 1000L, PlaybackRouteRules.ENTRY_TTL_MS)
        assertEquals(10L * 60L * 1000L, PlaybackRouteRules.SRV_PROXY_FAIL_MS)
        assertEquals(100, PlaybackRouteRules.MAX_ENTRIES)
    }

    @Test
    fun netKeyOfClassifiesTransports() {
        assertEquals("wifi", PlaybackRouteRules.netKeyOf(hasWifi = true, hasEthernet = false, hasCellular = true))
        assertEquals("eth", PlaybackRouteRules.netKeyOf(hasWifi = false, hasEthernet = true, hasCellular = false))
        assertEquals("cell", PlaybackRouteRules.netKeyOf(hasWifi = false, hasEthernet = false, hasCellular = true))
        assertEquals("other", PlaybackRouteRules.netKeyOf(hasWifi = false, hasEthernet = false, hasCellular = false))
        // 알 수 없는 netKey 는 other 로 정규화
        assertEquals("other", PlaybackRouteRules.normalizeNetKey("5g"))
        assertEquals("other", PlaybackRouteRules.normalizeNetKey(null))
        assertEquals("wifi", PlaybackRouteRules.normalizeNetKey(" WIFI "))
    }

    @Test
    fun buildKeyAndParseKeyRoundTripAndValidateVideoId() {
        val key = PlaybackRouteRules.buildKey("wifi", vid)
        assertEquals("wifi|$vid", key)
        assertEquals("wifi" to vid, PlaybackRouteRules.parseKey(key))
        assertEquals("other|$vid", PlaybackRouteRules.buildKey("bogus", vid))
        assertNull(PlaybackRouteRules.buildKey("wifi", "short"))
        assertNull(PlaybackRouteRules.buildKey("wifi", ""))
        assertNull(PlaybackRouteRules.buildKey("wifi", null))
        assertNull(PlaybackRouteRules.parseKey("nopipe"))
        assertNull(PlaybackRouteRules.parseKey("wifi|bad"))
        assertNull(PlaybackRouteRules.parseKey(null))
    }

    @Test
    fun dnsFamilyTagClassifiesFirstFamilyAndDualStack() {
        assertEquals("v6", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = true, hasV6 = true, hasV4 = false))
        assertEquals("v4", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = false, hasV6 = false, hasV4 = true))
        assertEquals("v6/dual", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = true, hasV6 = true, hasV4 = true))
        assertEquals("v4/dual", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = false, hasV6 = true, hasV4 = true))
        assertEquals("err", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = false, hasV6 = false, hasV4 = false))
        assertEquals("err", PlaybackRouteRules.dnsFamilyTag(firstIsV6 = true, hasV6 = true, hasV4 = true, isError = true))
    }

    // ---------------------------------------------------------------- TTL 24h

    @Test
    fun proxyOnlyLivesForTtlThenExpires() {
        cache.markProxyOnly("wifi", vid)
        assertTrue(cache.isProxyOnly("wifi", vid))

        now += ttl - 1
        assertTrue(cache.isProxyOnly("wifi", vid))

        now += 1
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertEquals(0, cache.size())
        // 만료 후 저장소에서도 사라져 접근 시 정리됩니다.
        val reloaded = PlaybackRouteCache(backend) { now }
        assertFalse(reloaded.isProxyOnly("wifi", vid))
    }

    @Test
    fun phoneStableLivesForTtlThenExpires() {
        cache.markPhoneStable("cell", vid)
        assertTrue(cache.isPhoneStable("cell", vid))

        now += ttl - 1
        assertTrue(cache.isPhoneStable("cell", vid))

        now += 1
        assertFalse(cache.isPhoneStable("cell", vid))
        assertEquals(0, cache.size())
    }

    @Test
    fun srvProxyFailedIsMemoryOnlyForTenMinutes() {
        cache.noteProxyFailed("wifi", vid)
        assertTrue(cache.isSrvProxyFailed("wifi", vid))

        now += failMs - 1
        assertTrue(cache.isSrvProxyFailed("wifi", vid))

        now += 1
        assertFalse(cache.isSrvProxyFailed("wifi", vid))

        // 메모리 전용: 새 인스턴스(프로세스 재시작)에서는 사라져 있습니다.
        cache.noteProxyFailed("wifi", vid2)
        assertTrue(cache.isSrvProxyFailed("wifi", vid2))
        val reloaded = PlaybackRouteCache(backend) { now }
        assertFalse(reloaded.isSrvProxyFailed("wifi", vid2))
    }

    @Test
    fun srvProxyFailedDoesNotPersistToBackend() {
        cache.markProxyOnly("wifi", vid)
        cache.noteProxyFailed("wifi", vid)
        // 실패 시 키 자체가 삭제되고 메모리 플래그만 남습니다(영속 저장 없음).
        assertNull(backend.stored)
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertTrue(cache.isSrvProxyFailed("wifi", vid))
    }

    // ---------------------------------------------------------------- netKey|videoId 분리

    @Test
    fun keysAreIsolatedByNetKeyAndVideoId() {
        cache.markProxyOnly("wifi", vid)
        cache.markPhoneStable("cell", vid)
        cache.markPhoneStable("wifi", vid2)

        assertTrue(cache.isProxyOnly("wifi", vid))
        assertFalse(cache.isProxyOnly("cell", vid))
        assertFalse(cache.isProxyOnly("wifi", vid2))

        assertTrue(cache.isPhoneStable("cell", vid))
        assertFalse(cache.isPhoneStable("wifi", vid))
        assertFalse(cache.isPhoneStable("cell", vid2))

        assertTrue(cache.isPhoneStable("wifi", vid2))
        assertFalse(cache.isProxyOnly("wifi", vid2))

        // 같은 영상이라도 netKey 가 다르면 proxy 실패 플래그도 별개
        cache.noteProxyFailed("wifi", vid)
        assertTrue(cache.isSrvProxyFailed("wifi", vid))
        assertFalse(cache.isSrvProxyFailed("cell", vid))
        assertFalse(cache.isSrvProxyFailed("wifi", vid2))

        // wifi|vid 키는 삭제됐지만 cell|vid 의 phoneStable 은 유지
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertTrue(cache.isPhoneStable("cell", vid))
    }

    @Test
    fun invalidVideoIdIsIgnored() {
        cache.markProxyOnly("wifi", "bad")
        cache.markPhoneStable("wifi", "")
        cache.noteProxyFailed("wifi", "short")
        assertEquals(0, cache.size())
        assertFalse(cache.isProxyOnly("wifi", "bad"))
        assertFalse(cache.isPhoneStable("wifi", ""))
        assertFalse(cache.isSrvProxyFailed("wifi", "short"))
    }

    // ---------------------------------------------------------------- LRU 100

    @Test
    fun lruEvictsLeastRecentlyUsedBeyond100() {
        val first = id(0)
        val second = id(1)
        cache.markPhoneStable("wifi", first)
        cache.markPhoneStable("wifi", second)
        for (i in 2 until PlaybackRouteRules.MAX_ENTRIES) {
            now += 1
            cache.markPhoneStable("wifi", id(i))
        }
        assertEquals(100, cache.size())

        // 가장 오래 안 쓴 first 를 최근 사용으로 올리면 second 가 밀려납니다.
        now += 1
        assertTrue(cache.isPhoneStable("wifi", first))
        now += 1
        cache.markPhoneStable("wifi", id(100))

        assertEquals(100, cache.size())
        assertFalse(cache.isPhoneStable("wifi", second))
        assertTrue(cache.isPhoneStable("wifi", first))
        assertTrue(cache.isPhoneStable("wifi", id(100)))
        // LRU 순서의 맨 앞은 가장 오래 안 쓴 항목
        assertEquals(100, cache.keysInLruOrder().size)
        assertFalse(cache.keysInLruOrder().contains("wifi|$second"))
    }

    @Test
    fun lruOrderSurvivesReloadFromBackend() {
        for (i in 0 until 100) {
            now += 1
            cache.markPhoneStable("wifi", id(i))
        }
        val second = id(1)
        val reloaded = PlaybackRouteCache(backend) { now }
        assertEquals(100, reloaded.size())
        assertTrue(reloaded.isPhoneStable("wifi", id(0)))

        now += 1
        reloaded.markPhoneStable("wifi", id(200))
        // reload 후에도 lastUsed 순서가 유지되어 가장 오래된 id(1)가 밀려납니다.
        assertFalse(reloaded.isPhoneStable("wifi", second))
        assertEquals(100, reloaded.size())
    }

    // ---------------------------------------------------------------- 실패/재시도 삭제

    @Test
    fun noteProxyFailedDeletesKeyImmediately() {
        cache.markProxyOnly("wifi", vid)
        cache.markPhoneStable("wifi", vid)
        assertNotNull(backend.stored)

        cache.noteProxyFailed("wifi", vid)
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertFalse(cache.isPhoneStable("wifi", vid))
        assertEquals(0, cache.size())
        assertNull(backend.stored)
        assertTrue(cache.isSrvProxyFailed("wifi", vid))
    }

    @Test
    fun clearKeyOnManualRetryDeletesPersistedEntryAndFailureFlag() {
        cache.markProxyOnly("wifi", vid)
        cache.markPhoneStable("wifi", vid)
        cache.noteProxyFailed("wifi", vid2)
        cache.markPhoneStable("cell", vid)

        cache.clearKey("wifi", vid)
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertFalse(cache.isPhoneStable("wifi", vid))
        assertNull(backend.stored?.takeIf { it.contains("wifi|$vid") })

        cache.clearKey("wifi", vid2)
        assertFalse(cache.isSrvProxyFailed("wifi", vid2))

        // 다른 키는 유지됩니다.
        assertTrue(cache.isPhoneStable("cell", vid))
    }

    // ---------------------------------------------------------------- phoneStable 해제

    @Test
    fun releasePhoneStableClearsOnlyThatFlagAndRemovesEmptyKey() {
        cache.markPhoneStable("wifi", vid)
        assertTrue(cache.isPhoneStable("wifi", vid))

        assertTrue(cache.releasePhoneStable("wifi", vid))
        assertFalse(cache.isPhoneStable("wifi", vid))
        assertEquals(0, cache.size())
        assertNull(backend.stored)
        // 이미 없는 항목은 false
        assertFalse(cache.releasePhoneStable("wifi", vid))

        // proxyOnly 가 함께 있으면 phoneStable 만 지우고 proxyOnly 는 유지
        cache.markProxyOnly("wifi", vid)
        cache.markPhoneStable("wifi", vid)
        assertTrue(cache.releasePhoneStable("wifi", vid))
        assertFalse(cache.isPhoneStable("wifi", vid))
        assertTrue(cache.isProxyOnly("wifi", vid))
        assertEquals(1, cache.size())

        // 다른 키의 phoneStable 은 그대로
        cache.markPhoneStable("cell", vid)
        cache.releasePhoneStable("wifi", vid)
        assertTrue(cache.isPhoneStable("cell", vid))
    }

    // ---------------------------------------------------------------- 영속 저장/재로드 · 분리

    @Test
    fun persistedEntriesReloadWithFreshClock() {
        cache.markProxyOnly("wifi", vid)
        cache.markPhoneStable("cell", vid2)
        assertNotNull(backend.stored)

        val reloaded = PlaybackRouteCache(backend) { now }
        assertTrue(reloaded.isProxyOnly("wifi", vid))
        assertTrue(reloaded.isPhoneStable("cell", vid2))
        assertEquals(2, reloaded.size())

        // 24h 경과 후에는 재로드해도 만료
        now += ttl
        val expired = PlaybackRouteCache(backend) { now }
        assertFalse(expired.isProxyOnly("wifi", vid))
        assertFalse(expired.isPhoneStable("cell", vid2))
        assertEquals(0, expired.size())
    }

    @Test
    fun corruptBackendDataDoesNotCrashAndStartsEmpty() {
        backend.write("{not json")
        val reloaded = PlaybackRouteCache(backend) { now }
        assertEquals(0, reloaded.size())
        reloaded.markPhoneStable("wifi", vid)
        assertTrue(reloaded.isPhoneStable("wifi", vid))
    }

    @Test
    fun clearAllRemovesEntriesAndMemoryFlags() {
        cache.markProxyOnly("wifi", vid)
        cache.noteProxyFailed("wifi", vid2)
        cache.clearAll()
        assertEquals(0, cache.size())
        assertFalse(cache.isProxyOnly("wifi", vid))
        assertFalse(cache.isSrvProxyFailed("wifi", vid2))
        assertNull(backend.stored)
    }

    // ---------------------------------------------------------------- 모듈 분리 확인

    @Test
    fun prefsNameIsDedicatedAndSeparateFromBackupAndServerPrefs() {
        assertEquals("playback_route_prefs", PlaybackRouteRules.PREFS_NAME)
        assertTrue(PlaybackRouteRules.PREFS_NAME != ServerResolverStore.PREFS_NAME)
        // 저장 JSON 키는 netKey|videoId 뿐이며 URL·토큰·쿠키 문자열이 들어가지 않습니다.
        cache.markProxyOnly("wifi", vid)
        val stored = backend.stored.orEmpty()
        assertTrue(stored.contains("wifi|$vid"))
        listOf("http", "://", "Cookie", "SAPISID", "token", "private-proxy").forEach {
            assertFalse("stored json leaked $it", stored.contains(it))
        }
    }
}
