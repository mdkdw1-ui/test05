package com.dsa.test05

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.46: phoneStable 보수화 단위 테스트.
 * "audio 포함 전체 2MB 무-403 + READY 후 3초 무사고" 를 모두 만족해야 true,
 * 403 이 한 번이라도 나면 즉시 해제 → false.
 */
class PhoneStableRulesTest {

    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    private val kb = 1024L
    private val mb = 1024L * 1024L

    @Before
    fun setUp() {
        PlaybackDebugLog.clear()
    }

    @After
    fun tearDown() {
        PlaybackDebugLog.clear()
    }

    // ------------------------------------------------------------ 순수 판정 함수

    @Test
    fun videoOnlyTwoMegabytesIsNotStable() {
        // 기존(v1.45): video 만 2MB 넘으면 phoneStable → v1.46 은 false (audio 가 흐르지 않음)
        assertFalse(
            PhoneStableRules.judge(
                videoBytes = 2L * mb, audioBytes = 0L,
                readyAtMs = 1_000L, nowMs = 10_000L, saw403 = false
            )
        )
    }

    @Test
    fun audioIncludedTwoMegabytesButLessThanThreeSecondsAfterReadyIsNotStable() {
        val video = 3L * mb / 2L
        val audio = 512L * kb
        assertEquals(2L * mb, video + audio)
        assertFalse(
            PhoneStableRules.judge(video, audio, readyAtMs = 10_000L, nowMs = 12_999L, saw403 = false)
        )
        assertFalse(
            PhoneStableRules.judge(video, audio, readyAtMs = 10_000L, nowMs = 10_000L, saw403 = false)
        )
        // READY 전(readyAtMs < 0)은 false
        assertFalse(
            PhoneStableRules.judge(video, audio, readyAtMs = -1L, nowMs = 99_000L, saw403 = false)
        )
    }

    @Test
    fun allConditionsMetIsStable() {
        val video = 3L * mb / 2L
        val audio = 512L * kb
        assertTrue(PhoneStableRules.judge(video, audio, 10_000L, 13_000L, saw403 = false))
        // 정확히 2MB·정확히 3초 경계
        assertTrue(PhoneStableRules.judge(2L * mb - 1L, 1L, 10_000L, 13_000L, saw403 = false))
        // 1바이트 부족은 false
        assertFalse(PhoneStableRules.judge(2L * mb - 2L, 1L, 10_000L, 13_000L, saw403 = false))
    }

    @Test
    fun any403ImmediatelyReleases() {
        assertFalse(
            PhoneStableRules.judge(
                videoBytes = 3L * mb / 2L, audioBytes = 512L * kb,
                readyAtMs = 10_000L, nowMs = 99_000L, saw403 = true
            )
        )
    }

    @Test
    fun phoneStableConstantsMatchThreshold() {
        assertEquals(PhoneRangeDataSource.PHONE_STABLE_BYTES, PhoneStableRules.TOTAL_BYTES)
        assertEquals(2L * mb, PhoneStableRules.TOTAL_BYTES)
        assertEquals(3_000L, PhoneStableRules.HOLD_AFTER_READY_MS)
    }

    // ------------------------------------------------------------ 공유 모니터(상태)

    @Test
    fun monitorNeedsBothTracksTwoMegabytesAndThreeSecondsAfterReady() {
        val clock = FakeClock(1_000L)
        var stableCalls = 0
        val monitor = PhoneStabilityMonitor(
            videoId = "SWtPJ12345",
            separateAudio = true,
            clockMs = clock::read,
            onStable = { stableCalls++ }
        )
        // video 만 2MB (audio 0) + READY 후 3초 → 여전히 false
        monitor.onBytes("video", 2L * mb)
        monitor.onReady()
        clock.advance(3_000L)
        monitor.check()
        assertFalse(monitor.isStableNow())
        assertFalse(monitor.hasNotified())
        assertEquals(0, stableCalls)
        assertEquals(0L, monitor.audioBytes())

        // audio 가 흐르면 total ≥ 2MB + audio>0 + READY 후 3초 모두 충족 → stable
        monitor.onBytes("audio", 1_024L)
        assertTrue(monitor.hasNotified())
        assertTrue(monitor.isStableNow())
        assertEquals(1, stableCalls)
        val stableLine = PlaybackDebugLog.snapshot().single { it.contains("[PHONE_STABLE]") }
        assertTrue(stableLine, stableLine.contains("track=both"))
        assertTrue(stableLine, stableLine.contains("audio=") && stableLine.contains("video="))
        assertTrue(stableLine, stableLine.contains("saw403=0"))
        assertTrue(PlaybackDebugLog.isCoreEvent(stableLine))

        // 추가 바이트·재판정에도 1회만 통보
        monitor.onBytes("video", 1_024L)
        monitor.check()
        assertEquals(1, stableCalls)
    }

