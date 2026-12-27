package com.dsa.test05

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.46: PHONE 403 복구 사다리(200~400ms 백오프 같은 크기 재시도 → 512k/256k/128k 축소 →
 * URL 재해석 폴백 → 최종 예외) · 재해석 예산(영상당 2회·호출당 1회) · 로그([RNG]/[RNG_RESOLVE]/[PHONE_RECOVER]) 단위 테스트.
 */
class RangeRetry403Test {

    private class FakeClock(var now: Long = 0L) {
        fun read(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    private val videoId = "SWtPJ12345"
    private val track = "audio"
    private val pos = 524_288L

    private val oldUrl =
        "https://rr1---sn-a.googlevideo.com/videoplayback?itag=140&sig=OLDSIG_1111&expire=1"
    private val newHostUrl =
        "https://rr5---sn-b.googlevideo.com/videoplayback?itag=140&sig=NEWSIG_9999&expire=2"

    @Before
    fun setUp() {
        PlaybackDebugLog.clear()
        PhoneRangeDataSource.resetProbe1M(videoId)
        PhoneRangeDataSource.resetProbe1M("SWtPJ12345X")
    }

    @After
    fun tearDown() {
        PlaybackDebugLog.clear()
    }

    // ------------------------------------------------------------ PROBE_1M 비활성화(v1.45 유지)

    @Test
    fun probe1MIsDisabledByDefaultInV146() {
        assertFalse(RangeRetryRules.PROBE_1M_ENABLED)
        assertFalse(
            RangeRetryRules.shouldRunProbe1M(
                RangeRetryRules.PROBE_1M_ENABLED, "video",
                "https://rr1---sn-x.googlevideo.com/videoplayback?x=1", videoId
            )
        )
    }

    @Test
    fun probe1MGuardsStillHoldWhenEnabled() {
        val url = "https://rr1---sn-x.googlevideo.com/videoplayback?x=1"
        assertTrue(RangeRetryRules.shouldRunProbe1M(true, "video", url, videoId))
        assertFalse(RangeRetryRules.shouldRunProbe1M(true, "audio", url, videoId))
        assertFalse(
            RangeRetryRules.shouldRunProbe1M(true, "video", "https://srv.example/private-proxy?video_id=abc", videoId)
        )
        assertFalse(RangeRetryRules.shouldRunProbe1M(true, "video", url, "  "))
    }

    @Test
    fun disabledProbeLogsOneSkippedLinePerVideoWithoutProbe() {
        // v1.46: 프로브는 네트워크·스레드 없이 영상당 1줄만 남깁니다.
        val ds = PhoneRangeDataSource("UA", emptyMap(), StreamSource.PHONE, "video", videoId, null)
        ds.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        ds.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        val probeLines = PlaybackDebugLog.snapshot().filter { it.contains("[PROBE_1M]") }
        assertEquals(1, probeLines.size)
        assertTrue(probeLines[0], probeLines[0].contains("skipped=disabled_v146"))
        assertFalse(probeLines[0], probeLines[0].contains("code="))

        // audio 트랙·프록시 URL 은 건너뛰기 로그조차 남기지 않습니다.
        val audio = PhoneRangeDataSource("UA", emptyMap(), StreamSource.PHONE, "audio", "SWtPJ12345X", null)
        audio.maybeProbe1M("https://rr1---sn-x.googlevideo.com/videoplayback?x=1")
        val proxied = PhoneRangeDataSource("UA", emptyMap(), StreamSource.SERVER, "video", "SWtPJ12345X", null)
        proxied.maybeProbe1M("https://srv.example/private-proxy?video_id=abc")
        assertEquals(1, PlaybackDebugLog.snapshot().count { it.contains("[PROBE_1M]") })
    }

    // ------------------------------------------------------------ 백오프·사다리 계획

    @Test
    fun backoffDelayIsBetween200And400WithJitter() {
        assertEquals(200L, RangeRetryRules.backoffDelayMs(0L))
        assertEquals(300L, RangeRetryRules.backoffDelayMs(100L))
        assertEquals(400L, RangeRetryRules.backoffDelayMs(200L))
        // 지터가 범위를 벗어나도 200~400ms 로 클램프됩니다.
        assertEquals(200L, RangeRetryRules.backoffDelayMs(-50L))
        assertEquals(400L, RangeRetryRules.backoffDelayMs(999L))
        for (i in 0 until 200) {
            val d = RangeRetryRules.defaultJitterMs()
            assertTrue("jitter=$d", d in 0..RangeRetryRules.BACKOFF_JITTER_SPAN_MS)
            val total = RangeRetryRules.backoffDelayMs(d)
            assertTrue("total=$total", total in RangeRetryRules.BACKOFF_MIN_MS..RangeRetryRules.BACKOFF_MAX_MS)
        }
    }

    @Test
    fun shrinkLadderHalvesFromCurrentSizeAndSkipsDuplicates() {
        // 현재 512KB → 512k 단계는 중복이라 건너뛰고 256k → 128k
        val from512 = RangeRetryRules.planChunkShrink(512L * 1024L)
        assertEquals(listOf("256k", "128k"), from512.map { it.label })
        assertEquals(listOf(262_144L, 131_072L), from512.map { it.chunkSize })
        assertTrue(from512.all { it.kind == RangeRetryRules.StepKind.SHRINK })

        // 현재 1MB → 512k → 256k → 128k 전체
        assertEquals(
            listOf("512k", "256k", "128k"),
            RangeRetryRules.planChunkShrink(1024L * 1024L).map { it.label }
        )
        // 현재 256KB → 128k 만
        assertEquals(listOf("128k"), RangeRetryRules.planChunkShrink(256L * 1024L).map { it.label })
        // 현재 128KB 이하 → 축소 단계 없음
        assertTrue(RangeRetryRules.planChunkShrink(128L * 1024L).isEmpty())
        assertTrue(RangeRetryRules.planChunkShrink(64L * 1024L).isEmpty())

        // 전체 계획: retry → 축소 → (가능하면) resolve
        assertEquals(
            listOf("retry", "256k", "128k", "resolve"),
            RangeRetryRules.recoveryPlan(512L * 1024L, canResolve = true).map { it.label }
        )
        assertEquals(
            listOf("retry", "512k", "256k", "128k", "resolve"),
            RangeRetryRules.recoveryPlan(1024L * 1024L, canResolve = true).map { it.label }
        )
        assertEquals(
            listOf("retry", "256k", "128k"),
            RangeRetryRules.recoveryPlan(512L * 1024L, canResolve = false).map { it.label }
        )
        assertEquals(128L * 1024L, RangeRetryRules.lastShrinkSize(512L * 1024L))
        assertEquals(128L * 1024L, RangeRetryRules.lastShrinkSize(256L * 1024L))
        assertEquals(128L * 1024L, RangeRetryRules.lastShrinkSize(128L * 1024L))
        // 기존 상수와 어긋나지 않아야 합니다(512KB 방어 / pos0 256KB).
        assertEquals(PhoneRangeDataSource.FALLBACK_CHUNK_SIZE, RangeRetryRules.RETRY_512K)
        assertEquals(PhoneRangeDataSource.INITIAL_POS0_CHUNK_SIZE, RangeRetryRules.RETRY_256K)
        assertEquals(128L * 1024L, RangeRetryRules.RETRY_128K)
    }

    // ------------------------------------------------------------ 필수 케이스 1: 403 → backoff/512k/256k → 128k 성공

    @Test
    fun recovery403BackoffThenLadder512k256k128kSucceeds() {
        val clock = FakeClock()
        val slept = ArrayList<Long>()
        val attempts = ArrayList<Triple<String, Long, String?>>() // label, size, urlOverride
        if (!oldUrl.contains("itag=140")) error("fixture")
        val start = 1024L * 1024L
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = start,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 100L }, // 200 + 100 = 300ms
            sleepMs = { ms -> slept.add(ms); clock.advance(ms) },
            attempt = { step, urlOverride ->
                attempts.add(Triple(step.label, step.chunkSize, urlOverride))
                clock.advance(40)
                if (step.label == "128k") {
                    RangeRetryRules.AttemptResult(true, 206, "gv:rr1")
                } else {
                    RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                }
            },
            resolve = { error("resolve must not be called when 128k succeeds") }
        )
        assertTrue(outcome.ok)
        assertEquals("128k", outcome.winningStep?.label)
        assertEquals(128L * 1024L, outcome.winningChunkSize)
        assertNull(outcome.winningUrl)
        assertNull(outcome.resolve)
        assertEquals(listOf(300L), slept)
        assertEquals(
            listOf(
                Triple("retry", 1024L * 1024L, null),
                Triple("512k", 512L * 1024L, null),
                Triple("256k", 256L * 1024L, null),
                Triple("128k", 128L * 1024L, null)
            ),
            attempts
        )
        assertEquals(listOf("retry", "512k", "256k", "128k"), outcome.attempts.map { it.step.label })
        assertEquals(listOf(403, 403, 403, 206), outcome.attempts.map { it.code })
        assertEquals(listOf(false, false, false, true), outcome.attempts.map { it.ok })
        assertEquals(listOf(1, 2, 3, 4), outcome.attempts.map { it.number })
        assertEquals(300L, outcome.attempts[0].backoffMs)
        assertEquals(0L, outcome.attempts[1].backoffMs)

