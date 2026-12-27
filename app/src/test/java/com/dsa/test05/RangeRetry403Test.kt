package com.dsa.test05

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.45: [PROBE_1M] 기본 OFF · 다음 청크 403 재시도 사다리(512KB → 256KB → 대체 호스트) 단위 테스트.
 */
class RangeRetry403Test {

    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    @Before
    fun setUp() {
        PlaybackDebugLog.clear()
        PhoneRangeDataSource.resetProbe1M("SWtPJ12345")
        PhoneRangeDataSource.resetProbe1M("SWtPJ12345X")
    }

    @After
    fun tearDown() {
        PlaybackDebugLog.clear()
    }

    // ------------------------------------------------------------ PROBE_1M 비활성화

    @Test
    fun probe1MIsDisabledByDefaultInV145() {
        assertFalse(RangeRetryRules.PROBE_1M_ENABLED)
        assertFalse(
            RangeRetryRules.shouldRunProbe1M(
                RangeRetryRules.PROBE_1M_ENABLED, "video",
                "https://rr1---sn-x.googlevideo.com/videoplayback?x=1", "SWtPJ12345"
            )
        )
    }

    @Test
    fun probe1MGuardsStillHoldWhenEnabled() {
        val url = "https://rr1---sn-x.googlevideo.com/videoplayback?x=1"
        assertTrue(RangeRetryRules.shouldRunProbe1M(true, "video", url, "SWtPJ12345"))
        assertFalse(RangeRetryRules.shouldRunProbe1M(true, "audio", url, "SWtPJ12345"))
        assertFalse(
            RangeRetryRules.shouldRunProbe1M(true, "video", "https://srv.example/private-proxy?video_id=abc", "SWtPJ12345")
        )
        assertFalse(RangeRetryRules.shouldRunProbe1M(true, "video", url, "  "))
    }

    @Test
    fun disabledProbeLogsOneSkippedLinePerVideoWithoutProbe() {
        // v1.45: 프로브는 네트워크·스레드 없이 영상당 1줄만 남깁니다.
        val ds = PhoneRangeDataSource("UA", emptyMap(), StreamSource.PHONE, "video", "SWtPJ12345", null)
        ds.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        ds.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        val probeLines = PlaybackDebugLog.snapshot().filter { it.contains("[PROBE_1M]") }
        assertEquals(1, probeLines.size)
        assertTrue(probeLines[0], probeLines[0].contains("skipped=disabled_v145"))
        assertFalse(probeLines[0], probeLines[0].contains("code="))

        // audio 트랙·프록시 URL 은 건너뛰기 로그조차 남기지 않습니다.
        val audio = PhoneRangeDataSource("UA", emptyMap(), StreamSource.PHONE, "audio", "SWtPJ12345X", null)
        audio.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        val proxied = PhoneRangeDataSource("UA", emptyMap(), StreamSource.SERVER, "video", "SWtPJ12345X", null)
        proxied.maybeProbe1M("https://srv.example/private-proxy?video_id=abc")
        assertEquals(1, PlaybackDebugLog.snapshot().count { it.contains("[PROBE_1M]") })
    }

    // ------------------------------------------------------------ 403 재시도 사다리 계획

    @Test
    fun retryPlanIs512Then256ThenAltHost() {
        val noAlt = RangeRetryRules.plan(hasAltUrl = false)
        assertEquals(listOf("512k", "256k"), noAlt.map { it.label })
        assertEquals(listOf(524_288L, 262_144L), noAlt.map { it.chunkSize })
        assertTrue(noAlt.none { it.altHost })

        val withAlt = RangeRetryRules.plan(hasAltUrl = true)
        assertEquals(listOf("512k", "256k", "althost"), withAlt.map { it.label })
        assertEquals(listOf(524_288L, 262_144L, 262_144L), withAlt.map { it.chunkSize })
        assertEquals(listOf(false, false, true), withAlt.map { it.altHost })
        assertTrue(withAlt.size <= RangeRetryRules.MAX_403_ATTEMPTS)
        // 기존 상수와 어긋나지 않아야 합니다(512KB 방어 / pos0 256KB).
        assertEquals(PhoneRangeDataSource.FALLBACK_CHUNK_SIZE, RangeRetryRules.RETRY_512K)
        assertEquals(PhoneRangeDataSource.INITIAL_POS0_CHUNK_SIZE, RangeRetryRules.RETRY_256K)
        assertEquals(3, RangeRetryRules.MAX_403_ATTEMPTS)
    }

