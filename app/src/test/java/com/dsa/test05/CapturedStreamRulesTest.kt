package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturedStreamRulesTest {

    private fun vp(
        itag: Int,
        range: String? = null,
        sabr: Boolean = false,
        ump: Boolean = false,
        mime: String? = null,
        sig: String = "SIGVALUE123",
        n: String = "NVAL456"
    ): String {
        val sb = StringBuilder("https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1799999999")
        sb.append("&ei=EITEST&ip=203.0.113.7&id=o-AHtestidXYZ&itag=$itag")
        if (mime != null) sb.append("&mime=$mime")
        sb.append("&source=youtube&requiressl=yes&sparams=expire,ei,ip,id,itag,source,requiressl,sig")
        sb.append("&sig=$sig&lsig=LSIGVAL123&n=$n&pot=POTTOKEN")
        if (range != null) sb.append("&range=$range")
        sb.append("&rn=7&rbuf=12345")
        if (sabr) sb.append("&sabr=1")
        if (ump) sb.append("&ump=1")
        return sb.toString()
    }

    private fun queryPairs(url: String): List<Pair<String, String>> {
        val q = url.substringAfter('?')
        return q.split('&').filter { it.isNotEmpty() }.map { seg ->
            val k = seg.substringBefore('=')
            val v = if (seg.contains('=')) seg.substringAfter('=') else ""
            k to v
        }
    }

    private fun format(
        itag: Int,
        mime: String = "",
        url: String = "",
        cipher: String = "",
        bitrate: Int = 0,
        height: Int = 0,
        qualityLabel: String = ""
    ): JSONObject = JSONObject().apply {
        put("itag", itag)
        put("url", url)
        put("signatureCipher", cipher)
        put("cipher", "")
        put("mimeType", mime)
        put("bitrate", bitrate)
        put("width", height * 16 / 9)
        put("height", height)
        put("fps", 30)
        put("qualityLabel", qualityLabel)
        put("audioQuality", if (mime.startsWith("audio/")) "AUDIO_QUALITY_MEDIUM" else "")
        put("audioSampleRate", if (mime.startsWith("audio/")) "48000" else "")
        put("contentLength", "1000000")
        put("approxDurationMs", "60000")
    }

    private fun response(
        status: String = "OK",
        formats: List<JSONObject> = emptyList(),
        adaptive: List<JSONObject> = emptyList()
    ): String = JSONObject().apply {
        put("found", true)
        put("status", status)
        put("reason", "")
        put("videoId", "dQw4w9WgXcQ")
        put(
            "streamingData",
            JSONObject().apply {
                put("formats", JSONArray(formats))
                put("adaptiveFormats", JSONArray(adaptive))
            }
        )
    }.toString()

    // ---------------------------------------------------------------- URL 판별

    @Test
    fun detectsVideoplaybackOnlyOnGooglevideo() {
        assertTrue(CapturedStreamRules.isVideoplaybackUrl(vp(137)))
        assertTrue(
            CapturedStreamRules.isVideoplaybackUrl(
                "https://googlevideo.com/videoplayback?itag=18"
            )
        )
        assertTrue(
            CapturedStreamRules.isVideoplaybackUrl(
                "http://rr3---sn-x.googlevideo.com/videoplayback?itag=22"
            )
        )

        // 다른 도메인
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("https://www.youtube.com/videoplayback?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("https://evilgooglevideo.com/videoplayback?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("https://googlevideo.com.evil.com/videoplayback?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("https://googlevideo.com/videoplayback2?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("https://googlevideo.com/other?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("ftp://rr1.googlevideo.com/videoplayback?itag=137"))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl(""))
        assertFalse(CapturedStreamRules.isVideoplaybackUrl("not a url"))
    }

    @Test
    fun normalizeRemovesOnlyRangeRnRbufAndPreservesSignatureParams() {
        val raw = vp(
            itag = 137,
            range = "0-1234567",
            mime = "video%2Fmp4",
            sig = "ABCDEF%3D%3D",
            n = "NXYZ"
        )
        val normalized = CapturedStreamRules.normalizePlaybackUrl(raw)
        assertNotNull(normalized)
        val before = queryPairs(raw)
        val after = queryPairs(normalized!!)

        val droppedKeys = setOf("range", "rn", "rbuf")
        assertTrue(after.none { it.first in droppedKeys })
        val expected = before.filter { it.first !in droppedKeys }
        assertEquals(expected, after)
        // 보호 대상 서명/인증 파라미터가 그대로 남아 있어야 합니다.
        val names = after.map { it.first }.toSet()
        listOf(
            "expire", "sig", "lsig", "n", "pot", "sparams", "id", "itag", "mime",
            "clen", "dur", "lmt", "mh", "mm", "mn", "ms", "mv", "mvi", "pl",
            "ip", "initcwndbps", "c", "cver", "requiressl", "source"
        ).forEach { key ->
            if (before.any { it.first == key }) {
                assertTrue("missing $key", names.contains(key))
                assertEquals(
                    before.first { it.first == key }.second,
                    after.first { it.first == key }.second
                )
            }
        }
        // 비정상 URL 은 정규화하지 않습니다.
        assertNull(CapturedStreamRules.normalizePlaybackUrl("https://www.youtube.com/videoplayback?itag=137"))
        assertNull(CapturedStreamRules.normalizePlaybackUrl("https://rr1.googlevideo.com/other?itag=137"))
    }

    @Test
    fun queryParamDecodesMimeAndFlags() {
        assertEquals("video/mp4", CapturedStreamRules.queryParam(vp(137, mime = "video%2Fmp4"), "mime"))
        assertEquals("137", CapturedStreamRules.queryParam(vp(137), "itag"))
        assertNull(CapturedStreamRules.queryParam(vp(137), "missing"))
    }

    // ---------------------------------------------------------------- 분류

    @Test
    fun classifiesStandardItagsAndMimeParam() {
        val v137 = CapturedStreamRules.classify(vp(137))!!
        assertTrue(v137.isVideo)
        assertFalse(v137.isAudio)
        assertFalse(v137.isMuxed)
        assertEquals(1080, v137.height)
        assertEquals("1080p", v137.qualityLabel)
        assertEquals("avc1", v137.codecFamily)

        val v248 = CapturedStreamRules.classify(vp(248))!!
        assertEquals(1080, v248.height)
        assertEquals("vp9", v248.codecFamily)

        val v399 = CapturedStreamRules.classify(vp(399))!!
        assertEquals(1080, v399.height)
        assertEquals("av01", v399.codecFamily)

        val v136 = CapturedStreamRules.classify(vp(136))!!
        assertEquals(720, v136.height)

        val v135 = CapturedStreamRules.classify(vp(135))!!
        assertEquals(480, v135.height)

        val v134 = CapturedStreamRules.classify(vp(134))!!
        assertEquals(360, v134.height)

        val a140 = CapturedStreamRules.classify(vp(140, mime = "audio%2Fmp4"))!!
        assertTrue(a140.isAudio)
        assertFalse(a140.isVideo)
        assertEquals("mp4a", a140.codecFamily)
        assertEquals(128_000, a140.bitrate)

        val a251 = CapturedStreamRules.classify(vp(251, mime = "audio%2Fwebm"))!!
        assertTrue(a251.isAudio)
        assertEquals("opus", a251.codecFamily)
        assertEquals(160_000, a251.bitrate)

        val p22 = CapturedStreamRules.classify(vp(22, mime = "video%2Fmp4"))!!
        assertTrue(p22.isVideo)
        assertTrue(p22.isMuxed)
        assertEquals(720, p22.height)
        assertEquals("avc1", p22.codecFamily)

        // 표준 itag 에 없는 번호라도 mime 파라미터로 오디오/비디오를 분류합니다.
        val unknownAudio = CapturedStreamRules.classify(vp(777, mime = "audio%2Fwebm"))!!
        assertTrue(unknownAudio.isAudio)
        assertEquals("opus", unknownAudio.codecFamily)

        assertNull(CapturedStreamRules.classify("https://www.youtube.com/videoplayback?itag=137"))
    }

    @Test
    fun crossMatchesStreamingDataMetadataForNonStandardItag() {
        val metas = mapOf(
            900 to StreamMeta(
                itag = 900,
                height = 1440,
                bitrate = 9_000_000,
                qualityLabel = "1440p60",
                mimeType = "video/mp4; codecs=\"avc1.640032\""
            ),
            901 to StreamMeta(
                itag = 901,
                height = 0,
                bitrate = 256_000,
                qualityLabel = "",
                mimeType = "audio/mp4; codecs=\"mp4a.40.2\""
            )
        )
        val v = CapturedStreamRules.classify(vp(900), metas)!!
        assertTrue(v.isVideo)
        assertEquals(1440, v.height)
        assertEquals("1440p60", v.qualityLabel)
        assertEquals("avc1", v.codecFamily)
        assertEquals(9_000_000, v.bitrate)

        val a = CapturedStreamRules.classify(vp(901, mime = "audio%2Fmp4"), metas)!!
        assertTrue(a.isAudio)
        assertEquals("mp4a", a.codecFamily)
        assertEquals(256_000, a.bitrate)
    }

    @Test
    fun filtersPlaybackHeadersToUaRefererOriginOnly() {
        val input = mapOf(
            "User-Agent" to "Mozilla/5.0 Test",
            "Referer" to "https://www.youtube.com/",
            "Origin" to "https://www.youtube.com",
            "Cookie" to "SAPISID=SECRET_COOKIE",
            "Authorization" to "Bearer SECRET",
            "X-Goog-Visitor-Id" to "SECRET_VISITOR"
        )
        val out = CapturedStreamRules.filterPlaybackHeaders(input)
        assertEquals(setOf("User-Agent", "Referer", "Origin"), out.keys)
        assertEquals("Mozilla/5.0 Test", out["User-Agent"])
        assertFalse(out.values.any { it.contains("SECRET") })
        assertTrue(CapturedStreamRules.filterPlaybackHeaders(null).isEmpty())
    }

    // ---------------------------------------------------------------- SABR/UMP

    @Test
    fun detectsSabrAndUmpFlags() {
        assertEquals(CapturedStreamRules.SabrFlag.NONE, CapturedStreamRules.sabrFlag(vp(137)))
        assertEquals(CapturedStreamRules.SabrFlag.SABR, CapturedStreamRules.sabrFlag(vp(137, sabr = true)))
        assertEquals(CapturedStreamRules.SabrFlag.UMP, CapturedStreamRules.sabrFlag(vp(137, ump = true)))
        assertEquals(
            CapturedStreamRules.SabrFlag.SABR_UMP,
            CapturedStreamRules.sabrFlag(vp(137, sabr = true, ump = true))
        )
        assertTrue(CapturedStreamRules.isSabrOrUmp(vp(137, sabr = true)))
        assertFalse(CapturedStreamRules.isSabrOrUmp(vp(137)))
    }

    @Test
    fun sabrOnlyUrlsAreSkippedAndReported() {
        val buffer = CapturedStreamBuffer(startMs = 0L)
        val r1 = buffer.record(vp(137, sabr = true), 100L)
        val r2 = buffer.record(vp(140, ump = true), 150L)
        assertEquals(CapturedStreamRules.RecordResult.SABR_SKIPPED, r1)
        assertEquals(CapturedStreamRules.RecordResult.SABR_SKIPPED, r2)
        assertTrue(buffer.sabrSeen)
        assertNull(buffer.bestVideo())
        assertNull(buffer.bestAudio())
        assertEquals(listOf(137, 140), buffer.seenItags())

        assertFalse(buffer.tick(9_499L).shouldFinalize)
        val tick = buffer.tick(9_500L)
        assertTrue(tick.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_SABR_ONLY, tick.status)
        assertNull(buffer.buildSelection())
    }

    // ---------------------------------------------------------------- 품질 상승 대기/교체

    @Test
    fun upgradesFromLowQualityToHighQualityWithinWaitWindow() {
        val metas = mapOf(
            137 to StreamMeta(137, 1080, 4_500_000, "1080p", "video/mp4; codecs=\"avc1.640028\""),
            136 to StreamMeta(136, 720, 2_500_000, "720p", "video/mp4; codecs=\"avc1.4d401f\""),
            134 to StreamMeta(134, 360, 600_000, "360p", "video/mp4; codecs=\"avc1.4d401e\""),
            140 to StreamMeta(140, 0, 128_000, "", "audio/mp4; codecs=\"mp4a.40.2\"")
        )
        val buffer = CapturedStreamBuffer(metas = metas, targetHeight = 1080, startMs = 0L)

        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(134), 100L))
        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(140, mime = "audio%2Fmp4"), 200L))
        assertEquals(360, buffer.bestVideo()!!.height)
        // 저화질 쌍이 잡혔지만 목표 미만 → 바로 확정하지 않고 더 기다립니다.
        assertFalse(buffer.tick(1_000L).shouldFinalize)
        assertTrue(buffer.tick(1_000L).hasPlayablePair)

        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(136), 1_500L))
        assertEquals(720, buffer.bestVideo()!!.height)
        assertFalse(buffer.tick(2_000L).shouldFinalize)

        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(137), 3_000L))
        assertEquals(1080, buffer.bestVideo()!!.height)
        // 목표 해상도 확보 후 settle(0.5초) 안에 확정.
        val early = buffer.tick(3_400L)
        assertFalse(early.shouldFinalize)
        val done = buffer.tick(3_500L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_OK, done.status)
        assertTrue(done.hasPlayablePair)

        val selection = buffer.buildSelection() as StreamSelection.Merged
        assertEquals(StreamSource.CAPTURED, selection.source)
        assertEquals(1080, selection.height)
        assertEquals("1080p", selection.qualityLabel)
        assertTrue(selection.videoUrl.contains("itag=137"))
        assertTrue(selection.audioUrl.contains("itag=140"))
        // 정규화된 URL 에 range/rn/rbuf 가 없어야 합니다.
        assertFalse(selection.videoUrl.contains("range="))
        assertFalse(selection.videoUrl.contains("rn="))
        assertFalse(selection.videoUrl.contains("rbuf="))
        assertTrue(selection.videoUrl.contains("sig=SIGVALUE123"))
        assertTrue(selection.videoUrl.contains("n=NVAL456"))
        assertTrue(selection.videoUrl.contains("pot=POTTOKEN"))
        assertEquals(listOf(1080, 720, 360), selection.qualities.map { it.height })
        assertEquals("avc1", selection.videoCodec)
        assertEquals("mp4a", selection.audioCodec)
    }

    @Test
    fun finalizesWithinHalfSecondOnceTargetReached() {
        val buffer = CapturedStreamBuffer(targetHeight = 720, startMs = 0L)
        buffer.record(vp(136), 500L)
        val noAudioYet = buffer.tick(900L)
        assertFalse(noAudioYet.shouldFinalize)
        assertFalse(noAudioYet.hasPlayablePair)

        buffer.record(vp(140, mime = "audio%2Fmp4"), 600L)
        assertFalse(buffer.tick(1_000L).shouldFinalize)
        val done = buffer.tick(1_100L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_OK, done.status)
    }

    @Test
    fun timesOutBelowTargetAfterUpgradeWaitAndUsesBestCaptured() {
        val buffer = CapturedStreamBuffer(targetHeight = 1080, startMs = 0L)
        buffer.record(vp(134), 100L)
        buffer.record(vp(140, mime = "audio%2Fmp4"), 200L)
        // firstPairAt=200, upgradeWait=5000 → deadline 5200
        val waiting = buffer.tick(5_199L)
        assertFalse(waiting.shouldFinalize)
        val done = buffer.tick(5_200L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_TIMEOUT_BELOW_TARGET, done.status)
        val selection = buffer.buildSelection() as StreamSelection.Merged
        assertEquals(360, selection.height)
        assertEquals(StreamSource.CAPTURED, selection.source)
    }

    @Test
    fun timesOutWithNoPairAsTimeout() {
        val buffer = CapturedStreamBuffer(targetHeight = 1080, startMs = 0L)
        buffer.record(vp(137), 100L) // 오디오 없음
        assertFalse(buffer.tick(9_499L).shouldFinalize)
        val done = buffer.tick(9_500L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_TIMEOUT, done.status)
        assertFalse(done.hasPlayablePair)
        assertNull(buffer.buildSelection())
    }

    @Test
    fun hardTimeoutCapsWaitEvenIfTargetNotReached() {
        val buffer = CapturedStreamBuffer(targetHeight = 1080, startMs = 0L)
        buffer.record(vp(136), 4_900L)
        buffer.record(vp(140, mime = "audio%2Fmp4"), 5_000L)
        // pairAt=5000 + 5000 = 10000 이지만 hardTimeout 9500 이 먼저입니다.
        assertFalse(buffer.tick(9_499L).shouldFinalize)
        val done = buffer.tick(9_500L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_TIMEOUT_BELOW_TARGET, done.status)
        assertEquals(720, (buffer.buildSelection() as StreamSelection.Merged).height)
    }

    @Test
    fun muxedProgressiveCapturePlaysWithoutSeparateAudio() {
        val buffer = CapturedStreamBuffer(targetHeight = 720, startMs = 0L)
        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(22, mime = "video%2Fmp4"), 100L))
        assertFalse(buffer.tick(500L).shouldFinalize)
        val done = buffer.tick(600L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_OK, done.status)
        val selection = buffer.buildSelection() as StreamSelection.Progressive
        assertEquals(StreamSource.CAPTURED, selection.source)
        assertEquals(720, selection.height)
        assertTrue(selection.url.contains("itag=22"))
    }

    @Test
    fun capturedAudioPrefersHighestBitrate() {
        val buffer = CapturedStreamBuffer(targetHeight = 720, startMs = 0L)
        buffer.record(vp(136), 100L)
        buffer.record(vp(140, mime = "audio%2Fmp4"), 110L)
        buffer.record(vp(251, mime = "audio%2Fwebm"), 120L)
        val selection = buffer.buildSelection() as StreamSelection.Merged
        assertEquals("opus", selection.audioCodec)
        assertTrue(selection.audioUrl.contains("itag=251"))
    }

    @Test
    fun chooseBetterComparesHeightAndPrefersCapturedOnTie() {
        fun prog(height: Int, source: StreamSource) = StreamSelection.Progressive(
            url = "https://rr1.googlevideo.com/videoplayback?itag=x",
            height = height,
            qualityLabel = "${height}p",
            codec = "avc1",
            qualities = listOf(QualityOption(height, "${height}p")),
            autoHeight = height,
            autoLabel = "${height}p",
            source = source
        )

        val captured480 = prog(480, StreamSource.CAPTURED)
        val direct360 = prog(360, StreamSource.DIRECT)
        val direct720 = prog(720, StreamSource.DIRECT)
        val direct480 = prog(480, StreamSource.DIRECT)

        assertEquals(captured480, CapturedStreamRules.chooseBetter(captured480, direct360))
        assertEquals(direct720, CapturedStreamRules.chooseBetter(captured480, direct720))
        assertEquals(captured480, CapturedStreamRules.chooseBetter(captured480, direct480))
        assertEquals(direct360, CapturedStreamRules.chooseBetter(null, direct360))
        assertNull(CapturedStreamRules.chooseBetter(null, StreamSelection.WebFallback(StreamSelector.REASON_NO_PLAIN_URL)))
    }

    // ---------------------------------------------------------------- 진단

    @Test
    fun diagnosticsLogHasRequiredKeysAndNoSecrets() {
        val log = PlaybackDiagnostics(
            id = "dQw4w9WgXcQ",
            stage = "2",
            status = CapturedStreamRules.STATUS_SABR_ONLY,
            cipherCount = 14,
            maxAvailHeight = 1080,
            capturedItags = listOf(137, 140, 137),
            sabrSeen = true,
            error = "ERROR_CODE_IO_BAD_HTTP_STATUS",
            extractAttempt = 2,
            pageUrlHost = "m",
            extractFound = true,
            videoPlayState = "playing",
            captureCount = 5,
            webCaptureCount = 1,
            swCaptureCount = 2,
            perfCaptureCount = 2,
            swSupported = true,
            resEntryCount = 10,
            playerHost = "googlevideo",
            prefetch = "HIT"
        ).toShortLog()

        val expectedPrefix = "id=dQw4w9WgXcQ stage=2 status=SABR_ONLY cipherCount=14 " +
            "maxAvailHeight=1080 capturedItags=137,140 sabrSeen=true error=ERROR_CODE_IO_BAD_HTTP_STATUS " +
            "extractAttempt=2 pageUrlHost=m extractFound=true videoPlayState=playing captureCount=5 " +
            "webCaptureCount=1 swCaptureCount=2 perfCaptureCount=2 swSupported=true " +
            "resEntryCount=10 playerHost=googlevideo prefetch=HIT phoneIT=none startupMs=0"
        assertEquals(expectedPrefix, log)

        val keys = listOf(
            "id=", "stage=", "status=", "cipherCount=", "maxAvailHeight=", "capturedItags=",
            "sabrSeen=", "error=", "extractAttempt=", "pageUrlHost=", "extractFound=",
            "videoPlayState=", "captureCount=", "webCaptureCount=", "swCaptureCount=",
            "perfCaptureCount=", "swSupported=", "resEntryCount=", "playerHost=", "prefetch=", "phoneIT=", "startupMs="
        )
        keys.forEach { assertTrue("missing $it", log.contains(it)) }

        listOf("https://", "http://", "sig=", "Cookie", "SAPISID", "pot=", "sparams", "SIGVALUE").forEach {
            assertFalse("leaked $it", log.contains(it))
        }
    }

    @Test
    fun diagnosticsSanitizesUnexpectedTokens() {
        val log = PlaybackDiagnostics(
            id = "abc/../https://evil?id=x",
            stage = "2 / https://x.y",
            status = "sig=SECRET&Cookie=1",
            error = "Bearer SECRET_TOKEN",
            pageUrlHost = "https://evil.com/watch?v=x&sig=SECRET",
            videoPlayState = "Cookie=1;playing",
            extractAttempt = 99,
            captureCount = -5,
            webCaptureCount = -1,
            swCaptureCount = -2,
            perfCaptureCount = -3,
            resEntryCount = -4,
            playerHost = "https://evil.com/videoplayback?sig=SECRET&Cookie=1",
            prefetch = "HIT;Cookie=1 https://evil.com"
        ).toShortLog()
        assertFalse(log.contains("://"))
        assertFalse(log.contains("sig="))
        assertFalse(log.contains("Cookie="))
        assertFalse(log.contains("Bearer "))
        // 새 진단 필드는 허용된 토큰만 남기고 나머지는 빈 값/기본값으로 버립니다.
        assertTrue(log.contains("extractAttempt=2"))
        assertTrue(log.contains("pageUrlHost= "))
        assertTrue(log.contains("videoPlayState=missing"))
        assertTrue(log.contains("captureCount=0"))
        assertTrue(log.contains("webCaptureCount=0"))
        assertTrue(log.contains("swCaptureCount=0"))
        assertTrue(log.contains("perfCaptureCount=0"))
        assertTrue(log.contains("resEntryCount=0"))
        assertTrue(log.contains("playerHost=none"))
        assertTrue(log.contains("prefetch=none"))
    }

    @Test
    fun diagnosticsDefaultsAreSafe() {
        val log = PlaybackDiagnostics().toShortLog()
        assertTrue(log.contains("extractAttempt=0"))
        assertTrue(log.contains("pageUrlHost= "))
        assertTrue(log.contains("extractFound=false"))
        assertTrue(log.contains("videoPlayState=missing"))
        assertTrue(log.contains("captureCount=0"))
        assertTrue(log.contains("webCaptureCount=0"))
        assertTrue(log.contains("swCaptureCount=0"))
        assertTrue(log.contains("perfCaptureCount=0"))
        assertTrue(log.contains("swSupported=false"))
        assertTrue(log.contains("resEntryCount=0"))
        assertTrue(log.contains("playerHost=none"))
        assertTrue(log.contains("prefetch=none"))
    }

    @Test
    fun pageHostTokenKeepsOnlyHostTokenWithoutUrl() {
        assertEquals("www", CapturedStreamRules.pageHostToken("https://www.youtube.com/watch?v=abc123&sig=SECRET"))
        assertEquals("www", CapturedStreamRules.pageHostToken("https://youtube.com/watch?v=abc123"))
        assertEquals("m", CapturedStreamRules.pageHostToken("https://m.youtube.com/watch?v=abc123&t=30s"))
        assertEquals("other", CapturedStreamRules.pageHostToken("https://accounts.google.com/ServiceLogin?x=1"))
        assertEquals("", CapturedStreamRules.pageHostToken(""))
        assertEquals("", CapturedStreamRules.pageHostToken("not a url"))
        // 정규화는 화이트리스트만 허용합니다.
        assertEquals("www", CapturedStreamRules.normalizeHostToken(" WWW "))
        assertEquals("m", CapturedStreamRules.normalizeHostToken("m"))
        assertEquals("other", CapturedStreamRules.normalizeHostToken("other"))
        assertEquals("", CapturedStreamRules.normalizeHostToken("www.youtube.com/watch?v=x"))
        assertEquals("", CapturedStreamRules.normalizeHostToken(null))
    }

    @Test
    fun normalizePlayStateWhitelistsOnlyThreeTokens() {
        assertEquals("playing", CapturedStreamRules.normalizePlayState("playing"))
        assertEquals("paused", CapturedStreamRules.normalizePlayState(" PAUSED "))
        assertEquals("missing", CapturedStreamRules.normalizePlayState("missing"))
        assertEquals("missing", CapturedStreamRules.normalizePlayState("playing;Cookie=1"))
        assertEquals("missing", CapturedStreamRules.normalizePlayState(""))
        assertEquals("missing", CapturedStreamRules.normalizePlayState(null))
    }

    @Test
    fun preCaptureRequestsPromoteToStage2WhenExtractNotFound() {
        // 추출 실패 + 가로챈 요청 있음 → Stage 2 로 즉시 승격.
        assertTrue(CapturedStreamRules.shouldPromotePreCaptureToStage2(extractFound = false, preCaptureCount = 1))
        assertTrue(CapturedStreamRules.shouldPromotePreCaptureToStage2(extractFound = false, preCaptureCount = 24))
        // 추출 성공 시에는 승격하지 않습니다(정상 Stage 1 흐름 유지).
        assertFalse(CapturedStreamRules.shouldPromotePreCaptureToStage2(extractFound = true, preCaptureCount = 3))
        // 가로챈 요청이 없으면 승격하지 않습니다(재시도/폴백).
        assertFalse(CapturedStreamRules.shouldPromotePreCaptureToStage2(extractFound = false, preCaptureCount = 0))
        assertFalse(CapturedStreamRules.shouldPromotePreCaptureToStage2(extractFound = false, preCaptureCount = -1))
    }

    // ---------------------------------------------------------------- Stage 1 -> Stage 2 판단

    @Test
    fun streamSelectorInventoryAndStage2Decision() {
        val cipher137 = "s=abc&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback"
        val cipher140 = "s=def&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback"

        val v137 = format(137, "video/mp4; codecs=\"avc1.640028\"", cipher = cipher137, bitrate = 4_500_000, height = 1080, qualityLabel = "1080p")
        val a140 = format(140, "audio/mp4; codecs=\"mp4a.40.2\"", cipher = cipher140, bitrate = 128_000)

        // 1) cipher 만 있음 → WebFallback(NO_PLAIN_URL) → Stage 2 진입.
        val allCipher = response(adaptive = listOf(v137, a140))
        val sel1 = StreamSelector.select(allCipher)
        assertTrue(sel1 is StreamSelection.WebFallback)
        assertEquals(StreamSelector.REASON_NO_PLAIN_URL, (sel1 as StreamSelection.WebFallback).reason)
        assertTrue(StreamSelector.shouldTryStage2(allCipher, sel1))
        val inv1 = StreamSelector.inventory(allCipher)
        assertEquals(2, inv1.cipherCount)
        assertEquals(1080, inv1.maxAvailableHeight)
        assertEquals(1080, inv1.maxCipherVideoHeight)
        assertEquals(1080, inv1.metaByItag[137]!!.height)
        assertEquals("video/mp4; codecs=\"avc1.640028\"", inv1.metaByItag[137]!!.mimeType)
        assertEquals(StreamSource.DIRECT, (StreamSelector.select(response(
            adaptive = listOf(
                format(137, "video/mp4; codecs=\"avc1.640028\"", url = "https://rr1.googlevideo.com/videoplayback?itag=137", height = 1080, qualityLabel = "1080p"),
                format(140, "audio/mp4; codecs=\"mp4a.40.2\"", url = "https://rr1.googlevideo.com/videoplayback?itag=140", bitrate = 128_000)
            )
        )) as StreamSelection.Merged).source)

        // 2) 평문 360p progressive 뿐 + cipher 1080p → Stage 2 진입.
        val p18 = format(18, "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"", url = "https://rr1.googlevideo.com/videoplayback?itag=18", bitrate = 500_000, height = 360, qualityLabel = "360p")
        val lowPlain = response(formats = listOf(p18), adaptive = listOf(v137, a140))
        val sel2 = StreamSelector.select(lowPlain)
        assertTrue(sel2 is StreamSelection.Progressive)
        assertEquals(360, sel2.height)
        assertTrue(StreamSelector.shouldTryStage2(lowPlain, sel2))

        // 3) 평문 480p +(cipher 1080p) → Stage 2 진입 (<=480p).
        val v135plain = format(135, "video/mp4; codecs=\"avc1.4d401e\"", url = "https://rr1.googlevideo.com/videoplayback?itag=135", bitrate = 1_100_000, height = 480, qualityLabel = "480p")
        val a140plain = format(140, "audio/mp4; codecs=\"mp4a.40.2\"", url = "https://rr1.googlevideo.com/videoplayback?itag=140", bitrate = 128_000)
        val lowMerged = response(adaptive = listOf(v135plain, a140plain, v137))
        val sel3 = StreamSelector.select(lowMerged) as StreamSelection.Merged
        assertEquals(480, sel3.height)
        assertTrue(StreamSelector.shouldTryStage2(lowMerged, sel3))

        // 4) 평문 720p 이상 → Stage 1 즉시 재생(Stage 2 안 함).
        val v136plain = format(136, "video/mp4; codecs=\"avc1.4d401f\"", url = "https://rr1.googlevideo.com/videoplayback?itag=136", bitrate = 2_500_000, height = 720, qualityLabel = "720p")
        val hdPlain = response(adaptive = listOf(v136plain, a140plain, v137))
        val sel4 = StreamSelector.select(hdPlain) as StreamSelection.Merged
        assertEquals(720, sel4.height)
        assertFalse(StreamSelector.shouldTryStage2(hdPlain, sel4))

        // 5) cipher 가 전혀 없으면 저화질이어도 Stage 2 진입 안 함.
        val plainOnly = response(formats = listOf(p18))
        val sel5 = StreamSelector.select(plainOnly) as StreamSelection.Progressive
        assertFalse(StreamSelector.shouldTryStage2(plainOnly, sel5))

        // 6) playabilityStatus != OK → Stage 2 안 함.
        val notPlayable = response(status = "LOGIN_REQUIRED", adaptive = listOf(v137, a140))
        val sel6 = StreamSelector.select(notPlayable)
        assertFalse(StreamSelector.shouldTryStage2(notPlayable, sel6))
    }

    @Test
    fun targetHeightRules() {
        assertEquals(2160, CapturedStreamRules.targetHeightFor(2160))
        assertEquals(2160, CapturedStreamRules.targetHeightFor(4320))
        assertEquals(1440, CapturedStreamRules.targetHeightFor(1440))
        assertEquals(1080, CapturedStreamRules.targetHeightFor(1080))
        assertEquals(720, CapturedStreamRules.targetHeightFor(720))
        assertEquals(720, CapturedStreamRules.targetHeightFor(0))
        assertEquals(480, CapturedStreamRules.targetHeightFor(480))
    }

    // ---------------------------------------------------------------- 4K(2160p) / 1440p / 8K

    @Test
    fun classifies4k1440pAnd8kItags() {
        val v266 = CapturedStreamRules.classify(vp(266))!!
        assertTrue(v266.isVideo)
        assertEquals(2160, v266.height)
        assertEquals("avc1", v266.codecFamily)

        val v313 = CapturedStreamRules.classify(vp(313))!!
        assertEquals(2160, v313.height)
        assertEquals("vp9", v313.codecFamily)

        val v315 = CapturedStreamRules.classify(vp(315))!!
        assertEquals(2160, v315.height)
        assertEquals("2160p60", v315.qualityLabel)
        assertEquals("vp9", v315.codecFamily)

        val v304 = CapturedStreamRules.classify(vp(304))!!
        assertEquals(2160, v304.height)
        assertEquals("vp9", v304.codecFamily)

        val v401 = CapturedStreamRules.classify(vp(401))!!
        assertEquals(2160, v401.height)
        assertEquals("av01", v401.codecFamily)

        val v264 = CapturedStreamRules.classify(vp(264))!!
        assertEquals(1440, v264.height)
        assertEquals("avc1", v264.codecFamily)

        val v271 = CapturedStreamRules.classify(vp(271))!!
        assertEquals(1440, v271.height)
        assertEquals("vp9", v271.codecFamily)

        val v308 = CapturedStreamRules.classify(vp(308))!!
        assertEquals(1440, v308.height)
        assertEquals("1440p60", v308.qualityLabel)
        assertEquals("vp9", v308.codecFamily)

        val v400 = CapturedStreamRules.classify(vp(400))!!
        assertEquals(1440, v400.height)
        assertEquals("av01", v400.codecFamily)

        val v571 = CapturedStreamRules.classify(vp(571))!!
        assertEquals(4320, v571.height)
        assertEquals("av01", v571.codecFamily)

        val v702 = CapturedStreamRules.classify(vp(702))!!
        assertEquals(4320, v702.height)
        assertEquals("4320p60", v702.qualityLabel)
        assertEquals("av01", v702.codecFamily)
    }

    @Test
    fun selects4kOver1080AndPrefersAvc1ThenVp9ThenAv01AtSameHeight() {
        val buffer = CapturedStreamBuffer(
            targetHeight = CapturedStreamRules.targetHeightFor(2160),
            startMs = 0L
        )
        assertEquals(2160, buffer.targetHeight)
        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(137), 100L))
        assertEquals(
            CapturedStreamRules.RecordResult.ACCEPTED,
            buffer.record(vp(140, mime = "audio%2Fmp4"), 120L)
        )
        // 1080p 쌍만 있으면 목표(2160) 미만 → 확정하지 않고 더 높은 화질을 기다립니다.
        assertFalse(buffer.tick(1_000L).shouldFinalize)
        assertEquals(1080, buffer.bestVideo()!!.height)

        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(401), 1_500L))
        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(313), 1_600L))
        assertEquals(CapturedStreamRules.RecordResult.ACCEPTED, buffer.record(vp(266), 1_700L))
        val best = buffer.bestVideo()!!
        assertEquals(2160, best.height)
        // 같은 2160p 안에서는 avc1(266) > vp9(313) > av01(401) 우선입니다.
        assertEquals(266, best.itag)
        assertEquals("avc1", best.codecFamily)

        val done = buffer.tick(2_200L)
        assertTrue(done.shouldFinalize)
        assertEquals(CapturedStreamRules.STATUS_OK, done.status)
        val selection = buffer.buildSelection() as StreamSelection.Merged
        assertEquals(2160, selection.height)
        assertEquals("2160p", selection.qualityLabel)
        assertEquals("avc1", selection.videoCodec)
        assertTrue(selection.videoUrl.contains("itag=266"))
        assertEquals(listOf(2160, 1080), selection.qualities.map { it.height })
        assertEquals(2160, selection.autoHeight)

        // 4K 후보가 vp9 뿐이어도 2160p 를 고릅니다.
        val vp9Only = CapturedStreamBuffer(targetHeight = 2160, startMs = 0L)
        vp9Only.record(vp(137), 100L)
        vp9Only.record(vp(313), 110L)
        vp9Only.record(vp(140, mime = "audio%2Fmp4"), 120L)
        val vp9Sel = vp9Only.buildSelection() as StreamSelection.Merged
        assertEquals(2160, vp9Sel.height)
        assertEquals("vp9", vp9Sel.videoCodec)

        // 1080p60(itag 299) 보다 해상도가 높은 2160p30(itag 313) 을 우선합니다.
        val resolutionFirst = CapturedStreamBuffer(targetHeight = 2160, startMs = 0L)
        resolutionFirst.record(vp(299), 100L)
        resolutionFirst.record(vp(313), 110L)
        resolutionFirst.record(vp(140, mime = "audio%2Fmp4"), 120L)
        assertEquals(2160, resolutionFirst.bestVideo()!!.height)
    }

    // ---------------------------------------------------------------- performance resource 헬퍼

    @Test
    fun parsePerformanceResourcesNormalizesFiltersAndDeduplicates() {
        val u137 = vp(137, range = "0-999")
        val u313 = vp(313, range = "0-4095")
        val payload = JSONObject().apply {
            put("n", 42)
            put("ph", "googlevideo")
            put(
                "u",
                JSONArray(
                    listOf(
                        u137,
                        u137,
                        "https://www.youtube.com/watch?v=abc",
                        "https://evilgooglevideo.com/videoplayback?itag=137",
                        u313,
                        "not a url"
                    )
                )
            )
        }.toString()
        val result = CapturedStreamRules.parsePerformanceResources(payload)
        assertEquals(42, result.resourceEntryCount)
        assertEquals("googlevideo", result.playerHost)
        assertEquals(2, result.videoplaybackUrls.size)
        assertTrue(result.videoplaybackUrls[0].contains("itag=137"))
        assertFalse(result.videoplaybackUrls[0].contains("range="))
        assertFalse(result.videoplaybackUrls[0].contains("rn="))
        assertFalse(result.videoplaybackUrls[0].contains("rbuf="))
        assertTrue(result.videoplaybackUrls[0].contains("sig=SIGVALUE123"))
        assertTrue(result.videoplaybackUrls[1].contains("itag=313"))

        val limited = CapturedStreamRules.parsePerformanceResources(payload, maxUrls = 1)
        assertEquals(1, limited.videoplaybackUrls.size)

        // URL 배열만 온 경우와, 문자열로 한 번 더 감싼 경우도 허용합니다.
        val arrayOnly = JSONArray(listOf(u137, u313)).toString()
        val r2 = CapturedStreamRules.parsePerformanceResources(arrayOnly)
        assertEquals(2, r2.resourceEntryCount)
        assertEquals(2, r2.videoplaybackUrls.size)
        assertEquals("none", r2.playerHost)

        val quoted = CapturedStreamRules.parsePerformanceResources(JSONObject.quote(payload))
        assertEquals(42, quoted.resourceEntryCount)
        assertEquals(2, quoted.videoplaybackUrls.size)
        assertEquals("googlevideo", quoted.playerHost)
    }

    @Test
    fun parsePerformanceResourcesIsSafeOnInvalidOrHostileInput() {
        val empty = CapturedStreamRules.parsePerformanceResources(null)
        assertEquals(0, empty.resourceEntryCount)
        assertTrue(empty.videoplaybackUrls.isEmpty())
        assertEquals("none", empty.playerHost)

        val invalid = CapturedStreamRules.parsePerformanceResources("{not json")
        assertEquals(0, invalid.resourceEntryCount)
        assertTrue(invalid.videoplaybackUrls.isEmpty())
        assertEquals("none", invalid.playerHost)

        val hostile = JSONObject().apply {
            put("n", -5)
            put("ph", "https://evil.com/watch?v=x&sig=SECRET&Cookie=1")
            put("u", JSONArray(listOf("https://www.youtube.com/videoplayback?itag=137")))
        }.toString()
        val r = CapturedStreamRules.parsePerformanceResources(hostile)
        assertEquals(0, r.resourceEntryCount)
        assertEquals("none", r.playerHost)
        assertTrue(r.videoplaybackUrls.isEmpty())

        assertEquals("googlevideo", CapturedStreamRules.normalizePlayerHost(" GOOGLEVIDEO "))
        assertEquals("other", CapturedStreamRules.normalizePlayerHost("other"))
        assertEquals("none", CapturedStreamRules.normalizePlayerHost("googlevideo.com/videoplayback?x=1"))
        assertEquals("none", CapturedStreamRules.normalizePlayerHost(null))
    }
}
