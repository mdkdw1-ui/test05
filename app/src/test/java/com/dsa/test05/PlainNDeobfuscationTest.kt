package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicLong

/**
 * v1.50: 2026-12-28 01:20 실기기 로그에서 `st=OK`(평문 URL) 응답이 EJS_S 없이 원문 `n`(nLen=16) 그대로
 * 나가 pos=0 부터 403 이 났고, EJS 로 `n` 을 변환한 CIPHER_ONLY 경로(nLen=14)만 206 으로 재생됐습니다.
 * 평문 URL 채택 직전에 `n` 을 변환(`[PHONE_N]`)하는 수정과, 잘 작동하던 CIPHER_ONLY fast-start 경로가
 * 그대로인지 검증합니다.
 */
class PlainNDeobfuscationTest {

    private val videoId = "76O19ZlJidM"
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

    private class FakeDecipher(private val fail: Boolean = false) : PhoneCipherDecipher {
        var sigCalls = 0
        var nCalls = 0
        override fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String {
            sigCalls++
            return "DECIPHERED_$obfuscatedSig"
        }

        override fun deobfuscateThrottling(videoId: String, url: String): String {
            nCalls++
            if (fail) throw IllegalStateException("EJS_SOLVE_N")
            return url.replace(Regex("([?&])n=[^&]+"), "$1n=SOLVED_N")
        }
    }

    private fun format(
        itag: Int,
        mime: String,
        url: String = "",
        cipher: String = "",
        bitrate: Int = 0,
        height: Int = 0,
        width: Int = 0,
        qualityLabel: String = ""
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
        put("audioQuality", "")
        put("audioSampleRate", if (mime.startsWith("audio/")) "48000" else "")
        put("contentLength", "1000000")
        put("approxDurationMs", "60000")
    }

    private fun video(
        itag: Int,
        height: Int,
        url: String = "",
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
        url: String = "",
        cipher: String = ""
    ): JSONObject = format(
        itag = itag,
        mime = "audio/mp4; codecs=\"mp4a.40.2\"",
        url = url,
        cipher = cipher,
        bitrate = 128_000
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

    private fun cipherOf(sig: String, rawUrl: String, sp: String = "sig"): String =
        "s=${URLEncoder.encode(sig, "UTF-8")}&sp=$sp&url=${URLEncoder.encode(rawUrl, "UTF-8")}"

    /** 실기기 01:20 로그의 `st=OK` TVHTML5 itag=18 평문 URL: sig 는 있고 n 은 원문 16자(`RAW_N_16CHARS01`). */
    private fun stOkFast360WithRawN(): String = playerJson(
        formats = listOf(
            video(18, 360, "https://rr5.googlevideo.com/videoplayback?itag=18&n=RAW_N_16CHARS01&sig=RAW_SIG_104")
        ),
        adaptive = emptyList()
    )

    /** 실기기 로그의 같은 영상 WEB 후보처럼 CIPHER_ONLY(itag=18)만 돌려주는 응답. */
    private fun cipherOnly360Json(): String = playerJson(
        formats = listOf(
            video(
                18, 360,
                cipher = cipherOf(
                    "CIPHER_SECRET_18",
                    "https://rr5.googlevideo.com/videoplayback?itag=18&n=RAW_CIPHER_N&sig=RAW_SIG_SECRET"
                )
            )
        ),
        adaptive = emptyList()
    )

    private fun stOkFast360WithoutN(): String = playerJson(
        formats = listOf(
            video(18, 360, "https://rr1.googlevideo.com/videoplayback?itag=18&sig=FAST_SECRET_18")
        ),
        adaptive = emptyList()
    )

    private fun stOkHd720WithRawN(): String = playerJson(
        formats = emptyList(),
        adaptive = listOf(
            video(136, 720, "https://rr2.googlevideo.com/videoplayback?itag=136&n=RAW_VIDEO_N&sig=VIDEO_SECRET_136"),
            audio(140, "https://rr2.googlevideo.com/videoplayback?itag=140&n=RAW_AUDIO_N&sig=AUDIO_SECRET_140")
        )
    )

    private fun clientNameOf(body: String): String =
        JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")

    private fun ok(body: String): ServerHttpResult = ServerHttpResult(statusCode = 200, body = body)

    // ---------------------------------------------------------------- ① st=OK fast-start 평문 URL 도 n 변환

    @Test
    fun stOkFastStartPlainUrlDeobfuscatesNBeforeAdoption() {
        // 실기기 01:20 실패 로그와 같은 구성: TVHTML5 st=OK 평문, WEB 만 CIPHER_ONLY.
        val clock = AtomicLong(1_000_000L)
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = clientNameOf(body)
            calls.add(name)
            when (name) {
                "TVHTML5" -> ok(stOkFast360WithRawN())
                "MWEB" -> ok(stOkFast360WithRawN())
                "WEB" -> ok(cipherOnly360Json())
                else -> ok(stOkFast360WithRawN())
            }
        }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            fastStart360 = true
        )
        assertTrue("expected Success but was $outcome", outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals("TVHTML5", okRes.client)
        assertEquals(360, okRes.height)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        val sel = okRes.selection as StreamSelection.Progressive
        assertTrue("n should be transformed: ${sel.url}", sel.url.contains("n=SOLVED_N"))
        assertFalse("raw n must not remain: ${sel.url}", sel.url.contains("RAW_N_16CHARS01"))
        assertTrue("sig must stay: ${sel.url}", sel.url.contains("sig=RAW_SIG_104"))
        assertTrue("itag=18 must stay: ${sel.url}", sel.url.contains("itag=18"))
        // progressive 보조 후보도 같은 URL 로 맞춰집니다.
        assertTrue(okRes.progressive != null && okRes.progressive!!.url == sel.url)
        // 평문 URL 은 EJS 이름/서명 복호화 없이 n 변환만 1회 합니다.
        assertEquals(1, decipher.nCalls)
        assertEquals(0, decipher.sigCalls)
        val lines = PlaybackDebugLog.snapshot()
        assertTrue(lines.joinToString("\n"), lines.any { it.contains("[PHONE_N]") && it.contains("c=TVHTML5") && it.contains("n=1") })
        // 평문 n 변환은 EJS 이름/서명 복호화([EJS_S]) 없이 [PHONE_N] 한 줄로만 남습니다.
        assertFalse(lines.any { it.contains("[EJS_S]") })
    }

