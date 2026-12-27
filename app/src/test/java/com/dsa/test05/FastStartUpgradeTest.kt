package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.48: TVHTML5/MWEB 360p(itag=18) 즉시 재생(fast-start) → 서버 720p+ 자동 업그레이드 단위 테스트.
 * ① TVHTML5 360p itag=18 fast-start 채택
 * ② SERVER 720p 도착 시 현재 posMs·isPlaying 보존 업그레이드
 * ③ 영상 변경·세대 변경 후 지연된 업그레이드 무시
 * ④ 360p 403 시 MWEB 360p 회전 재해석 / WEB_CREATOR HD / SERVER 폴백
 * ⑤ [PHONE_FAST]·[UPGRADE] 핵심 로그 포함
 */
class FastStartUpgradeTest {

    private val videoId = "SWtPJfS9xdY"
    private val otherVideoId = "2DZSwANTM3s"
    private val cookie = "SID=SID_SECRET_VALUE; SAPISID=SAPISID_SECRET_VALUE_1234567890; HSID=HSID_SECRET"
    private val nowSec = 1_700_000_000L

    @Before
    fun setUp() {
        StreamPrefetchCache.clear()
        PlaybackDebugLog.clear()
    }

    @After
    fun tearDown() {
        PlaybackDebugLog.clear()
    }

    // ---------------------------------------------------------------- 헬퍼

    private class FakeClock(var now: Long = 1_000_000L) {
        fun read(): Long = now
    }

