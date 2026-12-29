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
        assertEquals(65000, seenRead)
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

    // ---------------------------------------------------------------- 쿠키 업로드

    private val cookieValue = "COOKIE_SECRET_VALUE_987"
    private val cookiesTxt =
        "# Netscape HTTP Cookie File\n" +
            ".youtube.com\tTRUE\t/\tTRUE\t1831536000\tSAPISID\t$cookieValue\n"

    @Test
    fun buildCookiesUrlAppendsPathAndNormalizesBase() {
        assertEquals(
            "https://example.com/private-cookies",
            ServerResolverRules.buildCookiesUrl("https://example.com/")
        )
        assertEquals(
            "http://example.com:8000/api/private-cookies",
            ServerResolverRules.buildCookiesUrl("http://example.com:8000/api/")
        )
        assertEquals(null, ServerResolverRules.buildCookiesUrl("ftp://example.com"))
        assertEquals(null, ServerResolverRules.buildCookiesUrl(""))
    }

    @Test
    fun uploadCookiesPostsExpectedUrlHeadersBodyAndMapsSuccess() {
        var seenUrl = ""
        var seenHeaders: Map<String, String> = emptyMap()
        var seenBody = ""
        var seenConnect = 0
        var seenRead = 0
        val poster = ServerHttpPoster { url, headers, body, connect, read ->
            seenUrl = url
            seenHeaders = headers
            seenBody = body
            seenConnect = connect
            seenRead = read
            ServerHttpResult(200, "{\"ok\":true,\"cookieCount\":3,\"hasAuth\":true}")
        }
        val result = PrivateResolveClient.uploadCookies(config(), cookiesTxt, poster)
        assertTrue(result.ok)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_OK, result.status)
        assertEquals("쿠키 3개 서버 전송 완료!", result.message)
        assertEquals("https://server.example.com/private-cookies", seenUrl)
        assertEquals(token, seenHeaders["X-API-Key"])
        assertEquals("application/json; charset=utf-8", seenHeaders["Content-Type"])
        assertEquals(PrivateResolveClient.UPLOAD_CONNECT_TIMEOUT_MS, seenConnect)
        assertEquals(PrivateResolveClient.UPLOAD_READ_TIMEOUT_MS, seenRead)

        val json = JSONObject(seenBody)
        assertEquals(cookiesTxt, json.getString("cookiesTxt"))
        assertEquals(1, json.length())

        // 결과 문자열에는 쿠키·토큰이 들어가지 않는다
        val text = result.toString()
        assertFalse(text.contains(cookieValue))
        assertFalse(text.contains(token))
        assertFalse(text.contains("SAPISID"))
    }

    @Test
    fun uploadCookiesMaps401And503And404AndMissingAuthToKoreanMessages() {
        fun uploadWith(status: Int, body: String): CookieUploadResult =
            PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
                ServerHttpResult(status, body)
            }

        val r401 = uploadWith(401, errorJson("UNAUTHORIZED"))
        assertFalse(r401.ok)
        assertEquals("토큰 불일치 (401)", r401.message)
        assertEquals(PrivateResolveClient.STATUS_401, r401.status)

        val r503 = uploadWith(503, errorJson("DISABLED"))
        assertFalse(r503.ok)
        assertEquals("서버 토큰 미설정 (503)", r503.message)
        assertEquals(PrivateResolveClient.STATUS_DISABLED, r503.status)

        val r404 = uploadWith(404, "not found")
        assertFalse(r404.ok)
        assertEquals("서버 업데이트 필요 (git pull)", r404.message)
        assertEquals(PrivateResolveClient.STATUS_NOT_FOUND, r404.status)

        val rMissing = uploadWith(400, errorJson("MISSING_AUTH"))
        assertFalse(rMissing.ok)
        assertEquals(
            "YouTube 로그인 쿠키가 부족합니다. 로그인 후 다시 시도하세요.",
            rMissing.message
        )
        assertEquals(PrivateResolveClient.STATUS_COOKIE_MISSING_AUTH, rMissing.status)

        val rInvalid = uploadWith(400, errorJson("INVALID_COOKIES"))
        assertFalse(rInvalid.ok)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_INVALID, rInvalid.status)
        assertTrue(rInvalid.message.contains("400"))

        val rLarge = uploadWith(413, errorJson("TOO_LARGE"))
        assertFalse(rLarge.ok)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_TOO_LARGE, rLarge.status)
        assertTrue(rLarge.message.contains("413"))

        val rStore = uploadWith(500, errorJson("STORE_FAILED"))
        assertFalse(rStore.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, rStore.status)
        assertTrue(rStore.message.contains("500"))

        val r403 = uploadWith(403, "forbidden")
        assertFalse(r403.ok)
        assertEquals(PrivateResolveClient.STATUS_401, r403.status)

        val rGarbled = uploadWith(200, "{broken")
        assertFalse(rGarbled.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, rGarbled.status)

        val rNotOk = uploadWith(200, "{\"ok\":false}")
        assertFalse(rNotOk.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, rNotOk.status)

        val rOther = uploadWith(502, "bad gateway")
        assertFalse(rOther.ok)
        assertTrue(rOther.message.contains("502"))
    }

    @Test
    fun uploadCookiesValidatesConfigAndCookiesBeforeNetwork() {
        var called = false
        val neverCalled = ServerHttpPoster { _, _, _, _, _ ->
            called = true
            ServerHttpResult(200, "{\"ok\":true,\"cookieCount\":1}")
        }
        val badUrl = PrivateResolveClient.uploadCookies(config(url = "not-a-url"), cookiesTxt, neverCalled)
        assertFalse(badUrl.ok)
        assertEquals("BAD_CONFIG", badUrl.status)

        val noToken = PrivateResolveClient.uploadCookies(config(key = ""), cookiesTxt, neverCalled)
        assertFalse(noToken.ok)
        assertEquals("BAD_CONFIG", noToken.status)

        val blankCookies = PrivateResolveClient.uploadCookies(config(), "   ", neverCalled)
        assertFalse(blankCookies.ok)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_MISSING_AUTH, blankCookies.status)
        assertEquals(
            "YouTube 로그인 쿠키가 부족합니다. 로그인 후 다시 시도하세요.",
            blankCookies.message
        )

        val noHeader = PrivateResolveClient.uploadCookies(config(), "SAPISID=x", neverCalled)
        assertFalse(noHeader.ok)
        assertEquals(PrivateResolveClient.STATUS_COOKIE_MISSING_AUTH, noHeader.status)

        assertFalse(called)
    }

    @Test
    fun uploadCookiesMapsNetworkFailuresAndNeverLeaksSecrets() {
        val timedOut = PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
            ServerHttpResult(timedOut = true)
        }
        assertFalse(timedOut.ok)
        assertEquals(PrivateResolveClient.STATUS_TIMEOUT, timedOut.status)
        assertTrue(timedOut.message.contains("초과"))

        val timeoutThrown = PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
            throw SocketTimeoutException("timeout $token $cookieValue")
        }
        assertFalse(timeoutThrown.ok)
        assertEquals(PrivateResolveClient.STATUS_TIMEOUT, timeoutThrown.status)

        val io = PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
            ServerHttpResult(ioError = true)
        }
        assertFalse(io.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, io.status)
        assertTrue(io.message.contains("연결할 수 없"))

        val thrown = PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
            throw RuntimeException("boom $token $cookieValue https://server.example.com")
        }
        assertFalse(thrown.ok)
        assertEquals(PrivateResolveClient.STATUS_ERROR, thrown.status)

        val results = listOf(timedOut, timeoutThrown, io, thrown)
        results.forEach { result ->
            val text = result.toString()
            assertFalse(text.contains(token))
            assertFalse(text.contains(cookieValue))
            assertFalse(text.contains("server.example.com"))
        }
    }

    @Test
    fun uploadCookiesMessagesNeverContainCookiesTokenOrUrl() {
        val secrets = listOf(
            cookieValue, token, "SAPISID", "server.example.com", "https://", "X-API-Key"
        )
        val responses = listOf(
            ServerHttpResult(200, "{\"ok\":true,\"cookieCount\":2,\"hasAuth\":true}"),
            ServerHttpResult(401, errorJson("UNAUTHORIZED")),
            ServerHttpResult(503, errorJson("DISABLED")),
            ServerHttpResult(404, "not found"),
            ServerHttpResult(400, errorJson("MISSING_AUTH")),
            // 서버가 오류 detail 에 쿠키 값을 되돌려 보내도 메시지에 포함되면 안 된다
            ServerHttpResult(
                400,
                JSONObject().apply {
                    put("ok", false)
                    put("error", "INVALID_COOKIES")
                    put("detail", "bad line SAPISID=$cookieValue token=$token")
                }.toString()
            ),
            ServerHttpResult(500, errorJson("STORE_FAILED", "cookie=$cookieValue")),
            ServerHttpResult(200, "{garbled $cookieValue"),
            ServerHttpResult(ioError = true),
            ServerHttpResult(timedOut = true)
        )
        responses.forEach { response ->
            val result = PrivateResolveClient.uploadCookies(config(), cookiesTxt) { _, _, _, _, _ ->
                response
            }
            val text = result.message + "|" + result.status + "|" + result.toString()
            secrets.forEach { secret ->
                assertFalse("leaked $secret in: $text", text.contains(secret))
            }
            assertFalse("contains :// in: $text", text.contains("://"))
        }
    }

    // ---------------------------------------------------------------- 목록 프리페치 (POST /private-prefetch)

    @Test
    fun prefetchPostsToEndpointWithApiKeyBodyAndShortTimeouts() {
        var seenUrl = ""
        var seenHeaders: Map<String, String> = emptyMap()
        var seenBody = ""
        var seenConnect = 0
        var seenRead = 0
        val ids = listOf(videoId, "abc_-123XYZ", "bad", videoId)
        val outcome = PrivateResolveClient.prefetch(config(), ids) { url, headers, body, connectMs, readMs ->
            seenUrl = url
            seenHeaders = headers
            seenBody = body
            seenConnect = connectMs
            seenRead = readMs
            ServerHttpResult(202, "{\"ok\":true,\"queued\":2}")
        }
        assertTrue(outcome.queued)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_QUEUED, outcome.status)
        assertEquals(2, outcome.requested)
        assertEquals("https://server.example.com/private-prefetch", seenUrl)
        assertEquals(token, seenHeaders[ServerResolverRules.HEADER_API_KEY])
        assertEquals(
            PrivateResolveClient.CONTENT_TYPE_JSON_UTF8,
            seenHeaders[PrivateResolveClient.HEADER_CONTENT_TYPE]
        )
        assertEquals(PrivateResolveClient.PREFETCH_CONNECT_TIMEOUT_MS, seenConnect)
        assertEquals(PrivateResolveClient.PREFETCH_READ_TIMEOUT_MS, seenRead)

        val root = JSONObject(seenBody)
        val arr = root.getJSONArray("video_ids")
        assertEquals(2, arr.length())
        assertEquals(videoId, arr.getString(0))
        assertEquals("abc_-123XYZ", arr.getString(1))
        assertEquals(2160, root.getInt("max_height"))
        // 요청 본문에는 토큰·서버 주소가 들어가지 않습니다.
        assertFalse(seenBody.contains(token))
        assertFalse(seenBody.contains("server.example.com"))
    }

    @Test
    fun prefetchQuietlyIgnoresOldServer404AndAllFailures() {
        val results = listOf(
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(404, "not found")
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(401, errorJson("UNAUTHORIZED"))
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(503, errorJson("DISABLED"))
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(500, errorJson("YTDLP_ERROR", "detail $token"))
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(timedOut = true)
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(ioError = true)
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                throw SocketTimeoutException("timeout $token")
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                throw RuntimeException("boom $token https://server.example.com")
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(200, "<html>old server $token</html>")
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(200, "{\"ok\":false,\"detail\":\"$token\"}")
            },
            PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
                ServerHttpResult(204, "")
            }
        )
        results.forEach { result ->
            assertFalse(result.queued)
            assertFalse(result.status.isBlank())
            val text = result.toString()
            assertFalse(text.contains(token))
            assertFalse(text.contains("server.example.com"))
            assertFalse(text.contains("://"))
        }
        // 첫 번째는 구버전 서버 404 → 조용히 PREFETCH_404
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_404, results[0].status)
        assertEquals(PrivateResolveClient.STATUS_401, results[1].status)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_DISABLED, results[2].status)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_TIMEOUT, results[4].status)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_TIMEOUT, results[6].status)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_ERROR, results[7].status)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_ERROR, results[8].status)
    }

    @Test
    fun prefetchSkipsWithoutNetworkWhenConfigInactiveOrIdsInvalid() {
        var called = false
        val never = ServerHttpPoster { _, _, _, _, _ ->
            called = true
            ServerHttpResult(202, "{\"ok\":true,\"queued\":1}")
        }
        val disabled = PrivateResolveClient.prefetch(config(enabled = false), listOf(videoId), poster = never)
        val noToken = PrivateResolveClient.prefetch(config(key = ""), listOf(videoId), poster = never)
        val badUrl = PrivateResolveClient.prefetch(config(url = "not-a-url"), listOf(videoId), poster = never)
        val emptyIds = PrivateResolveClient.prefetch(config(), emptyList(), poster = never)
        val badIds = PrivateResolveClient.prefetch(config(), listOf("short", "bad id"), poster = never)
        listOf(disabled, noToken, badUrl, emptyIds, badIds).forEach { result ->
            assertFalse(result.queued)
            assertEquals(PrivateResolveClient.STATUS_PREFETCH_SKIPPED, result.status)
            assertEquals(0, result.requested)
        }
        assertFalse(called)
    }

    @Test
    fun interpretPrefetchResponseHandlesOkAndEdgeStatuses() {
        val ok202 = PrivateResolveClient.interpretPrefetchResponse(202, body = "{\"ok\":true,\"queued\":3}", requested = 3)
        assertTrue(ok202.queued)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_QUEUED, ok202.status)
        assertEquals(3, ok202.requested)

        val ok200 = PrivateResolveClient.interpretPrefetchResponse(200, body = "{\"ok\":true}")
        assertTrue(ok200.queued)

        val notFound = PrivateResolveClient.interpretPrefetchResponse(404, body = "{\"ok\":false,\"error\":\"NOT_FOUND\"}")
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_404, notFound.status)
        assertFalse(notFound.queued)

        val badJson = PrivateResolveClient.interpretPrefetchResponse(202, body = "{garbled")
        assertFalse(badJson.queued)
        assertEquals(PrivateResolveClient.STATUS_PREFETCH_ERROR, badJson.status)

        val nullBody = PrivateResolveClient.interpretPrefetchResponse(202, body = null)
        assertFalse(nullBody.queued)
    }

    @Test
    fun prefetchAndDiagnosticsNeverLeakSecrets() {
        val outcome = PrivateResolveClient.prefetch(config(), listOf(videoId)) { _, _, _, _, _ ->
            ServerHttpResult(500, errorJson("YTDLP_ERROR", "token=$token url=https://server.example.com"))
        }
        val text = outcome.toString() + "|" + outcome.status
        listOf(token, "server.example.com", "://", videoId).forEach { secret ->
            assertFalse("leaked $secret in: $text", text.contains(secret))
        }

        val log = PlaybackDiagnostics(
            id = videoId,
            stage = "0",
            status = PrivateResolveClient.STATUS_OK,
            prefetch = "HIT"
        ).toShortLog()
        assertTrue(log.contains("prefetch=HIT"))
        listOf(
            "https://server.example.com", token, "googlevideo.com", "STREAM_SECRET", "AUDIO_SECRET",
            "X-API-Key", "://"
        ).forEach { secret ->
            assertFalse("leaked $secret in: $log", log.contains(secret))
        }
    }

    // ---------------------------------------------------------------- v1.51 삭제된 영상 감지

    @Test
    fun deletedVideoServerDetailMapsToVideoDeleted() {
        val body = errorJson(
            "YTDLP_ERROR",
            "ERROR: [youtube] dQw4w9WgXcQ: Video unavailable. This video has been removed by the uploader"
        )
        val outcome = PrivateResolveClient.parseResponse(502, body)
        assertTrue(outcome is ServerResolveOutcome.Failure)
        val f = outcome as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_VIDEO_DELETED, f.status)
        assertEquals("VIDEO_DELETED", f.serverError)
        assertFalse(f.serverError.contains("://"))
    }

    @Test
    fun deletedVideoErrorTokenMapsToVideoDeleted() {
        val f = PrivateResolveClient.parseResponse(200, errorJson("VIDEO_DELETED", "")) as ServerResolveOutcome.Failure
        assertEquals(PrivateResolveClient.STATUS_VIDEO_DELETED, f.status)
        assertEquals("VIDEO_DELETED", f.serverError)
    }

    @Test
    fun cookieTimeoutPrivateAndGenericErrorsAreNotTreatedAsDeleted() {
        val cases = listOf(
            errorJson("COOKIE_REQUIRED", "This video is no longer available. Sign in required"),
            errorJson("YTDLP_ERROR", "yt-dlp timed out after 25s"),
            errorJson(
                "YTDLP_ERROR",
                "ERROR: [youtube] x: Private video. Sign in if you've been granted access to this video"
            ),
            errorJson("YTDLP_ERROR", "ERROR: [youtube] x: Video unavailable. Please try again"),
            errorJson("YTDLP_ERROR", "HTTP Error 403: Forbidden"),
            errorJson("YTDLP_ERROR", "Connection reset by peer")
        )
        cases.forEach { body ->
            val f = PrivateResolveClient.parseResponse(502, body) as ServerResolveOutcome.Failure
            assertFalse("must not be deleted: $body", f.status == PrivateResolveClient.STATUS_VIDEO_DELETED)
        }
        // 서버 API 자체의 404(엔드포인트 없음)도 삭제가 아니다.
        val api404 = PrivateResolveClient.parseResponse(404, "<html>not found</html>") as ServerResolveOutcome.Failure
        assertFalse(api404.status == PrivateResolveClient.STATUS_VIDEO_DELETED)
    }
}
