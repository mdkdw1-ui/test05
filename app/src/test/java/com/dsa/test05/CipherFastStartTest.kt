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
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * v1.49: TVHTML5/MWEB 가 평문 URL 대신 `CIPHER_ONLY`(signatureCipher) itag=18 360p 를 줄 때
 * 암호화 경로(PhoneCipherHelper.selectAndDecipher)에서도 fast-start(PHONE_FAST)를 채택하는지 검증합니다.
 * 실기기 v1.48 로그에서 decipher 는 ~760-990ms 에 성공했지만 `LOWRES_360` 으로 버려지던 버그의 회귀 테스트입니다.
 */
class CipherFastStartTest {

    private val videoId = "SWtPJfS9xdY"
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

    private class FakeDecipher : PhoneCipherDecipher {
        var sigCalls = 0
        var nCalls = 0
        override fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String {
            sigCalls++
            return "DECIPHERED_$obfuscatedSig"
        }

        override fun deobfuscateThrottling(videoId: String, url: String): String {
            nCalls++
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

    /** 실제 InnerTube `signatureCipher` 와 같은 형태: `s=..&sp=sig&url=<encoded raw url>`. */
    private fun cipherOf(sig: String, rawUrl: String, sp: String = "sig"): String =
        "s=${URLEncoder.encode(sig, "UTF-8")}&sp=$sp&url=${URLEncoder.encode(rawUrl, "UTF-8")}"

    private fun raw18Url(): String =
        "https://rr5.googlevideo.com/videoplayback?itag=18&n=RAW_N_PARAM&expire=1790000000&sig=RAW_SIG_SECRET"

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

    /** 실기기 로그와 같은 모양: cipher only + formats 에 itag=18 progressive 360p 하나뿐. */
    private fun cipherOnly360Json(): String = playerJson(
        formats = listOf(video(18, 360, cipher = cipherOf("CIPHER_SECRET_18", raw18Url()))),
        adaptive = emptyList()
    )

    private fun cipherOnly360AndHdJson(): String = playerJson(
        formats = listOf(video(18, 360, cipher = cipherOf("CIPHER_SECRET_18", raw18Url()))),
        adaptive = listOf(
            video(136, 720, cipher = cipherOf("CIPHER_SECRET_136", "https://rr4.googlevideo.com/videoplayback?itag=136&sig=RAW136")),
            audio(140, cipher = cipherOf("CIPHER_SECRET_140", "https://rr4.googlevideo.com/videoplayback?itag=140&sig=RAW140"))
        )
    )

    private fun clientByName(name: String): InnerTubeClient =
        PhoneInnerTubeResolver.CLIENTS.first { it.clientName == name }

    private fun ok(body: String): ServerHttpResult = ServerHttpResult(statusCode = 200, body = body)

    private fun cipheredOutcomeFor(clientName: String, fastStart360: Boolean, body: String = cipherOnly360Json()): PhoneInnerTubeOutcome =
        PhoneCipherHelper.selectAndDecipher(
            body = body,
            videoId = videoId,
            client = clientByName(clientName),
            preferHeight = null,
            elapsedMs = 900L,
            decipher = FakeDecipher(),
            fastStart360 = fastStart360
        )

    // ---------------------------------------------------------------- ① TVHTML5 CIPHER_ONLY 360p + fastStart360

    @Test
    fun tvhtml5CipherOnlyItag18At360pWithFastStartReturnsPhoneFastSuccess() {
        // 1) decipher 단독 경로
        val direct = cipheredOutcomeFor("TVHTML5", fastStart360 = true)
        assertTrue("expected Success but was $direct", direct is PhoneInnerTubeOutcome.Success)
        val okDirect = direct as PhoneInnerTubeOutcome.Success
        assertTrue(okDirect.fastStart)
        assertEquals(360, okDirect.height)
        assertEquals("360p", okDirect.qualityLabel)
        assertEquals(PhoneInnerTubeResolver.KIND_PROGRESSIVE, okDirect.kind)
        assertEquals("TVHTML5", okDirect.client)
        assertEquals(StreamSource.PHONE_FAST, okDirect.selection.source)
        val sel = okDirect.selection as StreamSelection.Progressive
        assertEquals(360, sel.height)
        assertEquals(StreamSource.PHONE_FAST, sel.source)
        assertTrue(sel.url.contains("itag=18"))
        assertTrue(sel.url.contains("sig=DECIPHERED_CIPHER_SECRET_18"))
        assertTrue(sel.url.contains("n=SOLVED_N"))
        assertEquals(setOf("User-Agent", "Origin", "Referer"), okDirect.httpHeaders.keys)
        assertEquals(sel.httpHeaders, okDirect.httpHeaders)
        assertEquals("OK_360p_900ms", PhoneInnerTubeResolver.diagToken(okDirect))

        // 2) resolver 전체 경로(순차): TVHTML5 한 곳만 후보로 두고 fastStart360=true
        PlaybackDebugLog.clear()
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ ->
            ok(cipherOnly360Json())
        }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            decipher = FakeDecipher(),
            excludeClients = setOf("MWEB", "WEB", "WEB_CREATOR"),
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals(360, okRes.height)
        assertEquals("TVHTML5", okRes.client)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        // 이전에는 LOWRES_360 으로 버려졌지만 이제는 fast-start 로 채택되어야 합니다.
        assertFalse(
            PlaybackDebugLog.snapshot().any { it.contains("c=TVHTML5 fail d=LOWRES_360") }
        )
        assertTrue(
            PlaybackDebugLog.snapshot().any { it.contains("[CIPHER]") && it.contains("client=TVHTML5") && it.contains("fs=1") }
        )
    }

