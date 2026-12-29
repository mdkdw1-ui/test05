package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException

class PhoneInnerTubeResolverTest {

    private val videoId = "dQw4w9WgXcQ"
    private val sapisid = "SAPISID_SECRET_VALUE_1234567890"
    private val sapisid3p = "THREE_P_SECRET_VALUE_0987654321"
    private val sapisid1p = "ONE_P_SECRET_VALUE_1111111111"
    private val cookie =
        "SID=SID_SECRET_VALUE; SAPISID=$sapisid; __Secure-3PAPISID=$sapisid3p; " +
            "__Secure-1PAPISID=$sapisid1p; HSID=HSID_SECRET_VALUE"
    private val nowSec = 1_700_000_000L

    // sha1("1700000000 sapisid123 https://www.youtube.com")
    private val sha1Vector = "07ec1b60cb952f3c685aaf4a7cab8021204ddf77"
    // sha1("1700000000 __Secure-3PAPISID https://www.youtube.com")
    private val sha1Vector3p = "16995f964a9721b7d215bf69d1cf43e57f74e011"

    @Before
    fun setUp() {
        StreamPrefetchCache.clear()
    }

    // ---------------------------------------------------------------- 테스트 헬퍼

    private class FakeClock(var now: Long = 1_000_000L) {
        fun read(): Long = now
    }