    // ---------------------------------------------------------------- ② 순차 경로도 동일

    @Test
    fun sequentialStOkPlainUrlAlsoDeobfuscatesN() {
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(stOkFast360WithRawN()) }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            decipher = decipher,
            excludeClients = setOf("MWEB", "WEB", "WEB_CREATOR"),
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        val sel = okRes.selection as StreamSelection.Progressive
        assertTrue(sel.url.contains("n=SOLVED_N"))
        assertFalse(sel.url.contains("RAW_N_16CHARS01"))
        assertEquals(1, decipher.nCalls)
        assertTrue(PlaybackDebugLog.snapshot().any { it.contains("[PHONE_N]") })
    }

    // ---------------------------------------------------------------- ③ st=OK HD Merged 는 비디오·오디오 모두 n 변환

    @Test
    fun stOkHdMergedPlainUrlsDeobfuscateBothVideoAndAudioN() {
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(stOkHd720WithRawN()) }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            fastStart360 = true
        )
        assertTrue("expected Success but was $outcome", outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertFalse(okRes.fastStart)
        assertEquals(720, okRes.height)
        assertEquals(StreamSource.PHONE, okRes.selection.source)
        val merged = okRes.selection as StreamSelection.Merged
        assertTrue("video n: ${merged.videoUrl}", merged.videoUrl.contains("n=SOLVED_N"))
        assertFalse("video raw n: ${merged.videoUrl}", merged.videoUrl.contains("RAW_VIDEO_N"))
        assertTrue("audio n: ${merged.audioUrl}", merged.audioUrl.contains("n=SOLVED_N"))
        assertFalse("audio raw n: ${merged.audioUrl}", merged.audioUrl.contains("RAW_AUDIO_N"))
        assertEquals(2, decipher.nCalls)
        assertTrue(PlaybackDebugLog.snapshot().any { it.contains("[PHONE_N]") && it.contains("fs=0") })
    }

    // ---------------------------------------------------------------- ④ n 이 없는 평문 URL 은 건드리지 않음

    @Test
    fun stOkPlainUrlWithoutNIsAdoptedUnchanged() {
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(stOkFast360WithoutN()) }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val sel = (outcome as PhoneInnerTubeOutcome.Success).selection as StreamSelection.Progressive
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=18&sig=FAST_SECRET_18", sel.url)
        assertEquals(0, decipher.nCalls)
        assertFalse(PlaybackDebugLog.snapshot().any { it.contains("[PHONE_N]") })
    }

    // ---------------------------------------------------------------- ⑤ n 변환 실패 시 원래 URL 유지(크래시 없음)

    @Test
    fun nDeobfuscationFailureKeepsOriginalUrl() {
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(stOkFast360WithRawN()) }
        val decipher = FakeDecipher(fail = true)
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val sel = (outcome as PhoneInnerTubeOutcome.Success).selection as StreamSelection.Progressive
        assertTrue(sel.url.contains("RAW_N_16CHARS01"))
        assertEquals(1, decipher.nCalls)
        assertFalse(PlaybackDebugLog.snapshot().any { it.contains("[PHONE_N]") })
    }

    // ---------------------------------------------------------------- ⑥ CIPHER_ONLY fast-start 경로는 그대로(회귀 방지)

    @Test
    fun cipherOnlyFastStartPathStillDeciphersOnceWithoutPlainNPass() {
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(cipherOnly360Json()) }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals("TVHTML5", okRes.client)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        val sel = okRes.selection as StreamSelection.Progressive
        assertTrue(sel.url.contains("sig=DECIPHERED_CIPHER_SECRET_18"))
        assertTrue(sel.url.contains("n=SOLVED_N"))
        assertEquals(1, decipher.sigCalls)
        assertEquals(1, decipher.nCalls)
        // 평문 채택 단계([PHONE_N])는 끼어들지 않습니다.
        assertFalse(PlaybackDebugLog.snapshot().any { it.contains("[PHONE_N]") })
        assertTrue(PlaybackDebugLog.snapshot().any { it.contains("[CIPHER]") && it.contains("fs=1") })
    }

    // ---------------------------------------------------------------- ⑦ 403 복구 재해석(preferHeight=360) 경로도 n 변환

    @Test
    fun recoveryPreferHeight360StOkPlainUrlDeobfuscatesNAndKeepsItag18() {
        val clock = AtomicLong(1_000_000L)
        val calls = java.util.Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            calls.add(clientNameOf(body))
            ok(stOkFast360WithRawN())
        }
        val decipher = FakeDecipher()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            preferHeight = 360,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = decipher,
            excludeClients = setOf("TVHTML5"),
            fastStart360 = true
        )
        assertTrue("expected Success but was $outcome", outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals("MWEB", okRes.client)
        assertFalse(calls.contains("TVHTML5"))
        val sel = okRes.selection as StreamSelection.Progressive
        assertTrue(sel.url.contains("n=SOLVED_N"))
        assertFalse(sel.url.contains("RAW_N_16CHARS01"))
        val pick = RangeRetryRules.pickResolvedUrl(sel, "progressive", "18")
        assertTrue("pickResolvedUrl should keep itag=18", pick != null && pick.url.contains("itag=18") && pick.url.contains("n=SOLVED_N"))
        assertEquals(1, decipher.nCalls)
    }

    // ---------------------------------------------------------------- ⑧ 헬퍼 경계값

    @Test
    fun deobfuscateNIfPresentHandlesEdgeCases() {
        val url = "https://rr5.googlevideo.com/videoplayback?itag=18&n=RAW_N&sig=S"
        assertEquals(url, PhoneCipherHelper.deobfuscateNIfPresent(url, videoId, null))
        assertEquals("", PhoneCipherHelper.deobfuscateNIfPresent("", videoId, FakeDecipher()))
        val noN = "https://rr5.googlevideo.com/videoplayback?itag=18&sig=S"
        val d0 = FakeDecipher()
        assertEquals(noN, PhoneCipherHelper.deobfuscateNIfPresent(noN, videoId, d0))
        assertEquals(0, d0.nCalls)

        val d1 = FakeDecipher()
        val solved = PhoneCipherHelper.deobfuscateNIfPresent(url, videoId, d1)
        assertTrue(solved.contains("n=SOLVED_N"))
        assertFalse(solved.contains("n=RAW_N"))
        assertTrue(solved.contains("sig=S") && solved.contains("itag=18"))
        assertEquals(1, d1.nCalls)

        val boom = FakeDecipher(fail = true)
        assertEquals(url, PhoneCipherHelper.deobfuscateNIfPresent(url, videoId, boom))
        assertEquals(1, boom.nCalls)
    }
}