    @Test
    fun retrySucceedsAt512KbOnFirstAttempt() {
        val clock = FakeClock()
        val seen = ArrayList<String>()
        val outcome = RangeRetryRules.run(
            hasAltUrl = false,
            clockMs = clock::read,
            attempt = { step ->
                seen.add(step.label)
                clock.advance(55)
                RangeRetryRules.AttemptResult(true, 206, "gv:rr1")
            }
        )
        assertTrue(outcome.ok)
        assertEquals("512k", outcome.winningStep?.label)
        assertEquals(listOf("512k"), seen)
        val a = outcome.attempts.single()
        assertEquals(1, a.number)
        assertEquals(206, a.code)
        assertEquals(55L, a.ms)
        assertEquals("gv:rr1", a.hostTag)
    }

    @Test
    fun retryEscalates403To256KbThenAltHost() {
        val clock = FakeClock()
        val seen = ArrayList<Triple<String, Long, Boolean>>() // label, size, altHost
        val logged = ArrayList<RangeRetryRules.Attempt>()
        val outcome = RangeRetryRules.run(
            hasAltUrl = true,
            clockMs = clock::read,
            attempt = { step ->
                seen.add(Triple(step.label, step.chunkSize, step.altHost))
                when (step.label) {
                    "512k" -> {
                        clock.advance(61)
                        RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                    }
                    "256k" -> {
                        clock.advance(48)
                        RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                    }
                    else -> {
                        clock.advance(90)
                        RangeRetryRules.AttemptResult(true, 206, "gv:rr5")
                    }
                }
            },
            onAttempt = { logged.add(it) }
        )
        assertTrue(outcome.ok)
        assertEquals("althost", outcome.winningStep?.label)
        assertEquals(
            listOf(
                Triple("512k", 524_288L, false),
                Triple("256k", 262_144L, false),
                Triple("althost", 262_144L, true)
            ),
            seen
        )
        assertEquals(3, outcome.attempts.size)
        assertEquals(listOf(403, 403, 206), outcome.attempts.map { it.code })
        assertEquals(listOf(false, false, true), outcome.attempts.map { it.ok })
        assertEquals(listOf(61L, 48L, 90L), outcome.attempts.map { it.ms })
        assertEquals(listOf("gv:rr1", "gv:rr1", "gv:rr5"), outcome.attempts.map { it.hostTag })
        assertEquals(listOf(1, 2, 3), outcome.attempts.map { it.number })
        // 각 시도는 onAttempt 로 순서대로 통보됩니다(로그 줄 기록용).
        assertEquals(outcome.attempts, logged)
    }

    @Test
    fun retryStopsAfter256KbWhenNoAltHost() {
        val clock = FakeClock()
        val outcome = RangeRetryRules.run(
            hasAltUrl = false,
            clockMs = clock::read,
            attempt = { step ->
                clock.advance(30)
                RangeRetryRules.AttemptResult(false, 403, "gv:rr2")
            }
        )
        assertFalse(outcome.ok)
        assertNull(outcome.winningStep)
        assertEquals(listOf("512k", "256k"), outcome.attempts.map { it.step.label })
    }

    @Test
    fun retryStopsImmediatelyOnNon403() {
        val clock = FakeClock()
        var calls = 0
        val outcome = RangeRetryRules.run(
            hasAltUrl = true,
            clockMs = clock::read,
            attempt = { _ ->
                clock.advance(20)
                calls++
                RangeRetryRules.AttemptResult(false, 500, "gv:rr1")
            }
        )
        assertFalse(outcome.ok)
        assertEquals(1, calls)
        assertEquals(500, outcome.attempts.single().code)
    }