    @Test
    fun monitorWaitsThreeSecondsAfterReadyEvenWhenBytesAreEnough() {
        val clock = FakeClock(0L)
        var stableCalls = 0
        val monitor = PhoneStabilityMonitor(clockMs = clock::read, onStable = { stableCalls++ })
        monitor.onBytes("video", 3L * mb / 2L)
        monitor.onBytes("audio", 512L * kb)
        monitor.onReady() // t=0
        clock.now = 2_999L
        monitor.check()
        assertEquals(0, stableCalls)
        assertFalse(monitor.hasNotified())
        clock.now = 3_000L
        monitor.check()
        assertEquals(1, stableCalls)
        assertTrue(monitor.hasNotified())
    }

    @Test
    fun monitor403ReleasesImmediatelyAndNeverBecomesStableAgain() {
        val clock = FakeClock(0L)
        var stableCalls = 0
        val releases = ArrayList<Triple<String, String, Long>>()
        val monitor = PhoneStabilityMonitor(
            clockMs = clock::read,
            onStable = { stableCalls++ },
            on403Release = { tr, it, p -> releases.add(Triple(tr, it, p)) }
        )
        monitor.onBytes("video", 3L * mb / 2L)
        monitor.onBytes("audio", 512L * kb)
        monitor.onReady()
        clock.now = 3_000L
        monitor.check()
        assertTrue(monitor.hasNotified())
        assertEquals(1, stableCalls)

        // 403 관찰 → 즉시 해제
        monitor.on403("audio", "140", 524_288L)
        assertTrue(monitor.has403())
        assertFalse(monitor.isStableNow())
        assertFalse(monitor.hasNotified())
        assertEquals(1, releases.size)
        assertEquals(Triple("audio", "140", 524_288L), releases[0])

        // 이후 아무리 바이트가 흘러도 다시 stable 이 되지 않고 해제 통보도 1회만
        monitor.onBytes("video", 1L * mb)
        monitor.onBytes("audio", 1L * mb)
        clock.advance(10_000L)
        monitor.check()
        assertFalse(monitor.hasNotified())
        assertFalse(monitor.isStableNow())
        assertEquals(1, stableCalls)
        assertEquals(1, releases.size)
    }

    @Test
    fun monitor403BeforeStableBlocksStability() {
        val clock = FakeClock(0L)
        val monitor = PhoneStabilityMonitor(clockMs = clock::read)
        monitor.onReady()
        monitor.on403("audio", "140", 0L)
        monitor.onBytes("video", 3L * mb / 2L)
        monitor.onBytes("audio", 512L * kb)
        clock.now = 5_000L
        monitor.check()
        assertFalse(monitor.hasNotified())
        assertFalse(monitor.isStableNow())
        assertTrue(monitor.has403())
    }

    @Test
    fun progressiveSingleStreamCountsBytesForBothTracks() {
        val clock = FakeClock(0L)
        var stableCalls = 0
        val monitor = PhoneStabilityMonitor(
            separateAudio = false,
            clockMs = clock::read,
            onStable = { stableCalls++ }
        )
        monitor.onBytes("video", 2L * mb)
        monitor.onReady()
        clock.now = 2_999L
        monitor.check()
        assertEquals(0, stableCalls)
        clock.now = 3_000L
        monitor.check()
        assertEquals(1, stableCalls)
        assertEquals(2L * mb, monitor.videoBytes())
        assertEquals(2L * mb, monitor.audioBytes())
    }
}
