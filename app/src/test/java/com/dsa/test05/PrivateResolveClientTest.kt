package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class PrivateResolveClientTest {

    private val token = "tok-SECRET-123"
    private val baseUrl = "https://server.example.com/"
    private val videoId = "dQw4w9WgXcQ"

    private fun config(enabled: Boolean = true, url: String = baseUrl, key: String = token) =
        ServerResolverConfig(enabled = enabled, baseUrl = url, apiToken = key)

    private fun successJson(
        kind: String = "merged",
        height: Int = 1080,
        label: String = "1080p",
        videoUrl: String = "https://rr1.googlevideo.com/videoplayback?itag=137&sig=STREAM_SECRET",
        audioUrl: String? = "https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET",
        headers: JSONObject? = JSONObject().apply {
            put("User-Agent", "Mozilla/5.0 YT")
            put("Referer", "https://www.youtube.com/")
            put("Cookie", "SAPISID=COOKIE_SECRET")
            put("Authorization", "Bearer AUTH_SECRET")
        },
        qualities: JSONArray? = JSONArray().apply {
            put(JSONObject().put("height", 1080).put("label", "1080p"))
            put(JSONObject().put("height", 720).put("label", "720p"))
            put(JSONObject().put("height", 2160).put("label", "2160p"))
        }
    ): String = JSONObject().apply {
        put("ok", true)
        put("videoId", videoId)
        put("height", height)
        put("qualityLabel", label)
        put("kind", kind)
        put("videoUrl", videoUrl)
        if (audioUrl != null) put("audioUrl", audioUrl)
        if (headers != null) put("httpHeaders", headers)
        if (qualities != null) put("qualities", qualities)
    }.toString()

    private fun errorJson(error: String, detail: String = "detail with secret https://x.y/?k=$token"): String =
        JSONObject().apply {
            put("ok", false)
            put("error", error)
            put("detail", detail)
        }.toString()

    // ---------------------------------------------------------------- 성공 파싱

    @Test
    fun parseMergedResponseBuildsServerSelection() {
        val outcome = PrivateResolveClient.parseResponse(200, successJson())
        assertTrue(outcome is ServerResolveOutcome.Success)
        val ok = outcome as ServerResolveOutcome.Success
        assertEquals("merged", ok.kind)
        assertEquals(1080, ok.height)
        assertEquals("1080p", ok.qualityLabel)
        assertEquals(listOf(2160, 1080, 720), ok.qualities.map { it.height })
        assertEquals(listOf("2160p", "1080p", "720p"), ok.qualities.map { it.label })

        val sel = ok.selection
        assertTrue(sel is StreamSelection.Merged)
        sel as StreamSelection.Merged
        assertEquals(StreamSource.SERVER, sel.source)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=137&sig=STREAM_SECRET", sel.videoUrl)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140&sig=AUDIO_SECRET", sel.audioUrl)
        assertEquals(1080, sel.height)
        assertEquals("1080p", sel.qualityLabel)
        assertEquals(2160, sel.autoHeight)
        assertEquals("2160p", sel.autoLabel)
        assertEquals(listOf(2160, 1080, 720), sel.qualities.map { it.height })

        // httpHeaders 는 안전한 3종만, Cookie/Authorization 은 제거
        assertEquals(setOf("User-Agent", "Referer"), ok.httpHeaders.keys)
        assertEquals("Mozilla/5.0 YT", ok.httpHeaders["User-Agent"])
        assertEquals("https://www.youtube.com/", ok.httpHeaders["Referer"])
        assertFalse(ok.httpHeaders.keys.any { it.equals("Cookie", true) || it.equals("Authorization", true) })
        assertEquals(ok.httpHeaders, sel.httpHeaders)
    }

    @Test
    fun parseProgressiveResponseBuildsServerSelection() {
        val body = successJson(kind = "progressive", height = 720, label = "720p", audioUrl = null)
        val outcome = PrivateResolveClient.parseResponse(200, body)
        assertTrue(outcome is ServerResolveOutcome.Success)
        val ok = outcome as ServerResolveOutcome.Success
        assertEquals("progressive", ok.kind)
        val sel = ok.selection
        assertTrue(sel is StreamSelection.Progressive)
        sel as StreamSelection.Progressive
        assertEquals(StreamSource.SERVER, sel.source)
        assertEquals(720, sel.height)
        assertEquals("720p", sel.qualityLabel)
        assertTrue(sel.url.startsWith("https://rr1.googlevideo.com/videoplayback"))
    }

    @Test
    fun parseKindDefaultsToProgressiveWhenNoAudio() {
        val body = successJson(kind = "", audioUrl = null)
        val outcome = PrivateResolveClient.parseResponse(200, body)
        assertTrue(outcome is ServerResolveOutcome.Success)
        assertEquals("progressive", (outcome as ServerResolveOutcome.Success).kind)
        assertTrue(outcome.selection is StreamSelection.Progressive)
    }

    @Test
    fun parseQualitiesDedupesSortsAndAddsCurrentHeight() {
        val body = successJson(
            height = 480,
            label = "480p",
            qualities = JSONArray().apply {
                put(JSONObject().put("height", 720).put("label", "720p"))
                put(JSONObject().put("height", 720).put("label", "720p-dup"))
                put(JSONObject().put("height", 0).put("label", "bad"))
                put(JSONObject().put("height", 1080).put("label", ""))
                put(JSONObject().put("height", -5).put("label", "neg"))
            }
        )
        val ok = PrivateResolveClient.parseResponse(200, body) as ServerResolveOutcome.Success
        assertEquals(listOf(1080, 720, 480), ok.qualities.map { it.height })
        assertEquals("1080p", ok.qualities[0].label)
        assertEquals("720p", ok.qualities[1].label)
        assertEquals("480p", ok.qualities[2].label)
        assertNotNull(ok.selection)
    }

    @Test
    fun parseQualitiesDefaultsToCurrentWhenMissing() {
        val body = successJson(qualities = null)
        val ok = PrivateResolveClient.parseResponse(200, body) as ServerResolveOutcome.Success
        assertEquals(listOf(QualityOption(1080, "1080p")), ok.qualities)
        assertEquals(1080, ok.selection.autoHeight)
        assertEquals("1080p", ok.selection.autoLabel)
    }

    @Test
    fun parseFiltersUnsafeHeadersAndDropsInjectedValues() {
        val body = successJson(
            headers = JSONObject().apply {
                put("USER-AGENT", "UA\nInjected: 1")
                put("referer", "https://www.youtube.com/")
                put("Origin", "  ")
                put("X-API-Key", "tok")
                put("Cookie", "SAPISID=secret")
            }
        )
        val ok = PrivateResolveClient.parseResponse(200, body) as ServerResolveOutcome.Success
        assertEquals(mapOf("Referer" to "https://www.youtube.com/"), ok.httpHeaders)
        assertEquals(mapOf("Referer" to "https://www.youtube.com/"), ok.selection.httpHeaders)
    }

    @Test
    fun parseRejectsMissingOrNonHttpStreamUrls() {
        val noVideo = PrivateResolveClient.parseResponse(200, successJson(videoUrl = ""))
        assertTrue(noVideo is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_ERROR, (noVideo as ServerResolveOutcome.Failure).status)

        val badScheme = PrivateResolveClient.parseResponse(200, successJson(videoUrl = "javascript:alert(1)"))
        assertTrue(badScheme is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_ERROR, (badScheme as ServerResolveOutcome.Failure).status)

        val mergedNoAudio = PrivateResolveClient.parseResponse(200, successJson(kind = "merged", audioUrl = null))
        assertTrue(mergedNoAudio is ServerResolveOutcome.Failure)
        assertEquals("NO_FORMAT", (mergedNoAudio as ServerResolveOutcome.Failure).serverError)
    }

    // ---------------------------------------------------------------- 실패 코드 매핑

    @Test
    fun mapsHttpAndServerFailuresToSafeStatusCodes() {
        fun fail(code: Int, body: String?): ServerResolveOutcome.Failure {
            val o = PrivateResolveClient.parseResponse(code, body)
            assertTrue("expected failure for $code/$body", o is ServerResolveOutcome.Failure)
            return o as ServerResolveOutcome.Failure
        }
        assertEquals(PrivateResolveClient.STATUS_401, fail(401, "unauthorized").status)
        assertEquals(PrivateResolveClient.STATUS_DISABLED, fail(503, "service unavailable").status)
        assertEquals(PrivateResolveClient.STATUS_DISABLED, fail(200, errorJson("DISABLED")).status)
        assertEquals(PrivateResolveClient.STATUS_DISABLED, fail(503, errorJson("DISABLED")).status)
        assertEquals(PrivateResolveClient.STATUS_401, fail(200, errorJson("UNAUTHORIZED")).status)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_REQUIRED, fail(200, errorJson("COOKIE_REQUIRED")).status)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_REQUIRED, fail(400, errorJson("COOKIE_REQUIRED")).status)
        val ytdlp = fail(200, errorJson("YTDLP_ERROR"))
        assertEquals(PrivateResolveClient.STATUS_ERROR, ytdlp.status)
        assertEquals("YTDLP_ERROR", ytdlp.serverError)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(200, errorJson("NO_FORMAT")).status)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(200, errorJson("INVALID_ID")).status)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(500, "<html>oops</html>").status)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(200, "{broken json").status)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(200, "").status)
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(200, "null").status)
        // ok:true 인데 2xx 가 아니면 오류
        assertEquals(PrivateResolveClient.STATUS_ERROR, fail(500, successJson()).status)
    }

    @Test
    fun failureServerErrorIsSanitizedToken() {
        val evil = JSONObject().apply {
            put("ok", false)
            put("error", "YTDLP_ERROR https://evil.com tok-SECRET-123")
            put("detail", "Cookie: SAPISID=secret")
        }.toString()
        val f = PrivateResolveClient.parseResponse(200, evil) as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_ERROR, f.status)
        assertFalse(f.serverError.contains("://"))
        assertFalse(f.serverError.contains("tok-SECRET"))
        assertFalse(f.serverError.contains("SAPISID"))
        assertTrue(f.serverError.startsWith("YTDLP_ERROR"))
    }

    // ---------------------------------------------------------------- resolve() 흐름

    @Test
    fun resolveDisabledConfigDoesNotTouchNetwork() {
        var called = false
        val fetcher = ServerHttpFetcher { _, _, _, _ ->
            called = true
            ServerHttpResult(200, successJson())
        }
        val outcomes = listOf(
            PrivateResolveClient.resolve(config(enabled = false), videoId, 2160, fetcher),
            PrivateResolveClient.resolve(config(url = "ftp://bad"), videoId, 2160, fetcher),
            PrivateResolveClient.resolve(config(key = ""), videoId, 2160, fetcher)
        )
        outcomes.forEach { o ->
            assertTrue(o is ServerResolveOutcome.Failure)
            assertEquals(PrivateResolveClient.STATUS_DISABLED, (o as ServerResolveOutcome.Failure).status)
        }
        assertFalse(called)
    }

    @Test
    fun resolveInvalidVideoIdFailsWithoutNetwork() {
        var called = false
        val fetcher = ServerHttpFetcher { _, _, _, _ ->
            called = true
            ServerHttpResult(200, successJson())
        }
        val o = PrivateResolveClient.resolve(config(), "bad id!", 2160, fetcher)
        assertTrue(o is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_ERROR, (o as ServerResolveOutcome.Failure).status)
        assertFalse(called)
    }

    @Test
    fun resolveCallsServerWithExpectedUrlHeaderAndTimeouts() {
        var seenUrl = ""
        var seenHeaders: Map<String, String> = emptyMap()
        var seenConnect = 0
        var seenRead = 0
        val fetcher = ServerHttpFetcher { url, headers, connect, read ->
            seenUrl = url
            seenHeaders = headers
            seenConnect = connect
            seenRead = read
            ServerHttpResult(200, successJson(height = 2160, label = "2160p"))
        }
        val o = PrivateResolveClient.resolve(config(), videoId, 2160, fetcher)
        assertTrue(o is ServerResolveOutcome.Success)
        assertEquals(
            "https://server.example.com/private-resolve?video_id=dQw4w9WgXcQ&max_height=2160",
            seenUrl
        )
        assertEquals(mapOf("X-API-Key" to token), seenHeaders)
        assertEquals(8000, seenConnect)
        assertEquals(28000, seenRead)
        assertEquals(StreamSource.SERVER, (o as ServerResolveOutcome.Success).selection.source)
    }

    @Test
    fun resolveUsesManualQualityAsMaxHeight() {
        var seenUrl = ""
        val fetcher = ServerHttpFetcher { url, _, _, _ ->
            seenUrl = url
            ServerHttpResult(200, successJson(height = 720, label = "720p"))
        }
        val o = PrivateResolveClient.resolve(config(), videoId, 720, fetcher)
        assertTrue(o is ServerResolveOutcome.Success)
        assertTrue(seenUrl.endsWith("video_id=$videoId&max_height=720"))
        assertEquals(720, (o as ServerResolveOutcome.Success).height)
    }

    @Test
    fun resolveMapsNetworkFailuresToSafeCodes() {
        val timeout = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            ServerHttpResult(timedOut = true)
        }
        assertTrue(timeout is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_TIMEOUT, (timeout as ServerResolveOutcome.Failure).status)

        val timeoutThrown = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            throw SocketTimeoutException("timeout https://server.example.com")
        }
        assertTrue(timeoutThrown is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_TIMEOUT, (timeoutThrown as ServerResolveOutcome.Failure).status)

        val io = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            ServerHttpResult(ioError = true)
        }
        assertTrue(io is ServerResolveOutcome.Failure)
        assertEquals(PrivateResolveClient.STATUS_ERROR, (io as ServerResolveOutcome.Failure).status)

        val thrown = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            throw RuntimeException("boom $token")
        }
        assertTrue(thrown is ServerResolveOutcome.Failure)
        val f = thrown as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_ERROR, f.status)
        assertFalse(f.toString().contains(token))
    }

    @Test
    fun resolvePropagates401And503FromFetcher() {
        val unauthorized = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            ServerHttpResult(401, errorJson("UNAUTHORIZED"))
        } as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_401, unauthorized.status)

        val disabled = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            ServerHttpResult(503, errorJson("DISABLED"))
        } as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_DISABLED, disabled.status)

        val cookie = PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ ->
            ServerHttpResult(200, errorJson("COOKIE_REQUIRED"))
        } as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_COOKIE_REQUIRED, cookie.status)
    }

    // ---------------------------------------------------------------- 진단 누출 방지

    @Test
    fun diagnosticsNeverLeakServerUrlTokenOrStreamUrls() {
        val secrets = listOf(
            "https://server.example.com", "server.example.com", token,
            "googlevideo.com", "STREAM_SECRET", "AUDIO_SECRET", "COOKIE_SECRET",
            "AUTH_SECRET", "X-API-Key", "Cookie=", "Bearer"
        )

        fun assertClean(label: String, log: String) {
            secrets.forEach { s ->
                assertFalse("[$label] leaked $s in: $log", log.contains(s))
            }
            assertFalse("[$label] contains ://", log.contains("://"))
        }

        // 성공
        val ok = PrivateResolveClient.parseResponse(200, successJson()) as ServerResolveOutcome.Success
        val okLog = PlaybackDiagnostics(
            id = videoId,
            stage = "0",
            status = PrivateResolveClient.STATUS_OK,
            maxAvailHeight = ok.height,
            extractFound = true
        ).toShortLog()
        assertTrue(okLog.contains("stage=0"))
        assertTrue(okLog.contains("status=SERVER_OK"))
        assertClean("success", okLog)

        // 실패들
        val failures = listOf(
            PrivateResolveClient.parseResponse(401, "unauthorized"),
            PrivateResolveClient.parseResponse(503, "unavailable"),
            PrivateResolveClient.parseResponse(200, errorJson("COOKIE_REQUIRED")),
            PrivateResolveClient.parseResponse(200, errorJson("YTDLP_ERROR")),
            PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ -> ServerHttpResult(timedOut = true) },
            PrivateResolveClient.resolve(config(), videoId, 2160) { _, _, _, _ -> ServerHttpResult(ioError = true) }
        )
        failures.forEach { outcome ->
            val f = outcome as ServerResolveOutcome.Failure
            val log = PlaybackDiagnostics(
                id = videoId,
                stage = "0",
                status = f.status,
                error = CapturedStreamRules.sanitizeToken(f.serverError, 24)
            ).toShortLog()
            assertTrue(log.contains("stage=0"))
            assertTrue(log.contains("status=${f.status}"))
            assertClean(f.status, log)
        }

        // 상태 상수 자체도 고정 안전 코드만 사용
        val allowed = setOf(
            PrivateResolveClient.STATUS_OK,
            PrivateResolveClient.STATUS_401,
            PrivateResolveClient.STATUS_DISABLED,
            PrivateResolveClient.STATUS_COOKIE_REQUIRED,
            PrivateResolveClient.STATUS_ERROR,
            PrivateResolveClient.STATUS_TIMEOUT
        )
        assertTrue(allowed.contains("SERVER_OK"))
        assertTrue(allowed.contains("SERVER_401"))
        assertTrue(allowed.contains("SERVER_DISABLED"))
        assertTrue(allowed.contains("SERVER_COOKIE_REQUIRED"))
        assertTrue(allowed.contains("SERVER_ERROR"))
        assertTrue(allowed.contains("SERVER_TIMEOUT"))
    }

    // ---------------------------------------------------------------- 연결 테스트

    @Test
    fun testConnectionMapsResponsesToKoreanMessages() {
        val r401 = PrivateResolveClient.interpretTestResponse(401, "unauthorized")
        assertFalse(r401.ok)
        assertEquals(PrivateResolveClient.STATUS_401, r401.status)
        assertTrue(r401.message.contains("401"))

        val r503 = PrivateResolveClient.interpretTestResponse(503, errorJson("DISABLED"))
        assertFalse(r503.ok)
        assertEquals(PrivateResolveClient.STATUS_DISABLED, r503.status)
        assertTrue(r503.message.contains("503"))

        val r404 = PrivateResolveClient.interpretTestResponse(404, "not found")
        assertFalse(r404.ok)
        assertTrue(r404.message.contains("404"))

        val rOk = PrivateResolveClient.interpretTestResponse(200, "{}")
        assertTrue(rOk.ok)
        assertEquals(PrivateResolveClient.STATUS_OK, rOk.status)

        // 인증은 통과했지만 video_id 가 없어 400 INVALID_ID → 연결·인증 성공
        val rInvalidId = PrivateResolveClient.interpretTestResponse(400, errorJson("INVALID_ID"))
        assertTrue(rInvalidId.ok)
        assertEquals(PrivateResolveClient.STATUS_OK, rInvalidId.status)

        // 200 이지만 UNAUTHORIZED/DISABLED 를 본문에 담은 경우
        assertFalse(PrivateResolveClient.interpretTestResponse(200, errorJson("UNAUTHORIZED")).ok)
        assertFalse(PrivateResolveClient.interpretTestResponse(200, errorJson("DISABLED")).ok)

        val r500 = PrivateResolveClient.interpretTestResponse(500, "oops")
        assertFalse(r500.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, r500.status)
    }

    @Test
    fun testConnectionUsesHarmlessEndpointAndTokenHeader() {
        var seenUrl = ""
        var seenHeaders: Map<String, String> = emptyMap()
        val fetcher = ServerHttpFetcher { url, headers, _, _ ->
            seenUrl = url
            seenHeaders = headers
            ServerHttpResult(400, errorJson("INVALID_ID"))
        }
        val result = PrivateResolveClient.testConnection(config(), fetcher)
        assertTrue(result.ok)
        assertEquals("https://server.example.com/private-resolve", seenUrl)
        assertEquals(mapOf("X-API-Key" to token), seenHeaders)
    }

    @Test
    fun testConnectionHandlesBadConfigTimeoutAndNetworkError() {
        var called = false
        val neverCalled = ServerHttpFetcher { _, _, _, _ ->
            called = true
            ServerHttpResult(200, "{}")
        }
        val badUrl = PrivateResolveClient.testConnection(config(url = "not-a-url"), neverCalled)
        assertFalse(badUrl.ok)
        assertEquals("BAD_CONFIG", badUrl.status)
        val noToken = PrivateResolveClient.testConnection(config(key = ""), neverCalled)
        assertFalse(noToken.ok)
        assertEquals("BAD_CONFIG", noToken.status)
        assertFalse(called)

        val timeout = PrivateResolveClient.testConnection(config()) { _, _, _, _ ->
            ServerHttpResult(timedOut = true)
        }
        assertFalse(timeout.ok)
        assertEquals(PrivateResolveClient.STATUS_TIMEOUT, timeout.status)

        val io = PrivateResolveClient.testConnection(config()) { _, _, _, _ ->
            ServerHttpResult(ioError = true)
        }
        assertFalse(io.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, io.status)
        assertTrue(io.message.contains("연결할 수 없"))
    }
}