        // 로그: [RNG] backoff, [RNG] 403recover(시도마다), [PHONE_RECOVER] 요약 1줄
        val lines = PlaybackDebugLog.snapshot()
        val backoff = lines.single { it.contains("[RNG] backoff ") }
        assertTrue(backoff, backoff.contains("track=audio"))
        assertTrue(backoff, backoff.contains("itag=140"))
        assertTrue(backoff, backoff.contains("pos=$pos"))
        assertTrue(backoff, backoff.contains("len=1048576"))
        assertTrue(backoff, backoff.contains("ms=300"))
        val tryLines = lines.filter { it.contains("[RNG] 403recover ") }
        assertEquals(4, tryLines.size)
        val last = tryLines.last()
        assertTrue(last, last.contains("n=4 step=128k"))
        assertTrue(last, last.contains("track=audio"))
        assertTrue(last, last.contains("itag=140"))
        assertTrue(last, last.contains("pos=$pos"))
        assertTrue(last, last.contains("len=131072"))
        assertTrue(last, last.contains("code=206"))
        assertTrue(last, last.contains("ok=1"))
        assertTrue(tryLines[0], tryLines[0].contains("step=retry") && tryLines[0].contains("backoffMs=300"))
        val recover = lines.single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("track=audio"))
        assertTrue(recover, recover.contains("itag=140"))
        assertTrue(recover, recover.contains("pos=$pos"))
        assertTrue(recover, recover.contains("step=128k"))
        assertTrue(recover, recover.contains("ok=1"))
        assertTrue(recover, recover.contains("totalResolv=0"))
        assertTrue(PlaybackDebugLog.isCoreEvent(recover))
        assertTrue(PlaybackDebugLog.isCoreEvent(tryLines[0]))
        // 원본 URL·서명 원문은 로그에 없습니다.
        for (l in lines) {
            assertFalse(l, l.contains("OLDSIG_1111"))
            assertFalse(l, l.contains("rr1---sn-a.googlevideo.com"))
            assertFalse(l, l.contains("videoplayback?"))
        }
    }

    @Test
    fun recoveryFrom512kSkipsDuplicate512kStep() {
        val clock = FakeClock()
        val seen = ArrayList<String>()
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = false,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, _ ->
                seen.add(step.label)
                clock.advance(10)
                if (step.label == "128k") RangeRetryRules.AttemptResult(true, 206, "gv:rr1")
                else RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            }
        )
        assertTrue(outcome.ok)
        assertEquals(listOf("retry", "256k", "128k"), seen)
        assertEquals(128L * 1024L, outcome.winningChunkSize)
    }

    @Test
    fun backoffSameSizeRetrySucceedsWithoutShrink() {
        val clock = FakeClock()
        var slept = -1L
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = false,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> slept = ms; clock.advance(ms) },
            attempt = { _, _ ->
                clock.advance(25)
                RangeRetryRules.AttemptResult(true, 206, "gv:rr1")
            }
        )
        assertTrue(outcome.ok)
        assertEquals("retry", outcome.winningStep?.label)
        assertEquals(512L * 1024L, outcome.winningChunkSize)
        assertEquals(200L, slept)
        assertEquals(1, outcome.attempts.size)
        assertEquals(200L, outcome.attempts.single().backoffMs)
        val line = PlaybackDebugLog.snapshot().single { it.contains("[RNG] 403recover ") }
        assertTrue(line, line.contains("step=retry") && line.contains("len=524288") && line.contains("ok=1"))
    }

    @Test
    fun recoveryStopsImmediatelyOnNon403() {
        val clock = FakeClock()
        var calls = 0
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { _, _ ->
                clock.advance(20)
                calls++
                RangeRetryRules.AttemptResult(false, 500, "gv:rr1")
            },
            resolve = { error("non-403 must stop before resolve") }
        )
        assertFalse(outcome.ok)
        assertEquals(1, calls)
        assertEquals(500, outcome.attempts.single().code)
        assertEquals(500, outcome.lastCode)
        val recover = PlaybackDebugLog.snapshot().single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("step=retry") && recover.contains("ok=0"))
    }

    @Test
    fun recoveryStopsWhenTotalTimeCapExceeded() {
        val clock = FakeClock()
        var calls = 0
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 1024L * 1024L,
            currentUrl = oldUrl,
            canResolve = false,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            maxTotalMs = 1_000L,
            attempt = { _, _ ->
                clock.advance(900)
                calls++
                RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            }
        )
        assertFalse(outcome.ok)
        // 1차(백오프 포함) ~1100ms 경과 → 이후 단계는 상한 초과로 중단
        assertEquals(1, calls)
        assertEquals(1, outcome.attempts.size)
    }

    @Test
    fun recoveryNeverExceedsAttemptCap() {
        val clock = FakeClock()
        var calls = 0
        var resolveCalls = 0
        RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 1024L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            maxTotalMs = Long.MAX_VALUE,
            maxAttempts = 3,
            attempt = { _, _ ->
                clock.advance(1)
                calls++
                RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            },
            resolve = { resolveCalls++; RangeRetryRules.ResolveResult(true, newHostUrl, 100, "itag", "OK") }
        )
        assertEquals(3, calls)
        assertEquals(0, resolveCalls)
    }

    // ------------------------------------------------------------ 필수 케이스 2: 128k 실패 → 재해석(resolve) 성공

    @Test
    fun resolveAfter128kFailureSucceedsWithNewUrlFromSamePos() {
        val clock = FakeClock()
        val attempts = ArrayList<Triple<String, Long, String?>>()
        val resolveRequests = ArrayList<RangeRetryRules.ResolveRequest>()
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, urlOverride ->
                attempts.add(Triple(step.label, step.chunkSize, urlOverride))
                clock.advance(30)
                if (step.label == "resolve") RangeRetryRules.AttemptResult(true, 206, "gv:rr5")
                else RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            },
            resolve = { req ->
                resolveRequests.add(req)
                clock.advance(820) // 재해석 소요 시간은 시도 상한에 포함하지 않음(별도 기록)
                RangeRetryRules.ResolveResult(true, newHostUrl, ms = 820, matchedBy = "itag", status = "OK", client = "MWEB")
            },
            totalResolv = { 1 },
            clientTag = "TVHTML5"
        )
        assertTrue(outcome.ok)
        assertEquals("resolve", outcome.winningStep?.label)
        assertEquals(128L * 1024L, outcome.winningChunkSize)
        assertEquals(newHostUrl, outcome.winningUrl)
        assertEquals(RangeRetryRules.StepKind.RESOLVE, outcome.winningStep?.kind)
        // 같은 pos·itag·track 으로 한 번만 재해석
        assertEquals(listOf(RangeRetryRules.ResolveRequest(videoId, track, "140", pos)), resolveRequests)
        assertEquals(
            listOf(
                Triple("retry", 512L * 1024L, null),
                Triple("256k", 256L * 1024L, null),
                Triple("128k", 128L * 1024L, null),
                Triple("resolve", 128L * 1024L, newHostUrl)
            ),
            attempts
        )
        val info = outcome.resolve
        assertTrue(info != null && info.ok)
        assertTrue(info!!.newHost)
        assertTrue(info.newSig)
        assertEquals(820L, info.ms)
        assertEquals("itag", info.matchedBy)
        assertEquals("OK", info.status)
        assertTrue(outcome.totalMs >= 30 * 4)

        val lines = PlaybackDebugLog.snapshot()
        val resolveLine = lines.single { it.contains("[RNG_RESOLVE]") }
        assertTrue(resolveLine, resolveLine.contains("track=audio"))
        assertTrue(resolveLine, resolveLine.contains("itag=140"))
        assertTrue(resolveLine, resolveLine.contains("ok=1"))
        assertTrue(resolveLine, resolveLine.contains("ms=820"))
        assertTrue(resolveLine, resolveLine.contains("newHost=1"))
        assertTrue(resolveLine, resolveLine.contains("newSig=1"))
        assertTrue(resolveLine, resolveLine.contains("match=itag"))
        assertTrue(resolveLine, resolveLine.contains("status=OK"))
        assertTrue(resolveLine, resolveLine.contains("c=MWEB"))
        assertTrue(PlaybackDebugLog.isCoreEvent(resolveLine))

        val recover = lines.single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("track=audio"))
        assertTrue(recover, recover.contains("itag=140"))
        assertTrue(recover, recover.contains("pos=$pos"))
        assertTrue(recover, recover.contains("step=resolve"))
        assertTrue(recover, recover.contains("ok=1"))
        assertTrue(recover, recover.contains("totalResolv=1"))
        assertTrue(recover, recover.contains("resolvMs=820"))
        assertTrue(recover, recover.contains("c=MWEB"))
        assertTrue(PlaybackDebugLog.isCoreEvent(recover))

        val finalTry = lines.filter { it.contains("[RNG] 403recover ") }.last()
        assertTrue(finalTry, finalTry.contains("step=resolve") && finalTry.contains("code=206") && finalTry.contains("ok=1"))

        // 서명 원문·전체 URL 금지
        for (l in lines) {
            assertFalse(l, l.contains("NEWSIG_9999"))
            assertFalse(l, l.contains("OLDSIG_1111"))
            assertFalse(l, l.contains("rr5---sn-b.googlevideo.com"))
            assertFalse(l, l.contains("videoplayback?"))
        }
    }

    @Test
    fun resolveTimeIsExcludedFromAttemptTimeCap() {
        val clock = FakeClock()
        var postAttempts = 0
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            maxTotalMs = 1_500L,
            attempt = { step, _ ->
                clock.advance(100)
                if (step.kind == RangeRetryRules.StepKind.RESOLVE) {
                    postAttempts++
                    RangeRetryRules.AttemptResult(true, 206, "gv:rr5")
                } else {
                    RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                }
            },
            resolve = {
                clock.advance(4_000)
                RangeRetryRules.ResolveResult(true, newHostUrl, ms = 4_000, matchedBy = "itag", status = "OK")
            }
        )
        // 재해석 4초가 시도 상한(1.5초)에 섮이지 않아 재해석 후 시도가 그대로 진행되야 합니다.
        assertTrue(outcome.ok)
        assertEquals(1, postAttempts)
        assertEquals("resolve", outcome.winningStep?.label)
        assertEquals(newHostUrl, outcome.winningUrl)
        // 벽시계 totalMs 은 재해석 시간을 포함합니다.
        assertTrue("totalMs=${outcome.totalMs}", outcome.totalMs >= 4_000L)
    }

    @Test
    fun resolveFlagsNewHostAndNewSigZeroWhenUnchanged() {
        val clock = FakeClock()
        val sameEverythingNewExpire =
            "https://rr1---sn-a.googlevideo.com/videoplayback?itag=140&sig=OLDSIG_1111&expire=9"
        RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 128L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, _ ->
                clock.advance(10)
                if (step.label == "resolve") RangeRetryRules.AttemptResult(true, 206, "gv:rr1")
                else RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            },
            resolve = { RangeRetryRules.ResolveResult(true, sameEverythingNewExpire, 500, "itag", "OK") }
        )
        val resolveLine = PlaybackDebugLog.snapshot().single { it.contains("[RNG_RESOLVE]") }
        assertTrue(resolveLine, resolveLine.contains("ok=1"))
        assertTrue(resolveLine, resolveLine.contains("newHost=0"))
        assertTrue(resolveLine, resolveLine.contains("newSig=0"))
        assertEquals("rr1---sn-a.googlevideo.com", RangeRetryRules.hostOf(oldUrl))
        assertFalse(RangeRetryRules.isNewSig(oldUrl, sameEverythingNewExpire))
        // 기존에 서명이 없던 URL 에 새 서명이 붙으면 newSig=1
        val noSig = "https://rr1---sn-a.googlevideo.com/videoplayback?itag=140"
        assertFalse(RangeRetryRules.hasSig(noSig))
        assertTrue(RangeRetryRules.hasSig(oldUrl))
        assertTrue(RangeRetryRules.isNewSig(noSig, oldUrl))
        assertFalse(RangeRetryRules.isNewSig(oldUrl, noSig))
    }

    // ------------------------------------------------------------ 필수 케이스 3: 재해석 실패/재해석 후 403 → 최종 실패(ExoPlayer 로 예외)

    @Test
    fun resolveFailureReturnsFailureForServerSwitch() {
        val clock = FakeClock()
        var resolveCalls = 0
        val attempts = ArrayList<String>()
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, _ ->
                attempts.add(step.label)
                clock.advance(10)
                RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
            },
            resolve = {
                resolveCalls++
                clock.advance(400)
                RangeRetryRules.ResolveResult(false, url = null, ms = 400, matchedBy = "none", status = "TIMEOUT")
            },
            totalResolv = { 1 }
        )
        assertFalse(outcome.ok)
        assertNull(outcome.winningStep)
        assertNull(outcome.winningUrl)
        assertEquals(403, outcome.lastCode)
        assertEquals(1, resolveCalls)
        // 재해석 실패 시 새 URL 시도 없음
        assertEquals(listOf("retry", "256k", "128k"), attempts)
        assertTrue(outcome.resolve != null && !outcome.resolve!!.ok)
        val lines = PlaybackDebugLog.snapshot()
        val resolveLine = lines.single { it.contains("[RNG_RESOLVE]") }
        assertTrue(resolveLine, resolveLine.contains("ok=0") && resolveLine.contains("status=TIMEOUT"))
        val recover = lines.single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("step=resolve") && recover.contains("ok=0") && recover.contains("totalResolv=1"))
        assertEquals(1, lines.count { it.contains("[PHONE_RECOVER]") })
    }

    @Test
    fun resolveSuccessButNewUrlAlso403ReturnsFailureWithSingleResolve() {
        val clock = FakeClock()
        var resolveCalls = 0
        val attempts = ArrayList<String>()
        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, urlOverride ->
                attempts.add(step.label)
                clock.advance(10)
                if (step.label == "resolve") {
                    assertEquals(newHostUrl, urlOverride)
                }
                RangeRetryRules.AttemptResult(false, 403, "gv:rr5")
            },
            resolve = {
                resolveCalls++
                clock.advance(300)
                RangeRetryRules.ResolveResult(true, newHostUrl, 300, "itag", "OK")
            },
            totalResolv = { 1 }
        )
        assertFalse(outcome.ok)
        assertNull(outcome.winningUrl)
        assertEquals(403, outcome.lastCode)
        // 한 호출당 재해석 1회 — 재해석 후 403 이어도 다시 재해석하지 않습니다.
        assertEquals(1, resolveCalls)
        assertEquals(listOf("retry", "256k", "128k", "resolve"), attempts)
        val lines = PlaybackDebugLog.snapshot()
        assertEquals(1, lines.count { it.contains("[RNG_RESOLVE]") })
        val recover = lines.single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("step=resolve") && recover.contains("ok=0") && recover.contains("totalResolv=1"))
    }

    // ------------------------------------------------------------ 재해석 예산: 영상당 최대 2회 · 호출당 최대 1회

    @Test
    fun resolveBudgetAllowsTwoPerVideoAndPipelineUsesOnePerCall() {
        val clock = FakeClock()
        val budget = PhoneResolveBudget(RangeRetryRules.MAX_RESOLVE_PER_VIDEO)
        assertEquals(2, RangeRetryRules.MAX_RESOLVE_PER_VIDEO)
        assertEquals(1, RangeRetryRules.MAX_RESOLVE_PER_CALL)
        var totalResolveCalls = 0

        fun oneCall(): RangeRetryRules.Outcome {
            var resolveCallsThisCall = 0
            var postAttemptsThisCall = 0
            val outcome = RangeRetryRules.run(
                videoId = videoId, track = track, pos = pos,
                currentChunkSize = 512L * 1024L,
                currentUrl = oldUrl,
                canResolve = budget.canResolve(),
                clockMs = clock::read,
                jitterMs = { 0L },
                sleepMs = { ms -> clock.advance(ms) },
                attempt = { step, _ ->
                    clock.advance(10)
                    // 재해석 URL 도 403 → 한 호출에서 두 번 재해석하고 싶어도 1회로 끝나야 합니다.
                    if (step.kind == RangeRetryRules.StepKind.RESOLVE) postAttemptsThisCall++
                    RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                },
                resolve = {
                    totalResolveCalls++
                    resolveCallsThisCall++
                    if (budget.consumeResolve()) {
                        clock.advance(100)
                        RangeRetryRules.ResolveResult(true, newHostUrl, 100, "itag", "OK")
                    } else {
                        RangeRetryRules.ResolveResult(false, ms = 0, status = "BUDGET")
                    }
                },
                totalResolv = { budget.resolveCount() }
            )
            assertTrue("per call resolve must be at most 1 (was $resolveCallsThisCall)", resolveCallsThisCall <= 1)
            assertTrue("per call post-resolve attempt must be at most 1", postAttemptsThisCall <= 1)
            return outcome
        }

        // 1회 호출: 재해석 1회 사용
        assertFalse(oneCall().ok)
        assertEquals(1, totalResolveCalls)
        assertEquals(1, budget.resolveCount())
        assertTrue(budget.canResolve())
        // 2회 호출: 영상당 두 번째 재해석 사용
        assertFalse(oneCall().ok)
        assertEquals(2, totalResolveCalls)
        assertEquals(2, budget.resolveCount())
        assertFalse(budget.canResolve())
        assertEquals(0, budget.remaining())
        // 3회 호출: 예산 소진 → 재해석 단계 없음([RNG_RESOLVE] 추가 없음)
        val before = PlaybackDebugLog.snapshot().count { it.contains("[RNG_RESOLVE]") }
        assertFalse(oneCall().ok)
        assertEquals(2, totalResolveCalls)
        assertEquals(before, PlaybackDebugLog.snapshot().count { it.contains("[RNG_RESOLVE]") })
        val recoverLines = PlaybackDebugLog.snapshot().filter { it.contains("[PHONE_RECOVER]") }
        assertEquals(3, recoverLines.size)
        assertTrue(recoverLines.last(), recoverLines.last().contains("totalResolv=2"))
        assertFalse(budget.consumeResolve())
    }

    @Test
    fun resolveBudgetConsumeAndRemaining() {
        val budget = PhoneResolveBudget(2)
        assertTrue(budget.canResolve())
        assertEquals(2, budget.remaining())
        assertTrue(budget.consumeResolve())
        assertTrue(budget.canResolve())
        assertTrue(budget.consumeResolve())
        assertFalse(budget.canResolve())
        assertEquals(0, budget.remaining())
        assertFalse(budget.consumeResolve())
        assertEquals(2, budget.resolveCount())
    }

    @Test
    fun recoveryHooksStoreStickyUrlPerTrack() {
        val hooks = PhoneRecoveryHooks()
        assertNull(hooks.stickyUrl("audio"))
        hooks.putStickyUrl("audio", newHostUrl)
        assertEquals(newHostUrl, hooks.stickyUrl("audio"))
        // audio 의 새 URL 이 video 트랙 sticky 에 영향을 주지 않습니다.
        assertNull(hooks.stickyUrl("video"))
        hooks.putStickyUrl("audio", "  ")
        assertEquals(newHostUrl, hooks.stickyUrl("audio"))
        hooks.clearStickyUrls()
        assertNull(hooks.stickyUrl("audio"))
    }

    // ------------------------------------------------------------ 재해석 URL 매칭(itag → 트랙)

    private fun mergedSelection(): StreamSelection.Merged = StreamSelection.Merged(
        videoUrl = "https://rr1---sn-a.googlevideo.com/videoplayback?itag=137&sig=V1",
        audioUrl = "https://rr1---sn-a.googlevideo.com/videoplayback?itag=140&sig=A1",
        height = 1080, qualityLabel = "1080p", videoCodec = "avc1", audioCodec = "mp4a",
        qualities = listOf(QualityOption(1080, "1080p")), autoHeight = 1080, autoLabel = "1080p"
    )

    @Test
    fun pickResolvedUrlMatchesItagFirstThenTrack() {
        val sel = mergedSelection()
        val audioByItag = RangeRetryRules.pickResolvedUrl(sel, "audio", "140")
        assertEquals(sel.audioUrl, audioByItag?.url)
        assertEquals("itag", audioByItag?.matchedBy)
        val videoByItag = RangeRetryRules.pickResolvedUrl(sel, "video", "137")
        assertEquals(sel.videoUrl, videoByItag?.url)
        // itag 이 바뀌었으면 같은 트랙으로 대체
        val audioByTrack = RangeRetryRules.pickResolvedUrl(sel, "audio", "251")
        assertEquals(sel.audioUrl, audioByTrack?.url)
        assertEquals("track", audioByTrack?.matchedBy)
        val videoByTrack = RangeRetryRules.pickResolvedUrl(sel, "video", "?")
        assertEquals(sel.videoUrl, videoByTrack?.url)
        assertEquals("track", videoByTrack?.matchedBy)

        val prog = StreamSelection.Progressive(
            url = "https://rr2---sn-c.googlevideo.com/videoplayback?itag=18&sig=P1",
            height = 360, qualityLabel = "360p", codec = "mp4v",
            qualities = listOf(QualityOption(360, "360p")), autoHeight = 360, autoLabel = "360p"
        )
        assertEquals(prog.url, RangeRetryRules.pickResolvedUrl(prog, "progressive", "18")?.url)
        assertEquals(prog.url, RangeRetryRules.pickResolvedUrl(prog, "video", "?")?.url)

        assertNull(RangeRetryRules.pickResolvedUrl(StreamSelection.WebFallback("NO_PLAIN_URL"), "audio", "140"))
        assertNull(RangeRetryRules.pickResolvedUrl(null, "audio", "140"))
    }

    @Test
    fun itagAndHostHelpersHandleMissingParts() {
        assertEquals("140", RangeRetryRules.itagOf(oldUrl))
        assertEquals("?", RangeRetryRules.itagOf("https://rr1---sn-a.googlevideo.com/videoplayback"))
        assertEquals("?", RangeRetryRules.itagOf(""))
        assertEquals("?", RangeRetryRules.itagOf(null))
        assertEquals("rr1---sn-a.googlevideo.com", RangeRetryRules.hostOf(oldUrl))
        assertEquals("", RangeRetryRules.hostOf("not a url"))
        assertEquals("gv:rr1", PlaybackDebugLog.hostTagOf(oldUrl))
        assertEquals("gv:rr5", PlaybackDebugLog.hostTagOf(newHostUrl))
    }

    // ------------------------------------------------------------ 로그 포맷·핵심 로그 태그

    @Test
    fun recoverLogLinesHaveRequiredFieldsAndAreCoreEvents() {
        val info = RangeRetryRules.ResolveInfo(true, 820L, true, true, "itag", "OK")
        val resolveMsg = RangeRetryRules.resolveLogMessage(info, "audio", "140")
        assertTrue(resolveMsg, resolveMsg.contains("track=audio"))
        assertTrue(resolveMsg, resolveMsg.contains("itag=140"))
        assertTrue(resolveMsg, resolveMsg.contains("ok=1"))
        assertTrue(resolveMsg, resolveMsg.contains("ms=820"))
        assertTrue(resolveMsg, resolveMsg.contains("newHost=1"))
        assertTrue(resolveMsg, resolveMsg.contains("newSig=1"))

        val attempt = RangeRetryRules.Attempt(
            2, RangeRetryRules.Step("256k", RangeRetryRules.RETRY_256K, RangeRetryRules.StepKind.SHRINK),
            false, 403, "gv:rr1", 48L, 0L
        )
        val msg = RangeRetryRules.attemptLogMessage(attempt, "audio", "140", 524_288L)
        assertTrue(msg, msg.startsWith("403recover n=2 step=256k"))
        assertTrue(msg, msg.contains("track=audio"))
        assertTrue(msg, msg.contains("itag=140"))
        assertTrue(msg, msg.contains("pos=524288"))
        assertTrue(msg, msg.contains("len=262144"))
        assertTrue(msg, msg.contains("code=403"))
        assertTrue(msg, msg.contains("host=gv:rr1"))
        assertTrue(msg, msg.contains("ms=48"))
        assertTrue(msg, msg.contains("ok=0"))

        val summary = RangeRetryRules.recoverSummaryMessage("audio", "140", 524_288L, "128k", true, 1460L, 1, 820L, "TVHTML5")
        assertTrue(summary, summary.contains("track=audio"))
        assertTrue(summary, summary.contains("itag=140"))
        assertTrue(summary, summary.contains("pos=524288"))
        assertTrue(summary, summary.contains("step=128k"))
        assertTrue(summary, summary.contains("ok=1"))
        assertTrue(summary, summary.contains("ms=1460"))
        assertTrue(summary, summary.contains("totalResolv=1"))
        assertTrue(summary, summary.contains("c=TVHTML5"))

        // [RNG], [RNG_RESOLVE], [PHONE_RECOVER] 모두 핵심 로그(CORE_TAGS)에 포함됩니다.
        assertTrue(PlaybackDebugLog.CORE_TAGS.contains("RNG"))
        assertTrue(PlaybackDebugLog.CORE_TAGS.contains("RNG_RESOLVE"))
        assertTrue(PlaybackDebugLog.CORE_TAGS.contains("PHONE_RECOVER"))
        PlaybackDebugLog.add("RNG", msg)
        PlaybackDebugLog.add("RNG_RESOLVE", resolveMsg)
        PlaybackDebugLog.add("PHONE_RECOVER", summary)
        val lines = PlaybackDebugLog.snapshot()
        assertEquals(3, lines.size)
        assertTrue(lines[0], lines[0].contains("[RNG]"))
        assertTrue(lines[1], lines[1].contains("[RNG_RESOLVE]"))
        assertTrue(lines[2], lines[2].contains("[PHONE_RECOVER]"))
        for (l in lines) assertTrue(l, PlaybackDebugLog.isCoreEvent(l))
    }

    // ------------------------------------------------------------ v1.47 code=-2 예외명 로그

    @Test
    fun v147CodeMinus2AttemptLogsShortExceptionNameWithoutUrlOrIp() {
        val clock = FakeClock()
        val ex = java.net.SocketTimeoutException("connect failed https://1.2.3.4/videoplayback?token=SECRET")
        val errTag = RangeRetryRules.errorTagOf(ex)
        assertEquals("SocketTimeoutException", errTag)
        assertTrue(errTag.length <= 24)
        assertFalse(errTag.contains("1.2.3.4"))
        assertFalse(errTag.contains("https"))

        val outcome = RangeRetryRules.run(
            videoId = videoId, track = track, pos = pos,
            currentChunkSize = 512L * 1024L,
            currentUrl = oldUrl,
            canResolve = true,
            clockMs = clock::read,
            jitterMs = { 0L },
            sleepMs = { ms -> clock.advance(ms) },
            attempt = { step, _ ->
                clock.advance(30)
                if (step.kind == RangeRetryRules.StepKind.RESOLVE) {
                    // v1.46 실기기 관찰과 같은 지점: 재해석된 새 호스트 시도에서 HTTP 코드 없이 예외(code=-2).
                    RangeRetryRules.AttemptResult(false, -2, "gv:rr2", errTag)
                } else {
                    RangeRetryRules.AttemptResult(false, 403, "gv:rr1")
                }
            },
            resolve = {
                clock.advance(200)
                RangeRetryRules.ResolveResult(true, newHostUrl, 200, "itag", "OK", client = "MWEB")
            },
            clientTag = "TVHTML5"
        )
        assertFalse(outcome.ok)
        assertEquals(-2, outcome.lastCode)
        val line = PlaybackDebugLog.snapshot().last { it.contains("[RNG] 403recover ") }
        assertTrue(line, line.contains("step=resolve"))
        assertTrue(line, line.contains("code=-2"))
        assertTrue(line, line.contains("err=SocketTimeoutException"))
        assertTrue(line, line.contains("host=gv:rr2"))
        // 예외 메시지·URL·IP·토큰은 절대 로그에 남지 않습니다.
        assertFalse(line, line.contains("1.2.3.4"))
        assertFalse(line, line.contains("https"))
        assertFalse(line, line.contains("SECRET"))
        assertFalse(line, line.contains("token="))
        val recover = PlaybackDebugLog.snapshot().single { it.contains("[PHONE_RECOVER]") }
        assertTrue(recover, recover.contains("c=MWEB"))
    }

    @Test
    fun v147ErrorTagOfCoversCommonNetworkExceptionsAndCapsAt24Chars() {
        assertEquals("UnknownHostException", RangeRetryRules.errorTagOf(java.net.UnknownHostException("1.2.3.4")))
        assertEquals("SSLException", RangeRetryRules.errorTagOf(javax.net.ssl.SSLException("handshake")))
        assertEquals("IOException", RangeRetryRules.errorTagOf(java.io.IOException("TOO_MANY_REDIRECTS")))
        val longName = RangeRetryRules.errorTagOf(UnusuallyLongNamedNetworkFailureException("x"))
        assertEquals(24, longName.length)
        assertEquals("UnusuallyLongNamedNetwor", longName)
        assertEquals("", RangeRetryRules.errorTagOf(null))

        val attempt = RangeRetryRules.Attempt(
            1, RangeRetryRules.Step("resolve", RangeRetryRules.RETRY_128K, RangeRetryRules.StepKind.RESOLVE),
            false, -2, "gv:rr2", 469L, 0L, "UnknownHostException"
        )
        val msg = RangeRetryRules.attemptLogMessage(attempt, "video", "136", 26437456L)
        assertTrue(msg, msg.contains("code=-2 err=UnknownHostException"))
    }
}

private class UnusuallyLongNamedNetworkFailureException(message: String) : Exception(message)