    @Test
    fun retryStopsWhenTotalTimeCapExceeded() {
        val clock = FakeClock()
        var calls = 0
        val outcome = RangeRetryRules.run(
            hasAltUrl = true,
            maxTotalMs = 1_000L,
            clockMs = clock::read,
            attempt = { _ ->
                clock.advance(900)
                calls++
                RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            }
        )
        assertFalse(outcome.ok)
        // 1차 900ms(누적 900 ≤ 1000) → 2차 900ms(시작 전 누적 900 ≤ 1000) → 3차 전 누적 1800 > 1000 → 중단
        assertEquals(2, calls)
        assertEquals(2, outcome.attempts.size)
    }

    @Test
    fun retryNeverExceedsAttemptCap() {
        val clock = FakeClock()
        var calls = 0
        RangeRetryRules.run(
            hasAltUrl = true,
            maxTotalMs = Long.MAX_VALUE,
            clockMs = clock::read,
            attempt = { _ ->
                clock.advance(1)
                calls++
                RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            }
        )
        assertEquals(RangeRetryRules.MAX_403_ATTEMPTS, calls)
    }

    // ------------------------------------------------------------ 대체 호스트 URL 선택

    @Test
    fun altHostUrlIsPickedOnlyWhenHostDiffers() {
        val rr1 = "https://rr1---sn-a.googlevideo.com/videoplayback?x=1"
        val rr5 = "https://rr5---sn-b.googlevideo.com/videoplayback?x=1"
        val proxy = "https://srv.example/private-proxy?video_id=abc"
        // 명시 대체 URL(다른 호스트) 우선
        assertEquals(proxy, RangeRetryRules.pickAltUrl(proxy, rr5, rr1))
        // 명시 대체 URL 이 실패 호스트와 같은 호스트면 무시 → 직전 성공 URL(다른 호스트)
        assertEquals(rr5, RangeRetryRules.pickAltUrl(rr1, rr5, rr1))
        // 둘 다 같은 호스트면 대체 호스트 없음
        assertNull(RangeRetryRules.pickAltUrl(rr1, rr1, rr1))
        assertNull(RangeRetryRules.pickAltUrl(null, null, rr1))
        assertNull(RangeRetryRules.pickAltUrl("  ", "", rr1))
        assertEquals("rr1---sn-a.googlevideo.com", RangeRetryRules.hostOf(rr1))
        assertEquals("", RangeRetryRules.hostOf("not a url"))
    }

    // ------------------------------------------------------------ 재시도 로그

    @Test
    fun retryLogLineHasCodeLenHostMsAndOk() {
        val a = RangeRetryRules.Attempt(
            2,
            RangeRetryRules.Step("256k", RangeRetryRules.RETRY_256K, false),
            false, 403, "gv:rr1", 48L
        )
        val msg = RangeRetryRules.attemptLogMessage(a, "video", 524_288L)
        assertTrue(msg, msg.startsWith("retry403 n=2 step=256k"))
        assertTrue(msg, msg.contains("track=video"))
        assertTrue(msg, msg.contains("pos=524288"))
        assertTrue(msg, msg.contains("len=262144"))
        assertTrue(msg, msg.contains("code=403"))
        assertTrue(msg, msg.contains("host=gv:rr1"))
        assertTrue(msg, msg.contains("ms=48"))
        assertTrue(msg, msg.contains("ok=0"))
        // [RNG] 태그로 남기므로 핵심 로그(core)에도 포함됩니다.
        PlaybackDebugLog.add("RNG", msg)
        val line = PlaybackDebugLog.snapshot().single()
        assertTrue(line, line.contains("[RNG]"))
        assertTrue(PlaybackDebugLog.isCoreEvent(line))
    }
}