    private class FakeFetcher(
        private val clock: FakeClock,
        private val responder: (clientName: String, callIndex: Int) -> Pair<ServerHttpResult, Long>
    ) : PhoneInnerTubeFetcher {
        val calls = ArrayList<String>()
        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): ServerHttpResult {
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            val idx = calls.size
            calls.add(name)
            val (result, advance) = responder(name, idx)
            clock.now += advance
            return result
        }
    }

    private fun format(
        itag: Int,
        mime: String,
        url: String = "",
        bitrate: Int = 0,
        height: Int = 0,
        width: Int = 0,
        qualityLabel: String = ""
    ): JSONObject = JSONObject().apply {
        put("itag", itag)
        put("url", url)
        put("signatureCipher", "")
        put("cipher", "")
        put("mimeType", mime)
        put("bitrate", bitrate)
        put("width", width)
        put("height", height)
        put("fps", 30)
        put("qualityLabel", qualityLabel)
        put("audioQuality", "")
        put("audioSampleRate", if (mime.startsWith("audio/")) "48000" else "")
        put("contentLength", "1000000")
        put("approxDurationMs", "60000")
    }

    private fun video(itag: Int, height: Int, url: String): JSONObject = format(
        itag = itag,
        mime = "video/mp4; codecs=\"avc1.640028\"",
        url = url,
        bitrate = height * 1000,
        height = height,
        width = height * 16 / 9,
        qualityLabel = "${height}p"
    )

    private fun audio(itag: Int = 140, url: String = "https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET_140"): JSONObject =
        format(
            itag = itag,
            mime = "audio/mp4; codecs=\"mp4a.40.2\"",
            url = url,
            bitrate = 128_000,
            height = 0,
            width = 0,
            qualityLabel = ""
        )

    private fun playerJson(formats: List<JSONObject>, adaptive: List<JSONObject>): String = JSONObject().apply {
        put("playabilityStatus", JSONObject().put("status", "OK").put("reason", ""))
        put("videoDetails", JSONObject().put("videoId", videoId).put("title", "t"))
        put(
            "streamingData",
            JSONObject().apply {
                put("formats", JSONArray().apply { formats.forEach { put(it) } })
                put("adaptiveFormats", JSONArray().apply { adaptive.forEach { put(it) } })
            }
        )
    }.toString()

    /** TVHTML5/MWEB 가 HTTP 200 으로 내려주는 itag=18 progressive 360p 단일 파일. */
    private fun fast360Json(): String = playerJson(
        formats = listOf(
            video(18, 360, "https://rr1.googlevideo.com/videoplayback?itag=18&sig=FAST_SECRET_18")
        ),
        adaptive = emptyList()
    )

    private fun hd720MergedJson(): String = playerJson(
        formats = emptyList(),
        adaptive = listOf(
            video(136, 720, "https://rr1.googlevideo.com/videoplayback?itag=136&sig=VIDEO_SECRET_136"),
            audio(140)
        )
    )

    private fun noFormatsJson(): String = playerJson(formats = emptyList(), adaptive = emptyList())

    private fun ok(body: String, advanceMs: Long = 100L): Pair<ServerHttpResult, Long> =
        ServerHttpResult(statusCode = 200, body = body) to advanceMs

    private fun forbidPair(advanceMs: Long = 30L): Pair<ServerHttpResult, Long> =
        ServerHttpResult(statusCode = 403, body = "forbidden") to advanceMs

    // ---------------------------------------------------------------- ① TVHTML5 360p itag=18 fast-start

    @Test
    fun fastStartAdoptsTvhtml5Itag18At360pBeforeWebCreator720() {
        // 1) sequential: TVHTML5 가 200 + itag=18 360p 만 줘도 HD 미달로 버리지 않고 fast-start 로 채택합니다.
        val clock1 = FakeClock()
        val fetcher1 = FakeFetcher(clock1) { _, _ -> ok(fast360Json(), 100L) }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher1,
            clock = clock1::read,
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val ok = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(ok.fastStart)
        assertEquals(360, ok.height)
        assertEquals("360p", ok.qualityLabel)
        assertEquals(PhoneInnerTubeResolver.KIND_PROGRESSIVE, ok.kind)
        assertEquals("TVHTML5", ok.client)
        assertEquals(StreamSource.PHONE_FAST, ok.selection.source)
        val sel = ok.selection as StreamSelection.Progressive
        assertEquals(360, sel.height)
        assertTrue(sel.url.contains("itag=18"))
        assertEquals(setOf("User-Agent", "Origin", "Referer"), ok.httpHeaders.keys)
        assertEquals("OK_360p_100ms", PhoneInnerTubeResolver.diagToken(ok))
        // 1순위 TVHTML5 하나로 바로 채택되므로 요청은 1회뿐입니다.
        assertEquals(listOf("TVHTML5"), fetcher1.calls)

        // 2) 실제 앱 경로(parallel=true): 아래 후보 WEB_CREATOR 가 720p 로 먼저 성공해도
        //    기본 fast-start 모드에서는 1순위 TVHTML5 360p 로 먼저 재생을 시작합니다.
        val clock2 = FakeClock()
        val fetcher2 = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            if (name == "TVHTML5") {
                Thread.sleep(80L)
                ServerHttpResult(statusCode = 200, body = fast360Json())
            } else {
                Thread.sleep(5L)
                ServerHttpResult(statusCode = 200, body = hd720MergedJson())
            }
        }
        val parallel = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher2,
            clock = clock2::read,
            parallel = true,
            fastStart360 = true
        )
        assertTrue(parallel is PhoneInnerTubeOutcome.Success)
        val p = parallel as PhoneInnerTubeOutcome.Success
        assertTrue(p.fastStart)
        assertEquals("TVHTML5", p.client)
        assertEquals(360, p.height)
        assertEquals(StreamSource.PHONE_FAST, p.selection.source)

        // 3) fastStart360=false(기존 호출·테스트)에서는 360p 뿐이면 그대로 LOW_RES_ONLY 로 버립니다.
        val clock3 = FakeClock()
        val fetcher3 = FakeFetcher(clock3) { _, _ -> ok(fast360Json(), 50L) }
        val legacy = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher3,
            clock = clock3::read
        )
        assertTrue(legacy is PhoneInnerTubeOutcome.Failure)
        assertEquals("LOW_RES_ONLY", (legacy as PhoneInnerTubeOutcome.Failure).status)

        // 4) 같은 TVHTML5 가 720p HD 평문을 주면 fast-start 가 아니라 기존 HD(PHONE) 를 채택합니다.
        val clock4 = FakeClock()
        val fetcher4 = FakeFetcher(clock4) { _, _ -> ok(hd720MergedJson(), 90L) }
        val hd = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher4,
            clock = clock4::read,
            fastStart360 = true
        )
        assertTrue(hd is PhoneInnerTubeOutcome.Success)
        val h = hd as PhoneInnerTubeOutcome.Success
        assertFalse(h.fastStart)
        assertEquals(720, h.height)
        assertEquals(StreamSource.PHONE, h.selection.source)
    }

    // ---------------------------------------------------------------- ② SERVER 720p 업그레이드(pos·isPlaying 보존)

    @Test
    fun server720UpgradePreservesPositionAndPlayingState() {
        val ctx = FastStartUpgradeRules.Context(
            videoId = videoId,
            generation = 4,
            source = StreamSource.PHONE_FAST,
            height = 360,
            playWhenReady = true,
            ended = false
        )
        val offer = FastStartUpgradeRules.UpgradeOffer(
            videoId = videoId,
            generation = 4,
            targetSource = StreamSource.SERVER,
            targetHeight = 720
        )
        val decision = FastStartUpgradeRules.decideUpgrade(ctx, offer, posMs = 123_456L, elapsedMs = 8_400L)
        assertTrue(decision is FastStartUpgradeRules.Decision.Apply)
        val apply = decision as FastStartUpgradeRules.Decision.Apply
        assertEquals(123_456L, apply.posMs)
        assertTrue(apply.keepPlaying)
        assertEquals(360, apply.fromHeight)
        assertEquals(720, apply.toHeight)
        assertEquals(8_400L, apply.elapsedMs)
        assertEquals("360->720 posMs=123456 ms=8400", FastStartUpgradeRules.upgradeLogMessage(360, 720, 123_456L, 8_400L))

        // 버퍼링 등으로 isPlaying=false 여도 사용자가 일시정지하지 않았으면(playWhenReady=true) 업그레이드하고 재생 의사를 보존합니다.
        val buffering = FastStartUpgradeRules.decideUpgrade(ctx, offer, posMs = 0L, elapsedMs = 0L)
        assertTrue((buffering as FastStartUpgradeRules.Decision.Apply).keepPlaying)

        // 사용자가 일시정지(playWhenReady=false) 또는 종료(ended=true)했으면 업그레이드하지 않습니다.
        val paused = FastStartUpgradeRules.decideUpgrade(ctx.copy(playWhenReady = false), offer, posMs = 5_000L, elapsedMs = 9_000L)
        assertEquals(FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_PAUSED), paused)
        val ended = FastStartUpgradeRules.decideUpgrade(ctx.copy(ended = true), offer, posMs = 5_000L, elapsedMs = 9_000L)
        assertEquals(FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_ENDED), ended)

        // 이미 HD(SERVER/PHONE) 이거나, 720p 미만 후보·서버가 아닌 후보는 교체하지 않습니다.
        assertEquals(
            FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_NOT_FAST_START),
            FastStartUpgradeRules.decideUpgrade(ctx.copy(source = StreamSource.SERVER, height = 360), offer, 0L, 0L)
        )
        assertEquals(
            FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_BELOW_HD),
            FastStartUpgradeRules.decideUpgrade(ctx, offer.copy(targetHeight = 480), 0L, 0L)
        )
        assertEquals(
            FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_NOT_SERVER),
            FastStartUpgradeRules.decideUpgrade(ctx, offer.copy(targetSource = StreamSource.CAPTURED), 0L, 0L)
        )
        assertEquals(
            FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_NO_GAIN),
            FastStartUpgradeRules.decideUpgrade(ctx.copy(height = 720), offer.copy(targetHeight = 720), 0L, 0L)
        )
    }

    // ---------------------------------------------------------------- ③ 영상 변경·세대 변경 후 지연 업그레이드 무시

    @Test
    fun lateUpgradeIgnoredAfterVideoChangeOrStaleGeneration() {
        val ctx = FastStartUpgradeRules.Context(
            videoId = videoId,
            generation = 7,
            source = StreamSource.PHONE_FAST,
            height = 360,
            playWhenReady = true,
            ended = false
        )
        val offer = FastStartUpgradeRules.UpgradeOffer(
            videoId = videoId,
            generation = 7,
            targetSource = StreamSource.SERVER,
            targetHeight = 720
        )

        // 다른 영상으로 넘어간 뒤 이전 영상의 720p 가 늦게 도착 → 무시.
        val changed = FastStartUpgradeRules.decideUpgrade(
            ctx.copy(videoId = otherVideoId), offer, posMs = 30_000L, elapsedMs = 12_000L
        )
        assertEquals(FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_VIDEO_CHANGED), changed)

        // 같은 영상이라도 다시 로드/다시 시도로 세대가 바뀐 뒤 도착 → 무시.
        val stale = FastStartUpgradeRules.decideUpgrade(
            ctx.copy(generation = 8), offer, posMs = 30_000L, elapsedMs = 12_000L
        )
        assertEquals(FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_STALE_GENERATION), stale)

        // 반대로 늦게 온 offer 쪽 세대가 낡아도 무시.
        val staleOffer = FastStartUpgradeRules.decideUpgrade(
            ctx, offer.copy(generation = 6), posMs = 30_000L, elapsedMs = 12_000L
        )
        assertEquals(FastStartUpgradeRules.Decision.Ignore(FastStartUpgradeRules.REASON_STALE_GENERATION), staleOffer)

        // 같은 영상·세대면 정상 적용.
        val applied = FastStartUpgradeRules.decideUpgrade(ctx, offer, posMs = 30_000L, elapsedMs = 12_000L)
        assertTrue(applied is FastStartUpgradeRules.Decision.Apply)
        assertEquals(30_000L, (applied as FastStartUpgradeRules.Decision.Apply).posMs)
    }

    // ---------------------------------------------------------------- ④ 360p 403 폴백

    @Test
    fun fastStart403FallsBackToMweb360ThenWebCreatorHd() {
        // (a) TVHTML5 360p 가 403 → 내부 복구 재해석은 TVHTML5 를 제외하고 MWEB 360p 로 회전합니다.
        val clock1 = FakeClock()
        val fetcher1 = FakeFetcher(clock1) { name, _ ->
            when (name) {
                "TVHTML5" -> forbidPair(30L)
                "MWEB" -> ok(fast360Json(), 120L)
                else -> forbidPair(30L)
            }
        }
        val mweb = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            preferHeight = 360,
            nowSec = nowSec,
            fetcher = fetcher1,
            clock = clock1::read,
            excludeClients = setOf("TVHTML5"),
            fastStart360 = true
        )
        assertTrue(mweb is PhoneInnerTubeOutcome.Success)
        val m = mweb as PhoneInnerTubeOutcome.Success
        assertTrue(m.fastStart)
        assertEquals("MWEB", m.client)
        assertEquals(360, m.height)
        assertEquals(StreamSource.PHONE_FAST, m.selection.source)
        // 제외된 TVHTML5 는 다시 호출하지 않습니다.
        assertFalse(fetcher1.calls.contains("TVHTML5"))
        assertEquals("MWEB", fetcher1.calls.first())

        // (b) TVHTML5·MWEB 모두 403 이고 WEB 은 빈 응답(NO_FMT 계열) → WEB_CREATOR 720p HD 로 폴백합니다.
        val clock2 = FakeClock()
        val fetcher2 = FakeFetcher(clock2) { name, _ ->
            when (name) {
                "WEB" -> ok(noFormatsJson(), 40L)
                "WEB_CREATOR" -> ok(hd720MergedJson(), 150L)
                else -> forbidPair(30L)
            }
        }
        val creator = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher2,
            clock = clock2::read,
            fastStart360 = true
        )
        assertTrue(creator is PhoneInnerTubeOutcome.Success)
        val c = creator as PhoneInnerTubeOutcome.Success
        assertFalse(c.fastStart)
        assertEquals("WEB_CREATOR", c.client)
        assertEquals(720, c.height)
        assertEquals(StreamSource.PHONE, c.selection.source)
        assertEquals(listOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR"), fetcher2.calls)

        // (c) 모두 403 → Failure(HTTP_ERR). 앱은 이때 SERVER warm(또는 웹 추출) 로 폴백합니다.
        val clock3 = FakeClock()
        val fetcher3 = FakeFetcher(clock3) { _, _ -> forbidPair(30L) }
        val failed = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher3,
            clock = clock3::read,
            fastStart360 = true
        )
        assertTrue(failed is PhoneInnerTubeOutcome.Failure)
        assertEquals("HTTP_ERR", (failed as PhoneInnerTubeOutcome.Failure).status)
        val failLog = FastStartUpgradeRules.fastStartFailLogMessage(videoId, "TVHTML5", 360, 403, "server", 12_345L)
        assertTrue(failLog, failLog.contains("ok=0"))
        assertTrue(failLog, failLog.contains("code=403"))
        assertTrue(failLog, failLog.contains("route=server"))
        assertTrue(failLog, failLog.contains("h=360"))
        assertTrue(failLog, failLog.contains("itag=18"))
        assertTrue(failLog, PlaybackDebugLog.isCoreEvent("[12:00:00.000] [PHONE_FAST] $failLog"))
    }

    // ---------------------------------------------------------------- ⑤ [PHONE_FAST]/[UPGRADE] 핵심 로그

    @Test
    fun fastStartAndUpgradeLogTagsAreCoreAndIncludedInCoreLog() {
        assertTrue(PlaybackDebugLog.CORE_TAGS.contains("PHONE_FAST"))
        assertTrue(PlaybackDebugLog.CORE_TAGS.contains("UPGRADE"))

        val fastMsg = FastStartUpgradeRules.fastStartLogMessage(videoId, "TVHTML5", 360, 840L)
        val upMsg = FastStartUpgradeRules.upgradeLogMessage(360, 720, 123_456L, 8_400L)
        assertEquals("360->720 posMs=123456 ms=8400", upMsg)
        assertTrue(fastMsg, fastMsg.contains("id=$videoId"))
        assertTrue(fastMsg, fastMsg.contains("c=TVHTML5"))
        assertTrue(fastMsg, fastMsg.contains("h=360"))
        assertTrue(fastMsg, fastMsg.contains("itag=18"))
        assertTrue(fastMsg, fastMsg.contains("ok=1"))

        PlaybackDebugLog.add("LOAD", "id=$videoId")
        PlaybackDebugLog.add("ITUBE", "c=TVHTML5 http=200 sts=0 st=LOW_RES_ONLY ms=100 d=na")
        PlaybackDebugLog.add("PHONE_FAST", fastMsg)
        PlaybackDebugLog.add("APPLY", "src=PHONE_FAST h=360 sendCookie=true proxy=false cookieMs=2")
        PlaybackDebugLog.add("UPGRADE", upMsg)

        val lines = PlaybackDebugLog.snapshot()
        val fastLine = lines.single { it.contains("[PHONE_FAST]") }
        val upLine = lines.single { it.contains("[UPGRADE]") }
        assertTrue(PlaybackDebugLog.isCoreEvent(fastLine))
        assertTrue(PlaybackDebugLog.isCoreEvent(upLine))

        val core = PlaybackDebugLog.buildCoreLog(
            summary = "id=$videoId stage=-1 status=OK startupMs=1200",
            entries = lines,
            appVersion = "1.48",
            maxChars = 1500
        )
        assertTrue(core.length <= 1500)
        assertTrue(core, core.contains("[PHONE_FAST]"))
        assertTrue(core, core.contains("[UPGRADE]"))
        assertTrue(core, core.contains("360->720 posMs=123456 ms=8400"))
    }
}