    private class FakeFetcher(
        private val clock: FakeClock,
        private val responses: List<Pair<ServerHttpResult, Long>>
    ) : PhoneInnerTubeFetcher {
        data class Call(
            val url: String,
            val headers: Map<String, String>,
            val body: String,
            val connectMs: Int,
            val readMs: Int
        )

        val calls = ArrayList<Call>()
        private var index = 0

        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): ServerHttpResult {
            calls.add(Call(url, headers, body, connectTimeoutMs, readTimeoutMs))
            val response = responses.getOrElse(index) { responses.last() }
            index++
            clock.now += response.second
            return response.first
        }
    }

    private fun resolveWith(
        fetcher: PhoneInnerTubeFetcher,
        clock: FakeClock,
        cookieHeader: String? = cookie,
        preferHeight: Int? = null,
        id: String = videoId
    ): PhoneInnerTubeOutcome = PhoneInnerTubeResolver.resolve(
        videoId = id,
        cookieHeader = cookieHeader,
        preferHeight = preferHeight,
        nowSec = nowSec,
        fetcher = fetcher,
        clock = clock::read
    )

    private fun format(
        itag: Int,
        mime: String,
        url: String = "",
        cipher: String = "",
        bitrate: Int = 0,
        height: Int = 0,
        width: Int = 0,
        qualityLabel: String = "",
        audioQuality: String = ""
    ): JSONObject = JSONObject().apply {
        put("itag", itag)
        put("url", url)
        put("signatureCipher", cipher)
        put("cipher", "")
        put("mimeType", mime)
        put("bitrate", bitrate)
        put("width", width)
        put("height", height)
        put("fps", 30)
        put("qualityLabel", qualityLabel)
        put("audioQuality", audioQuality)
        put("audioSampleRate", if (mime.startsWith("audio/")) "48000" else "")
        put("contentLength", "1000000")
        put("approxDurationMs", "60000")
    }

    private fun video(
        itag: Int,
        height: Int,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag&sig=VIDEO_SECRET_$itag",
        cipher: String = "",
        codec: String = "avc1.640028"
    ): JSONObject = format(
        itag = itag,
        mime = "video/mp4; codecs=\"$codec\"",
        url = url,
        cipher = cipher,
        bitrate = height * 1000,
        height = height,
        width = height * 16 / 9,
        qualityLabel = "${height}p"
    )

    private fun audio(
        itag: Int = 140,
        bitrate: Int = 128_000,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag&sig=AUDIO_SECRET_$itag",
        cipher: String = ""
    ): JSONObject = format(
        itag = itag,
        mime = "audio/mp4; codecs=\"mp4a.40.2\"",
        url = url,
        cipher = cipher,
        bitrate = bitrate,
        audioQuality = "AUDIO_QUALITY_MEDIUM"
    )

    private fun playerJson(
        status: String = "OK",
        reason: String = "",
        formats: List<JSONObject> = emptyList(),
        adaptive: List<JSONObject> = emptyList(),
        withStreaming: Boolean = true
    ): String = JSONObject().apply {
        put(
            "playabilityStatus",
            JSONObject().put("status", status).put("reason", reason)
        )
        put("videoDetails", JSONObject().put("videoId", videoId).put("title", "t"))
        if (withStreaming) {
            put(
                "streamingData",
                JSONObject().apply {
                    put("formats", JSONArray().apply { formats.forEach { put(it) } })
                    put("adaptiveFormats", JSONArray().apply { adaptive.forEach { put(it) } })
                }
            )
        }
    }.toString()

    private fun hdMergedJson(height: Int = 1080, expireSec: Long? = null): String {
        val vUrl = if (expireSec != null) {
            "https://rr1.googlevideo.com/videoplayback?itag=137&expire=$expireSec&sig=VIDEO_SECRET_137"
        } else {
            "https://rr1.googlevideo.com/videoplayback?itag=137&sig=VIDEO_SECRET_137"
        }
        val aUrl = if (expireSec != null) {
            "https://rr1.googlevideo.com/videoplayback?itag=140&expire=$expireSec&sig=AUDIO_SECRET_140"
        } else {
            "https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET_140"
        }
        return playerJson(
            adaptive = listOf(video(137, height, url = vUrl), audio(140, url = aUrl))
        )
    }

    private fun cipherOnlyJson(): String = playerJson(
        formats = listOf(video(18, 360, url = "", cipher = "s=CIPHER_SECRET_18&sp=sig")),
        adaptive = listOf(
            video(137, 1080, url = "", cipher = "s=CIPHER_SECRET_137&sp=sig"),
            audio(140, url = "", cipher = "s=CIPHER_SECRET_140&sp=sig")
        )
    )

    private fun okResult(body: String): ServerHttpResult = ServerHttpResult(statusCode = 200, body = body)

    private fun allClients(body: String, advanceMs: Long = 100L): Pair<FakeClock, FakeFetcher> {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(body) to advanceMs))
        return clock to fetcher
    }

    // ---------------------------------------------------------------- SAPISIDHASH

    @Test
    fun sapisidHashMatchesStandardSha1Vectors() {
        assertEquals(
            "SAPISIDHASH 1700000000_$sha1Vector",
            PhoneInnerTubeResolver.buildSapisidHash("sapisid123", "https://www.youtube.com", 1_700_000_000L)
        )
        assertEquals(
            "SAPISIDHASH 1700000000_$sha1Vector3p",
            PhoneInnerTubeResolver.buildSapisidHash("__Secure-3PAPISID", "https://www.youtube.com", 1_700_000_000L)
        )
    }

    @Test
    fun sapisidHashFormatIsLowercase40HexWithDefaultOrigin() {
        val header = PhoneInnerTubeResolver.buildSapisidHash(sapisid, nowSec = nowSec)
        assertTrue(Regex("^SAPISIDHASH ${nowSec}_[0-9a-f]{40}$").matches(header))
        assertEquals(header, PhoneInnerTubeResolver.buildSapisidHash(sapisid, PhoneInnerTubeResolver.ORIGIN, nowSec))
        assertFalse(header.contains(sapisid))
        assertEquals("SAPISIDHASH ${nowSec}_", header.substring(0, header.length - 40))
        assertEquals(header.substring(header.length - 40).lowercase(), header.substring(header.length - 40))
    }

    // ---------------------------------------------------------------- 쿠키 추출

    @Test
    fun extractSapisidPrefersSapisidThen3pThen1p() {
        assertEquals(sapisid, PhoneInnerTubeResolver.extractSapisid(cookie))
        assertEquals(
            sapisid3p,
            PhoneInnerTubeResolver.extractSapisid("SID=a; __Secure-3PAPISID=$sapisid3p; __Secure-1PAPISID=$sapisid1p")
        )
        assertEquals(
            sapisid1p,
            PhoneInnerTubeResolver.extractSapisid("SID=a; __Secure-1PAPISID=$sapisid1p")
        )
        assertNull(PhoneInnerTubeResolver.extractSapisid("SID=a; HSID=b"))
        assertNull(PhoneInnerTubeResolver.extractSapisid(""))
        assertNull(PhoneInnerTubeResolver.extractSapisid(null))
    }

    @Test
    fun extractSapisidHandlesValuesContainingEqualsAndSpaces() {
        assertEquals("abc=def==", PhoneInnerTubeResolver.extractSapisid("SID=1; SAPISID = abc=def== ; HSID=2"))
        assertNull(PhoneInnerTubeResolver.extractSapisid("SAPISID=; SID=1"))
    }

    // ---------------------------------------------------------------- 클라이언트 요청 헤더/본문/순서

    @Test
    fun webClientRequestHeadersAndBodyMatchSpec() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson()) to 480L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        assertEquals(1, fetcher.calls.size)

        val call = fetcher.calls[0]
        assertEquals("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", call.url)
        assertEquals(PhoneInnerTubeResolver.PLAYER_URL, call.url)
        // 공개 API 키를 하드코딩하지 않은 keyless 호출입니다.
        assertFalse(call.url.contains("key="))

        assertEquals("application/json; charset=utf-8", call.headers["Content-Type"])
        assertEquals(cookie, call.headers["Cookie"])
        assertEquals(
            PhoneInnerTubeResolver.buildSapisidHash(sapisid, PhoneInnerTubeResolver.ORIGIN, nowSec),
            call.headers["Authorization"]
        )
        // v1.47 우선순위 1순위는 TVHTML5 입니다.
        assertEquals("7", call.headers["X-YouTube-Client-Name"])
        assertEquals(PhoneInnerTubeResolver.TV_CLIENT_VERSION, call.headers["X-YouTube-Client-Version"])
        assertEquals("https://www.youtube.com", call.headers["Origin"])
        assertEquals("https://www.youtube.com/", call.headers["Referer"])
        assertNull(call.headers["X-Origin"])
        assertEquals(PhoneInnerTubeResolver.CLIENTS[0].userAgent, call.headers["User-Agent"])

        val body = JSONObject(call.body)
        assertEquals(videoId, body.getString("videoId"))
        assertTrue(body.getBoolean("contentCheckOk"))
        assertTrue(body.getBoolean("racyCheckOk"))
        val client = body.getJSONObject("context").getJSONObject("client")
        assertEquals("TVHTML5", client.getString("clientName"))
        assertEquals(PhoneInnerTubeResolver.TV_CLIENT_VERSION, client.getString("clientVersion"))

        assertEquals(PhoneInnerTubeResolver.CONNECT_TIMEOUT_MS, call.connectMs)
        assertEquals(PhoneInnerTubeResolver.READ_TIMEOUT_MS, call.readMs)
    }

    @Test
    fun clientOrderIsTvhtml5ThenMwebThenWebThenWebCreator() {
        val (clock, fetcher) = allClients(cipherOnlyJson(), 100L)
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)

        assertEquals(4, fetcher.calls.size)
        assertEquals(listOf("7", "2", "1", "62"), fetcher.calls.map { it.headers["X-YouTube-Client-Name"] })
        assertEquals(
            listOf(
                PhoneInnerTubeResolver.TV_CLIENT_VERSION,
                PhoneInnerTubeResolver.WEB_CLIENT_VERSION,
                PhoneInnerTubeResolver.WEB_CLIENT_VERSION,
                PhoneInnerTubeResolver.WEB_CREATOR_CLIENT_VERSION
            ),
            fetcher.calls.map { it.headers["X-YouTube-Client-Version"] }
        )
        assertEquals(listOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR"), fetcher.calls.map {
            JSONObject(it.body).getJSONObject("context").getJSONObject("client").getString("clientName")
        })
        // X-Origin 은 WEB / WEB_CREATOR 요청에만 붙입니다.
        assertNull(fetcher.calls[0].headers["X-Origin"])
        assertNull(fetcher.calls[1].headers["X-Origin"])
        assertEquals("https://www.youtube.com", fetcher.calls[2].headers["X-Origin"])
        assertEquals("https://www.youtube.com", fetcher.calls[3].headers["X-Origin"])
        // 모든 요청에 쿠키·SAPISIDHASH·Origin/Referer 가 들어갑니다.
        fetcher.calls.forEach { call ->
            assertEquals(cookie, call.headers["Cookie"])
            assertEquals(
                PhoneInnerTubeResolver.buildSapisidHash(sapisid, PhoneInnerTubeResolver.ORIGIN, nowSec),
                call.headers["Authorization"]
            )
            assertEquals("https://www.youtube.com", call.headers["Origin"])
            assertEquals("https://www.youtube.com/", call.headers["Referer"])
        }
    }

    // ---------------------------------------------------------------- 응답 판정

    @Test
    fun okHdMergedSelectionIsAdoptedWithSafeHeaders() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson(1080)) to 480L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val ok = outcome as PhoneInnerTubeOutcome.Success

        assertEquals("OK", ok.status)
        assertEquals(1080, ok.height)
        assertEquals("1080p", ok.qualityLabel)
        assertEquals("merged", ok.kind)
        assertEquals("TVHTML5", ok.client)
        assertEquals(480L, ok.elapsedMs)
        assertEquals("OK_1080p_480ms", PhoneInnerTubeResolver.diagToken(ok))

        val sel = ok.selection as StreamSelection.Merged
        assertEquals(StreamSource.PHONE, sel.source)
        assertEquals(1080, sel.height)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=137&sig=VIDEO_SECRET_137", sel.videoUrl)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET_140", sel.audioUrl)

        assertEquals(setOf("User-Agent", "Origin", "Referer"), ok.httpHeaders.keys)
        assertEquals(PhoneInnerTubeResolver.CLIENTS[0].userAgent, ok.httpHeaders["User-Agent"])
        assertEquals("https://www.youtube.com", ok.httpHeaders["Origin"])
        assertEquals("https://www.youtube.com/", ok.httpHeaders["Referer"])
        assertFalse(ok.httpHeaders.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
        val headerText = ok.httpHeaders.values.joinToString(" | ")
        listOf(sapisid, sapisid3p, sapisid1p, "SID_SECRET", "SAPISIDHASH", "VIDEO_SECRET", "AUDIO_SECRET").forEach {
            assertFalse("leaked $it in headers", headerText.contains(it))
        }
        assertEquals(ok.httpHeaders, sel.httpHeaders)
    }

    @Test
    fun okProgressiveSelectionIsAdopted() {
        val body = playerJson(formats = listOf(video(22, 720, url = "https://rr1.googlevideo.com/videoplayback?itag=22&sig=VIDEO_SECRET_22")))
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(body) to 320L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val ok = outcome as PhoneInnerTubeOutcome.Success
        assertEquals("progressive", ok.kind)
        assertEquals(720, ok.height)
        assertTrue(ok.selection is StreamSelection.Progressive)
        assertEquals(StreamSource.PHONE, ok.selection.source)
        assertEquals("OK_720p_320ms", PhoneInnerTubeResolver.diagToken(ok))
    }

    @Test
    fun maxHeightIsCappedAt2160p() {
        val body = playerJson(
            adaptive = listOf(
                video(313, 4320),
                video(137, 2160),
                video(136, 1080),
                audio(140)
            )
        )
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(body) to 500L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val ok = outcome as PhoneInnerTubeOutcome.Success
        assertEquals(2160, ok.height)
        assertEquals("2160p", ok.qualityLabel)
        assertEquals(StreamSource.PHONE, ok.selection.source)
    }

    @Test
    fun lowResOnly360IsSkipped() {
        val body = playerJson(formats = listOf(video(18, 360)))
        val (clock, fetcher) = allClients(body, 50L)
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("LOW_RES_ONLY", f.status)
        assertEquals(200L, f.elapsedMs)
        assertEquals("WEB_CREATOR", f.client)
        assertEquals(4, fetcher.calls.size)
        assertEquals("LOW_RES_ONLY_200ms", PhoneInnerTubeResolver.diagToken(f))
    }

    @Test
    fun cipherOnlyResponseIsClassifiedAsCipherOnly() {
        val (clock, fetcher) = allClients(cipherOnlyJson(), 130L)
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("CIPHER_ONLY", f.status)
        assertEquals(520L, f.elapsedMs)
        assertEquals("CIPHER_ONLY_520ms", PhoneInnerTubeResolver.diagToken(f))
        assertEquals(4, fetcher.calls.size)
    }

    @Test
    fun loginRequiredStatusIsClassifiedAsLoginRequired() {
        val body = playerJson(status = "LOGIN_REQUIRED", reason = "This video is private. Sign in to watch.")
        val (clock, fetcher) = allClients(body, 100L)
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        assertEquals("LOGIN_REQUIRED", (outcome as PhoneInnerTubeOutcome.Failure).status)
        assertEquals("LOGIN_REQUIRED_400ms", PhoneInnerTubeResolver.diagToken(outcome))
    }

    @Test
    fun botCheckReasonIsClassifiedAsBotCheck() {
        val body = playerJson(
            status = "LOGIN_REQUIRED",
            reason = "Sign in to confirm you’re not a bot. This helps protect our community."
        )
        val (clock, fetcher) = allClients(body, 120L)
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        assertEquals("BOT_CHECK", (outcome as PhoneInnerTubeOutcome.Failure).status)

        val errorBody = playerJson(status = "ERROR", reason = "Bot check required")
        val (clock2, fetcher2) = allClients(errorBody, 90L)
        val outcome2 = resolveWith(fetcher2, clock2)
        assertEquals("BOT_CHECK", (outcome2 as PhoneInnerTubeOutcome.Failure).status)
    }

    @Test
    fun http403And401AreClassifiedAsHttpErr() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(
            clock,
            listOf(
                ServerHttpResult(statusCode = 403, body = "forbidden") to 60L,
                ServerHttpResult(statusCode = 403, body = "forbidden") to 60L,
                ServerHttpResult(statusCode = 401, body = "unauthorized") to 60L,
                ServerHttpResult(statusCode = 401, body = "unauthorized") to 60L
            )
        )
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("HTTP_ERR", f.status)
        assertEquals(401, f.httpStatus)
        assertEquals(240L, f.elapsedMs)
        assertEquals("HTTP_ERR_240ms", PhoneInnerTubeResolver.diagToken(f))
        assertEquals(4, fetcher.calls.size)
    }

    @Test
    fun timeoutExhaustsBudgetAndReports4500ms() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(ServerHttpResult(timedOut = true) to 4_500L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("TIMEOUT", f.status)
        assertEquals(4_500L, f.elapsedMs)
        assertEquals("TIMEOUT_4500ms", PhoneInnerTubeResolver.diagToken(f))
        // 타임아웃나면 다음 클라이언트를 기다리지 않고 바로 예산을 끝냅니다.
        assertEquals(1, fetcher.calls.size)
    }

    @Test
    fun socketTimeoutExceptionIsClassifiedAsTimeout() {
        val clock = FakeClock()
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ ->
            clock.now += 3_000L
            throw SocketTimeoutException("timeout")
        }
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("TIMEOUT", f.status)
        assertEquals(3_000L, f.elapsedMs)
    }

    @Test
    fun budgetExhaustedBetweenClientsReturnsLastFailureOrTimeout() {
        // 첫 번째 클라이언트가 예산 대부분을 써 버리면 다음 시도에서 멈춥니다.
        val clock = FakeClock()
        val fetcher = FakeFetcher(
            clock,
            listOf(okResult(cipherOnlyJson()) to 4_500L)
        )
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        // 남은 시간이 없으면 마지막 실패(CIPHER_ONLY)를 그대로 유지합니다.
        assertEquals("CIPHER_ONLY", (outcome as PhoneInnerTubeOutcome.Failure).status)
        assertEquals(1, fetcher.calls.size)
    }

    // ---------------------------------------------------------------- 쿠키 없음 / 오류

    @Test
    fun noCookieReturnsNoCookieWithoutNetwork() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson()) to 10L))
        val outcome = resolveWith(fetcher, clock, cookieHeader = "")
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("NO_COOKIE", f.status)
        assertEquals("NO_COOKIE", PhoneInnerTubeResolver.diagToken(f))
        assertTrue(fetcher.calls.isEmpty())

        val noSapisid = resolveWith(fetcher, clock, cookieHeader = "SID=abc; HSID=def")
        assertEquals("NO_COOKIE", (noSapisid as PhoneInnerTubeOutcome.Failure).status)
        assertTrue(fetcher.calls.isEmpty())
    }

    @Test
    fun invalidVideoIdReturnsErrorWithoutNetwork() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson()) to 10L))
        val outcome = resolveWith(fetcher, clock, id = "bad")
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        assertEquals("ERROR", (outcome as PhoneInnerTubeOutcome.Failure).status)
        assertTrue(fetcher.calls.isEmpty())
    }

    @Test
    fun malformedJsonAndMissingStreamingDataReturnError() {
        val (clock, fetcher) = allClients("not json at all", 20L)
        val outcome = resolveWith(fetcher, clock)
        assertEquals("ERROR", (outcome as PhoneInnerTubeOutcome.Failure).status)
        assertEquals(4, fetcher.calls.size)

        val (clock2, fetcher2) = allClients(playerJson(status = "OK", withStreaming = false), 20L)
        val outcome2 = resolveWith(fetcher2, clock2)
        assertEquals("ERROR", (outcome2 as PhoneInnerTubeOutcome.Failure).status)
    }

    @Test
    fun networkIoErrorTriesNextClientThenReturnsError() {
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(ServerHttpResult(ioError = true) to 30L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals("ERROR", f.status)
        assertEquals("ERROR_120ms", PhoneInnerTubeResolver.diagToken(f))
        assertEquals(4, fetcher.calls.size)
    }

    // ---------------------------------------------------------------- preferHeight

    @Test
    fun preferHeightSelectsExactHdHeightOrFailsWhenUnavailable() {
        val body = playerJson(
            adaptive = listOf(video(137, 1080), video(136, 720), audio(140))
        )
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(body) to 200L))
        val outcome = resolveWith(fetcher, clock, preferHeight = 720)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        assertEquals(720, (outcome as PhoneInnerTubeOutcome.Success).height)
        assertEquals("OK_720p_200ms", PhoneInnerTubeResolver.diagToken(outcome))

        val (clock2, fetcher2) = allClients(body, 100L)
        val low = resolveWith(fetcher2, clock2, preferHeight = 480)
        assertEquals("LOW_RES_ONLY", (low as PhoneInnerTubeOutcome.Failure).status)

        val (clock3, fetcher3) = allClients(body, 100L)
        val missing = resolveWith(fetcher3, clock3, preferHeight = 2160)
        assertEquals("LOW_RES_ONLY", (missing as PhoneInnerTubeOutcome.Failure).status)
    }

    // ---------------------------------------------------------------- 진단 토큰 / 비밀값 비노출

    @Test
    fun diagTokenWhitelistsOnlySafeForms() {
        listOf(
            "OK_1080p_480ms", "OK_2160p_0ms", "CIPHER_ONLY_390ms", "TIMEOUT_4500ms",
            "NO_COOKIE", "LOW_RES_ONLY_120ms", "LOGIN_REQUIRED_5ms", "BOT_CHECK",
            "HTTP_ERR_200ms", "ERROR_1ms"
        ).forEach { assertEquals(it, PhoneInnerTubeResolver.normalizeDiagToken(it)) }

        listOf(
            "", null, "OK", "OK_1080p", "OK_abc", "UNKNOWN_100ms",
            "OK_Cookie=1", "https://evil.com/", "SAPISIDHASH 1700000000_$sha1Vector",
            "OK_1080p_480ms_Cookie", "CIPHER_ONLY_390ms;SAPISID=1", "OK_1080p_999999ms"
        ).forEach {
            assertEquals("none", PhoneInnerTubeResolver.normalizeDiagToken(it))
        }
    }

    @Test
    fun diagTokenAndHeadersNeverLeakSecretsAcrossAllOutcomes() {
        val secrets = listOf(
            sapisid, sapisid3p, sapisid1p, "SID_SECRET", "HSID_SECRET",
            sha1Vector, sha1Vector3p, "SAPISIDHASH", "https://", "googlevideo",
            "VIDEO_SECRET", "AUDIO_SECRET", "CIPHER_SECRET", "Cookie", "SAPISID="
        )

        data class Case(val body: String, val httpCode: Int = 200)

        val cases = listOf(
            Case(hdMergedJson(1080)),
            Case(cipherOnlyJson()),
            Case(playerJson(formats = listOf(video(18, 360)))),
            Case(playerJson(status = "LOGIN_REQUIRED", reason = "Sign in to watch")),
            Case(playerJson(status = "LOGIN_REQUIRED", reason = "not a bot")),
            Case("forbidden", httpCode = 403),
            Case("not json")
        )
        for (c in cases) {
            val clock = FakeClock()
            val fetcher = FakeFetcher(
                clock,
                listOf(
                    if (c.httpCode == 200) okResult(c.body) to 80L
                    else ServerHttpResult(statusCode = c.httpCode, body = c.body) to 80L
                )
            )
            val outcome = resolveWith(fetcher, clock)
            val token = PhoneInnerTubeResolver.diagToken(outcome)
            assertEquals("token must already be normalized: $token", token, PhoneInnerTubeResolver.normalizeDiagToken(token))
            secrets.forEach { s ->
                assertFalse("outcome status leaked $s", outcome.status.contains(s))
                assertFalse("diag token leaked $s ($token)", token.contains(s))
            }
            if (outcome is PhoneInnerTubeOutcome.Success) {
                val headerText = outcome.httpHeaders.values.joinToString(" | ")
                // Origin/Referer 는 공개 youtube 도메인이므로 허용되고, 쿠키·해시·스트림 비밀값만 없어야 합니다.
                listOf(
                    sapisid, sapisid3p, sapisid1p, "SID_SECRET", "HSID_SECRET",
                    sha1Vector, sha1Vector3p, "SAPISIDHASH", "googlevideo",
                    "VIDEO_SECRET", "AUDIO_SECRET", "CIPHER_SECRET", "Cookie", "SAPISID="
                ).forEach { s ->
                    assertFalse("httpHeaders leaked $s", headerText.contains(s))
                }
            }
            if (outcome is PhoneInnerTubeOutcome.Failure) {
                assertFalse(outcome.toString().contains("https://"))
                assertFalse(outcome.toString().contains("CIPHER_SECRET"))
            }
        }
    }

    @Test
    fun diagnosticsShortLogCarriesSafePhoneItTokenOnly() {
        val okLog = PlaybackDiagnostics(
            id = videoId,
            stage = "-1",
            status = PhoneInnerTubeResolver.STATUS_OK,
            prefetch = "MISS",
            phoneIT = "OK_1080p_480ms"
        ).toShortLog()
        assertTrue(okLog.contains("stage=-1"))
        assertTrue(okLog.contains("phoneIT=OK_1080p_480ms"))
        assertTrue(okLog.contains("prefetch=MISS"))

        val dirtyLog = PlaybackDiagnostics(
            phoneIT = "SAPISIDHASH 1700000000_$sha1Vector; Cookie=$cookie https://rr1.googlevideo.com/videoplayback?sig=VIDEO_SECRET"
        ).toShortLog()
        assertTrue(dirtyLog.contains("phoneIT=none"))
        listOf(sapisid, sha1Vector, "://", "Cookie", "VIDEO_SECRET", "googlevideo").forEach {
            assertFalse("leaked $it", dirtyLog.contains(it))
        }
        assertTrue(PlaybackDiagnostics().toShortLog().contains("phoneIT=none"))
    }

    // ---------------------------------------------------------------- 캐시 연동

    @Test
    fun phoneSuccessCachesAndRestoresPhoneSource() {
        val nowMs = 1_800_000_000_000L
        val expireSec = nowMs / 1000L + 3_600L
        val clock = FakeClock()
        val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson(1080, expireSec)) to 480L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val success = outcome as PhoneInnerTubeOutcome.Success

        val ttl = StreamPrefetchCache.put(videoId, ServerResolverRules.DEFAULT_MAX_HEIGHT, success.toServerSuccess(), nowMs)
        assertTrue(ttl > 0L)
        val cached = StreamPrefetchCache.get(videoId, ServerResolverRules.DEFAULT_MAX_HEIGHT, nowMs)
        assertNotNull(cached)
        cached!!
        assertEquals(StreamSource.PHONE, cached.selection.source)
        assertEquals(1080, cached.height)
        assertTrue(cached.selection is StreamSelection.Merged)
        assertEquals(StreamSource.PHONE, cached.selection.source)
        assertEquals(setOf("User-Agent", "Origin", "Referer"), cached.httpHeaders.keys)
        assertEquals("OK_1080p_0ms", PhoneInnerTubeResolver.okDiagToken(cached.height))
    }

    @Test
    fun versionConstantsMatchSpec() {
        assertEquals(2_000, PhoneInnerTubeResolver.CONNECT_TIMEOUT_MS)
        assertEquals(2_500, PhoneInnerTubeResolver.READ_TIMEOUT_MS)
        assertEquals(3_500L, PhoneInnerTubeResolver.TOTAL_BUDGET_MS)
        assertEquals(720, PhoneInnerTubeResolver.MIN_HD_HEIGHT)
        assertEquals(2160, PhoneInnerTubeResolver.MAX_HEIGHT_CAP)
        assertEquals(
            listOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR"),
            PhoneInnerTubeResolver.CLIENTS.map { it.clientName }
        )
    }

    // ---------------------------------------------------------------- v1.47 클라이언트 우선순위·회전

    private fun clientNameOf(call: FakeFetcher.Call): String =
        JSONObject(call.body).getJSONObject("context").getJSONObject("client").getString("clientName")

    @Test
    fun v147PriorityPicksTvhtml5FirstAndFallsThroughInOrder() {
        // 1) 모든 클라이언트가 200 HD 응답을 주면 1순위 TVHTML5 하나만 요청하고 선택합니다.
        val clock1 = FakeClock()
        val fetcher1 = FakeFetcher(clock1, listOf(okResult(hdMergedJson(1080)) to 100L))
        val first = resolveWith(fetcher1, clock1)
        assertTrue(first is PhoneInnerTubeOutcome.Success)
        assertEquals("TVHTML5", (first as PhoneInnerTubeOutcome.Success).client)
        assertEquals(1, fetcher1.calls.size)
        assertEquals(listOf("TVHTML5"), fetcher1.calls.map { clientNameOf(it) })

        // 2) 앞선 후보가 403이면 정확히 TVHTML5 → MWEB → WEB → WEB_CREATOR 순으로 넘어갑니다.
        val clock2 = FakeClock()
        val seen = ArrayList<String>()
        val fetcher2 = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            synchronized(seen) { seen.add(name) }
            clock2.now += 30L
            if (name == "WEB_CREATOR") ServerHttpResult(statusCode = 200, body = hdMergedJson(1080))
            else ServerHttpResult(statusCode = 403, body = "forbidden")
        }
        val second = resolveWith(fetcher2, clock2)
        assertTrue(second is PhoneInnerTubeOutcome.Success)
        assertEquals("WEB_CREATOR", (second as PhoneInnerTubeOutcome.Success).client)
        assertEquals(listOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR"), seen)
    }

    @Test
    fun v147ParallelResolutionStillAdoptsHighestPriorityClient() {
        // 실제 앱 경로(parallel=true): 아래 후보가 먼저 응답해도 1순위 TVHTML5 결과를 채택해야 합니다.
        val clock = FakeClock()
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            calls.add(name)
            if (name != "TVHTML5") Thread.sleep(5L)
            else Thread.sleep(120L)
            ServerHttpResult(statusCode = 200, body = hdMergedJson(1080))
        }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::read,
            parallel = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        assertEquals("TVHTML5", (outcome as PhoneInnerTubeOutcome.Success).client)
        assertTrue("calls=$calls", calls.contains("TVHTML5"))
    }

    @Test
    fun v147ReResolveExcludesFailedClientsAndRotatesThroughCandidates() {
        fun nextAfter(excluded: Set<String>): String {
            val clock = FakeClock()
            val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson(1080)) to 50L))
            val outcome = PhoneInnerTubeResolver.resolve(
                videoId = videoId,
                cookieHeader = cookie,
                nowSec = nowSec,
                fetcher = fetcher,
                clock = clock::read,
                excludeClients = excluded
            )
            assertTrue(outcome is PhoneInnerTubeOutcome.Success)
            assertEquals(1, fetcher.calls.size)
            return (outcome as PhoneInnerTubeOutcome.Success).client
        }

        assertEquals("MWEB", nextAfter(setOf("TVHTML5")))
        assertEquals("WEB", nextAfter(setOf("TVHTML5", "MWEB")))
        assertEquals("WEB_CREATOR", nextAfter(setOf("TVHTML5", "MWEB", "WEB")))
        // 넷 다 썼으면 전체 순서로 순환합니다.
        assertEquals("TVHTML5", nextAfter(setOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR")))
    }

    @Test
    fun v147RecoveryHooksTrackUsedClientsAndAdvanceRotation() {
        val hooks = PhoneRecoveryHooks()
        hooks.markClientUsed("TVHTML5")
        assertEquals(setOf("TVHTML5"), hooks.usedClientSet())

        fun resolveWithUsed(): String {
            val clock = FakeClock()
            val fetcher = FakeFetcher(clock, listOf(okResult(hdMergedJson(1080)) to 50L))
            val outcome = PhoneInnerTubeResolver.resolve(
                videoId = videoId,
                cookieHeader = cookie,
                nowSec = nowSec,
                fetcher = fetcher,
                clock = clock::read,
                excludeClients = hooks.usedClientSet()
            )
            assertTrue(outcome is PhoneInnerTubeOutcome.Success)
            val client = (outcome as PhoneInnerTubeOutcome.Success).client
            hooks.markClientUsed(client)
            return client
        }
        assertEquals("MWEB", resolveWithUsed())
        assertEquals("WEB", resolveWithUsed())
        assertEquals(setOf("TVHTML5", "MWEB", "WEB"), hooks.usedClientSet())

        hooks.putStickyUrl("video", "https://rr2.example/videoplayback?itag=137")
        hooks.putStickyClient("video", "WEB")
        assertEquals("WEB", hooks.stickyClient("video"))
        hooks.clearStickyUrls()
        assertNull(hooks.stickyClient("video"))
        assertTrue(hooks.usedClientSet().isEmpty())
    }

    @Test
    fun v147ClientTagIsShortAndSafeForLogs() {
        assertEquals("TVHTML5", PhoneInnerTubeResolver.clientTagOf("TVHTML5"))
        assertEquals("WEB_CREATOR", PhoneInnerTubeResolver.clientTagOf(" web_creator "))
        assertEquals("none", PhoneInnerTubeResolver.clientTagOf(null))
        assertEquals("none", PhoneInnerTubeResolver.clientTagOf("  "))
        val dirty = PhoneInnerTubeResolver.clientTagOf("https://evil.example/cookie=1")
        assertTrue(dirty.length <= 12)
        assertFalse(dirty.contains("/"))
        assertFalse(dirty.contains("="))
    }

    // ---------------------------------------------------------------- v1.51 삭제된 영상 감지

    @Test
    fun evaluateResponseDeletedVideoReturnsVideoDeletedStatus() {
        val client = PhoneInnerTubeResolver.CLIENTS.first()
        val body = playerJson(
            status = "ERROR",
            reason = "This video is no longer available because the YouTube account associated with this video has been terminated.",
            withStreaming = false
        )
        val outcome = PhoneInnerTubeResolver.evaluateResponse(body, null, 120L, client, allowFastStart360 = true)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals(PhoneInnerTubeResolver.STATUS_VIDEO_DELETED, f.status)
        assertEquals("DELETED", f.detail)
        assertEquals("TVHTML5", f.client)
    }

    @Test
    fun evaluateResponsePrivateGeoAndBotErrorsAreNotDeleted() {
        val client = PhoneInnerTubeResolver.CLIENTS.first()
        val privateBody = playerJson(status = "UNPLAYABLE", reason = "This video is private", withStreaming = false)
        val p = PhoneInnerTubeResolver.evaluateResponse(privateBody, null, 10L, client) as PhoneInnerTubeOutcome.Failure
        assertFalse(p.status == PhoneInnerTubeResolver.STATUS_VIDEO_DELETED)

        val geoBody = playerJson(
            status = "UNPLAYABLE",
            reason = "The uploader has not made this video available in your country",
            withStreaming = false
        )
        val g = PhoneInnerTubeResolver.evaluateResponse(geoBody, null, 10L, client) as PhoneInnerTubeOutcome.Failure
        assertFalse(g.status == PhoneInnerTubeResolver.STATUS_VIDEO_DELETED)

        val botBody = playerJson(
            status = "LOGIN_REQUIRED",
            reason = "Sign in to confirm you're not a bot",
            withStreaming = false
        )
        val b = PhoneInnerTubeResolver.evaluateResponse(botBody, null, 10L, client) as PhoneInnerTubeOutcome.Failure
        assertEquals(PhoneInnerTubeResolver.STATUS_BOT_CHECK, b.status)
        assertFalse(b.status == PhoneInnerTubeResolver.STATUS_VIDEO_DELETED)
    }

    @Test
    fun resolveStopsOnDeletedAndReturnsVideoDeleted() {
        // 삭제 응답은 확정 신호이므로 첫 클라이언트에서 바로 중단하고 성공으로 오인하지 않는다.
        val clock = FakeClock()
        val deletedBody = playerJson(status = "ERROR", reason = "Video unavailable", withStreaming = false)
        val fetcher = FakeFetcher(clock, listOf(ServerHttpResult(200, deletedBody) to 50L))
        val outcome = resolveWith(fetcher, clock)
        assertTrue(outcome is PhoneInnerTubeOutcome.Failure)
        val f = outcome as PhoneInnerTubeOutcome.Failure
        assertEquals(PhoneInnerTubeResolver.STATUS_VIDEO_DELETED, f.status)
        assertEquals(1, fetcher.calls.size)
        assertEquals("VIDEO_DELETED_50ms", PhoneInnerTubeResolver.diagToken(outcome))
        assertFalse(f.toString().contains(sapisid))
    }
}