    // ---------------------------------------------------------------- ② MWEB CIPHER_ONLY 360p + fastStart360

    @Test
    fun mwebCipherOnlyItag18At360pWithFastStartReturnsPhoneFastSuccess() {
        val direct = cipheredOutcomeFor("MWEB", fastStart360 = true)
        assertTrue(direct is PhoneInnerTubeOutcome.Success)
        val okDirect = direct as PhoneInnerTubeOutcome.Success
        assertTrue(okDirect.fastStart)
        assertEquals(360, okDirect.height)
        assertEquals("MWEB", okDirect.client)
        assertEquals(StreamSource.PHONE_FAST, okDirect.selection.source)

        val clock = AtomicLong(1_000_000L)
        val calls = Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            calls.add(name)
            ok(cipherOnly360Json())
        }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            decipher = FakeDecipher(),
            excludeClients = setOf("TVHTML5", "WEB", "WEB_CREATOR"),
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals(360, okRes.height)
        assertEquals("MWEB", okRes.client)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        assertEquals(listOf("MWEB"), calls)
    }

    // ---------------------------------------------------------------- ③ fastStart360=false → 기존 동작 유지(LOWRES_360)

    @Test
    fun cipherOnlyItag18At360pWithoutFastStartKeepsLegacyLowResBehavior() {
        // 1) decipher 단독: fastStart 가 아니라 기존 PHONE 저화질 결과 그대로.
        val direct = cipheredOutcomeFor("TVHTML5", fastStart360 = false)
        assertTrue(direct is PhoneInnerTubeOutcome.Success)
        val okDirect = direct as PhoneInnerTubeOutcome.Success
        assertFalse(okDirect.fastStart)
        assertEquals(360, okDirect.height)
        assertEquals(StreamSource.PHONE, okDirect.selection.source)

        // 2) parallel 경로(앱 경로): fastStart360=false 면 아래와 같이 LOWRES_360 으로 로그되고 fastStart 가 아닙니다.
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, _, _, _ -> ok(cipherOnly360Json()) }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = FakeDecipher(),
            fastStart360 = false
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertFalse(okRes.fastStart)
        assertEquals(360, okRes.height)
        assertEquals(StreamSource.PHONE, okRes.selection.source)
        val lines = PlaybackDebugLog.snapshot()
        assertTrue(lines.any { it.contains("[ITUBE_EARLY]") && it.contains("c=TVHTML5 fail d=LOWRES_360") })
        assertTrue(lines.any { it.contains("[ITUBE_EARLY]") && it.contains("c=MWEB fail d=LOWRES_360") })
    }

    // ---------------------------------------------------------------- ④ WEB_CREATOR 360p + fastStart360 → fast-start 아님

    @Test
    fun webCreatorCipherOnlyItag18At360pWithFastStartIsStillNotFastStart() {
        // 1) decipher 단독: WEB_CREATOR 는 fast-start 클라이언트가 아니므로 PHONE_FAST 가 아닙니다.
        val direct = cipheredOutcomeFor("WEB_CREATOR", fastStart360 = true)
        assertTrue(direct is PhoneInnerTubeOutcome.Success)
        val okDirect = direct as PhoneInnerTubeOutcome.Success
        assertFalse(okDirect.fastStart)
        assertEquals(360, okDirect.height)
        assertEquals(StreamSource.PHONE, okDirect.selection.source)
        assertEquals("WEB_CREATOR", okDirect.client)

        // 2) parallel: TVHTML5/MWEB/WEB 는 403, WEB_CREATOR 만 360p cipher → fastStart 가 아닌 LOWRES_360 폴백.
        val clock = AtomicLong(1_000_000L)
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            if (name == "WEB_CREATOR") ok(cipherOnly360Json())
            else ServerHttpResult(statusCode = 403, body = "forbidden")
        }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = FakeDecipher(),
            fastStart360 = true
        )
        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertFalse(okRes.fastStart)
        assertEquals("WEB_CREATOR", okRes.client)
        assertEquals(StreamSource.PHONE, okRes.selection.source)
        val lines = PlaybackDebugLog.snapshot()
        assertTrue(lines.any { it.contains("[ITUBE_EARLY]") && it.contains("c=WEB_CREATOR fail d=LOWRES_360") })
    }

    // ---------------------------------------------------------------- ⑤ resolveParallel: TVHTML5 CIPHER_ONLY 360p 빠른 채택

    @Test
    fun resolveParallelTvhtml5CipherOnly360EmitsPhoneFastQuicklyWithoutStalling() {
        val clock = AtomicLong(1_000_000L)
        val calls = Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            calls.add(name)
            when (name) {
                // 1순위 TVHTML5 가 실기기 로그처럼 ~400ms 뒤 CIPHER_ONLY itag=18 360p 를 돌려줍니다.
                "TVHTML5" -> {
                    Thread.sleep(80L)
                    clock.addAndGet(400L)
                    ok(cipherOnly360Json())
                }
                // 아래 후보들은 느리게(또는 WEB_CREATOR 720p) 응답해도 TVHTML5 fast-start 채택을 막지 않아야 합니다.
                "MWEB" -> {
                    Thread.sleep(60L)
                    clock.addAndGet(300L)
                    ok(cipherOnly360Json())
                }
                "WEB" -> {
                    Thread.sleep(1_500L)
                    clock.addAndGet(1_500L)
                    ok(cipherOnly360Json())
                }
                else -> {
                    Thread.sleep(1_500L)
                    clock.addAndGet(1_500L)
                    ok(cipherOnly360AndHdJson())
                }
            }
        }
        val t0 = System.nanoTime()
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = FakeDecipher(),
            fastStart360 = true
        )
        val wallMs = (System.nanoTime() - t0) / 1_000_000L

        assertTrue(outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals(360, okRes.height)
        assertEquals("TVHTML5", okRes.client)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        // WEB/WEB_CREATOR 의 1.5초 대기와 WEB_CREATOR 720p 를 기다리지 않고 빠르게 반환해야 합니다.
        assertTrue("parallel fast-start took ${wallMs}ms", wallMs < 1_200L)
        assertTrue("elapsedMs=${okRes.elapsedMs}", okRes.elapsedMs < 1_000L)

        val lines = PlaybackDebugLog.snapshot()
        assertTrue(lines.any { it.contains("[ITUBE_EARLY]") && it.contains("c=TVHTML5 ok h=360 fs=1") })
        assertFalse(lines.any { it.contains("c=TVHTML5 fail d=LOWRES_360") })
        // fastStart 가 채택되면 뒤 후보의 720p 로 덮어쓰지 않습니다(업그레이드는 SERVER warm 이 맡습니다).
        assertEquals("TVHTML5", okRes.client)
    }

    // ---------------------------------------------------------------- ⑥ 403 복구 재해석(preferHeight=360)도 itag=18 유지

    @Test
    fun reResolveWithPreferHeight360KeepsItag18AndRotatesClient() {
        // TVHTML5 360p fast-start 가 403 → 재해석은 TVHTML5 를 제외하고 MWEB 의 cipher 360p itag=18 로 이어집니다.
        val clock = AtomicLong(1_000_000L)
        val calls = Collections.synchronizedList(ArrayList<String>())
        val fetcher = PhoneInnerTubeFetcher { _, _, body, _, _ ->
            val name = JSONObject(body).getJSONObject("context").getJSONObject("client").getString("clientName")
            calls.add(name)
            ok(cipherOnly360Json())
        }
        val outcome = PhoneInnerTubeResolver.resolve(
            videoId = videoId,
            cookieHeader = cookie,
            preferHeight = 360,
            nowSec = nowSec,
            fetcher = fetcher,
            clock = clock::get,
            parallel = true,
            decipher = FakeDecipher(),
            excludeClients = setOf("TVHTML5"),
            fastStart360 = true
        )
        assertTrue("expected Success but was $outcome", outcome is PhoneInnerTubeOutcome.Success)
        val okRes = outcome as PhoneInnerTubeOutcome.Success
        assertTrue(okRes.fastStart)
        assertEquals(360, okRes.height)
        assertEquals("MWEB", okRes.client)
        assertEquals(StreamSource.PHONE_FAST, okRes.selection.source)
        // parallel 경로는 남은 후보를 동시에 보내지만, 제외된 TVHTML5 는 다시 부르지 않고 1순위 후보(MWEB)를 채택합니다.
        assertFalse(calls.contains("TVHTML5"))
        assertTrue(calls.contains("MWEB"))
        val sel = okRes.selection as StreamSelection.Progressive
        val pick = RangeRetryRules.pickResolvedUrl(sel, "progressive", "18")
        assertTrue("pickResolvedUrl should keep itag=18", pick != null && pick.url.contains("itag=18"))
    }

    // ---------------------------------------------------------------- ⑦ HD cipher 가 있으면 HD 우선(fast-start 아님)

    @Test
    fun cipherHdIsPreferredOverCipherFastStart360WhenAvailable() {
        val direct = cipheredOutcomeFor("TVHTML5", fastStart360 = true, body = cipherOnly360AndHdJson())
        assertTrue(direct is PhoneInnerTubeOutcome.Success)
        val okDirect = direct as PhoneInnerTubeOutcome.Success
        assertFalse(okDirect.fastStart)
        assertEquals(720, okDirect.height)
        assertEquals(StreamSource.PHONE, okDirect.selection.source)
        assertTrue(okDirect.selection is StreamSelection.Merged)
    }
}
