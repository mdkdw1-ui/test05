package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSelectorTest {

    // ---------------------------------------------------------------- 샘플 JSON 헬퍼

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
        codec: String,
        bitrate: Int = height * 1000,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag",
        cipher: String = ""
    ): JSONObject {
        val mimeType = if (codec.startsWith("vp") || codec.startsWith("vp09")) "video/webm; codecs=\"$codec\""
        else "video/mp4; codecs=\"$codec\""
        return format(
            itag = itag,
            mime = mimeType,
            url = url,
            cipher = cipher,
            bitrate = bitrate,
            height = height,
            width = height * 16 / 9,
            qualityLabel = "${height}p"
        )
    }

    private fun audio(
        itag: Int,
        codec: String,
        bitrate: Int,
        cipher: String = ""
    ): JSONObject {
        val mimeType = if (codec == "opus") "audio/webm; codecs=\"opus\""
        else "audio/mp4; codecs=\"$codec.40.2\""
        return format(
            itag = itag,
            mime = mimeType,
            url = if (cipher.isBlank()) "https://rr1.googlevideo.com/videoplayback?itag=$itag" else "",
            cipher = cipher,
            bitrate = bitrate,
            audioQuality = "AUDIO_QUALITY_MEDIUM"
        )
    }

    private fun progressive(
        itag: Int,
        height: Int,
        url: String = "https://rr1.googlevideo.com/videoplayback?itag=$itag",
        cipher: String = ""
    ): JSONObject = format(
        itag = itag,
        mime = "video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"",
        url = url,
        cipher = cipher,
        bitrate = height * 2000,
        height = height,
        width = height * 16 / 9,
        qualityLabel = "${height}p"
    )

    private fun response(
        status: String = "OK",
        formats: List<JSONObject> = emptyList(),
        adaptive: List<JSONObject> = emptyList(),
        includeStreaming: Boolean = true,
        found: Boolean = true
    ): String = JSONObject().apply {
        put("found", found)
        put("status", status)
        put("reason", "")
        put("videoId", "dQw4w9WgXcQ")
        put(
            "streamingData",
            if (includeStreaming) {
                JSONObject().apply {
                    put("formats", JSONArray(formats))
                    put("adaptiveFormats", JSONArray(adaptive))
                }
            } else {
                JSONObject.NULL
            }
        )
    }.toString()

    // ---------------------------------------------------------------- 테스트

    @Test
    fun selectsHighestResolutionAdaptiveVideoAndHighestBitrateAudio() {
        val json = response(
            adaptive = listOf(
                video(137, 1080, "avc1.640028", bitrate = 4_000_000),
                video(136, 720, "avc1.4d401f", bitrate = 2_500_000),
                video(135, 480, "avc1.4d401e", bitrate = 1_200_000),
                audio(140, "mp4a", 128_000),
                audio(251, "opus", 160_000)
            )
        )
        val selection = StreamSelector.select(json)
        assertTrue(selection is StreamSelection.Merged)
        selection as StreamSelection.Merged
        assertEquals(1080, selection.height)
        assertEquals("1080p", selection.qualityLabel)
        assertTrue(selection.videoUrl.contains("itag=137"))
        assertTrue(selection.audioUrl.contains("itag=251"))
        assertEquals("avc1", selection.videoCodec)
        assertEquals("opus", selection.audioCodec)
        assertEquals(1080, selection.autoHeight)
        assertEquals(listOf(1080, 720, 480), selection.qualities.map { it.height })
    }

    @Test
    fun selects4kAdaptiveStreamOver1080WhenPlainUrlsAvailable() {
        val json = response(
            adaptive = listOf(
                video(137, 1080, "avc1.640028", bitrate = 4_500_000),
                video(313, 2160, "vp09.00.51.08", bitrate = 18_000_000),
                video(266, 2160, "avc1.640033", bitrate = 22_000_000),
                audio(140, "mp4a", 128_000)
            )
        )
        val selection = StreamSelector.select(json) as StreamSelection.Merged
        assertEquals(2160, selection.height)
        assertEquals("2160p", selection.qualityLabel)
        assertEquals("avc1", selection.videoCodec)
        assertTrue(selection.videoUrl.contains("itag=266"))
        assertEquals(2160, selection.autoHeight)
        assertEquals(listOf(2160, 1080), selection.qualities.map { it.height })

        val inv = StreamSelector.inventory(json)
        assertEquals(2160, inv.maxAvailableHeight)
        assertEquals(2160, CapturedStreamRules.targetHeightFor(inv.maxAvailableHeight))
    }

    @Test
    fun prefersAvc1OverAv01AtSameResolutionEvenWithLowerBitrate() {
        val json = response(
            adaptive = listOf(
                video(399, 1080, "av01.0.08M.08", bitrate = 5_000_000),
                video(137, 1080, "avc1.640028", bitrate = 3_000_000),
                video(248, 1080, "vp9", bitrate = 4_000_000),
                audio(140, "mp4a", 128_000)
            )
        )
        val selection = StreamSelector.select(json) as StreamSelection.Merged
        assertEquals("avc1", selection.videoCodec)
        assertTrue(selection.videoUrl.contains("itag=137"))
        assertEquals("mp4a", selection.audioCodec)
    }

    @Test
    fun usesVp9BeforeAv01AndAv01OnlyAsLastResort() {
        val withVp9 = response(
            adaptive = listOf(
                video(401, 1440, "av01.0.12M.08", bitrate = 8_000_000),
                video(271, 1440, "vp9", bitrate = 6_000_000),
                audio(251, "opus", 160_000)
            )
        )
        val vp9Selection = StreamSelector.select(withVp9) as StreamSelection.Merged
        assertEquals("vp9", vp9Selection.videoCodec)
        assertEquals(1440, vp9Selection.height)

        val onlyAv01 = response(
            adaptive = listOf(
                video(399, 1080, "av01.0.08M.08", bitrate = 3_000_000),
                audio(140, "mp4a", 128_000)
            )
        )
        val av01Selection = StreamSelector.select(onlyAv01) as StreamSelection.Merged
        assertEquals("av01", av01Selection.videoCodec)
        assertEquals(1080, av01Selection.height)
    }

    @Test
    fun fallsBackToProgressiveWhenAdaptiveAudioIsEncrypted() {
        val json = response(
            formats = listOf(progressive(22, 720), progressive(18, 360)),
            adaptive = listOf(
                video(137, 1080, "avc1.640028", bitrate = 4_000_000),
                audio(140, "mp4a", 128_000, cipher = "s=abc&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2F")
            )
        )
        val selection = StreamSelector.select(json)
        assertTrue(selection is StreamSelection.Progressive)
        selection as StreamSelection.Progressive
        assertEquals(720, selection.height)
        assertEquals("avc1", selection.codec)
        assertTrue(selection.url.contains("itag=22"))
        assertEquals(listOf(720, 360), selection.qualities.map { it.height })
    }

    @Test
    fun adaptiveMergedIsPreferredOverProgressiveWhenBothAvailable() {
        val json = response(
            formats = listOf(progressive(22, 720)),
            adaptive = listOf(
                video(137, 1080, "avc1.640028"),
                audio(140, "mp4a", 128_000)
            )
        )
        val selection = StreamSelector.select(json)
        assertTrue(selection is StreamSelection.Merged)
        assertEquals(1080, selection.height)
    }

    @Test
    fun returnsWebFallbackWhenOnlyCipherStreamsExist() {
        val json = response(
            formats = listOf(progressive(22, 720, url = "", cipher = "s=abc&url=https%3A%2F%2Frr1.googlevideo.com%2F")),
            adaptive = listOf(
                video(137, 1080, "avc1.640028", url = "", cipher = "s=abc&url=https%3A%2F%2Frr1.googlevideo.com%2F"),
                audio(140, "mp4a", 128_000, cipher = "s=def&url=https%3A%2F%2Frr1.googlevideo.com%2F")
            )
        )
        val selection = StreamSelector.select(json)
        assertTrue(selection is StreamSelection.WebFallback)
        selection as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_NO_PLAIN_URL, selection.reason)
    }

    @Test
    fun returnsWebFallbackImmediatelyWhenPlayabilityIsNotOk() {
        val json = response(
            status = "LOGIN_REQUIRED",
            adaptive = listOf(video(137, 1080, "avc1.640028"), audio(140, "mp4a", 128_000))
        )
        val selection = StreamSelector.select(json)
        assertTrue(selection is StreamSelection.WebFallback)
        selection as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_NOT_PLAYABLE, selection.reason)
        assertEquals("LOGIN_REQUIRED", selection.detail)
    }

    @Test
    fun returnsWebFallbackForMalformedNotFoundOrMissingStreamingData() {
        val malformed = StreamSelector.select("{not json") as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_INVALID_RESPONSE, malformed.reason)

        val notFound = StreamSelector.select("{\"found\":false}") as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_INVALID_RESPONSE, notFound.reason)

        val noStreaming = StreamSelector.select(response(includeStreaming = false)) as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_NO_STREAMING_DATA, noStreaming.reason)

        val emptyStreaming = StreamSelector.select(response()) as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_NO_STREAMING_DATA, emptyStreaming.reason)

        val nullInput = StreamSelector.select(null) as StreamSelection.WebFallback
        assertEquals(StreamSelector.REASON_INVALID_RESPONSE, nullInput.reason)
    }

    @Test
    fun preferHeightSelectsRequestedResolutionAndFallsBackToBestWhenMissing() {
        val json = response(
            adaptive = listOf(
                video(137, 1080, "avc1.640028", bitrate = 4_000_000),
                video(136, 720, "avc1.4d401f", bitrate = 2_500_000),
                video(135, 480, "avc1.4d401e", bitrate = 1_200_000),
                audio(140, "mp4a", 128_000)
            )
        )
        val hd720 = StreamSelector.select(json, preferHeight = 720) as StreamSelection.Merged
        assertEquals(720, hd720.height)
        assertTrue(hd720.videoUrl.contains("itag=136"))
        assertTrue(hd720.audioUrl.contains("itag=140"))
        assertEquals(1080, hd720.autoHeight)

        val missing = StreamSelector.select(json, preferHeight = 2160) as StreamSelection.Merged
        assertEquals(1080, missing.height)
        assertTrue(missing.videoUrl.contains("itag=137"))
    }

    @Test
    fun supportsFullYtInitialPlayerResponseShape() {
        // 실제 watch 페이지의 ytInitialPlayerResponse 와 같은 구조(playabilityStatus/videoDetails).
        val full = JSONObject().apply {
            put(
                "playabilityStatus",
                JSONObject().apply {
                    put("status", "OK")
                    put("reason", "")
                }
            )
            put("videoDetails", JSONObject().apply { put("videoId", "dQw4w9WgXcQ") })
            put(
                "streamingData",
                JSONObject().apply {
                    put("formats", JSONArray(listOf(progressive(18, 360))))
                    put(
                        "adaptiveFormats",
                        JSONArray(
                            listOf(
                                video(137, 1080, "avc1.640028"),
                                audio(251, "opus", 160_000)
                            )
                        )
                    )
                }
            )
        }.toString()

        val parsed = StreamSelector.parse(full)
        assertTrue(parsed.found)
        assertEquals("OK", parsed.status)
        assertEquals("dQw4w9WgXcQ", parsed.videoId)
        val selection = StreamSelector.select(full) as StreamSelection.Merged
        assertEquals(1080, selection.height)
        assertEquals("opus", selection.audioCodec)
    }

    @Test
    fun audioPrefersHighestBitrateAmongSupportedCodecs() {
        val highMp4a = response(
            adaptive = listOf(
                video(137, 1080, "avc1.640028"),
                audio(140, "mp4a", 128_000),
                audio(141, "mp4a", 256_000),
                audio(251, "opus", 160_000)
            )
        )
        val mp4aSelection = StreamSelector.select(highMp4a) as StreamSelection.Merged
        assertEquals("mp4a", mp4aSelection.audioCodec)
        assertTrue(mp4aSelection.audioUrl.contains("itag=141"))

        val opusHigher = response(
            adaptive = listOf(
                video(137, 1080, "avc1.640028"),
                audio(140, "mp4a", 128_000),
                audio(251, "opus", 160_000)
            )
        )
        val opusSelection = StreamSelector.select(opusHigher) as StreamSelection.Merged
        assertEquals("opus", opusSelection.audioCodec)
        assertTrue(opusSelection.audioUrl.contains("itag=251"))
    }

    @Test
    fun progressiveSelectionPrefersCompatibleCodecAndSkipsUnsupportedOnes() {
        val json = response(
            formats = listOf(
                format(
                    itag = 43,
                    mime = "video/webm; codecs=\"vp8, vorbis\"",
                    url = "https://rr1.googlevideo.com/videoplayback?itag=43",
                    bitrate = 500_000,
                    height = 360,
                    width = 640,
                    qualityLabel = "360p"
                ),
                progressive(18, 360),
                progressive(22, 720)
            )
        )
        val selection = StreamSelector.select(json) as StreamSelection.Progressive
        assertEquals(720, selection.height)
        assertTrue(selection.url.contains("itag=22"))

        val onlyUnsupported = response(
            formats = listOf(
                format(
                    itag = 43,
                    mime = "video/webm; codecs=\"vp8, vorbis\"",
                    url = "https://rr1.googlevideo.com/videoplayback?itag=43",
                    bitrate = 500_000,
                    height = 360,
                    width = 640,
                    qualityLabel = "360p"
                )
            )
        )
        val fallback = StreamSelector.select(onlyUnsupported)
        assertTrue(fallback is StreamSelection.WebFallback)
        assertFalse(fallback !is StreamSelection.WebFallback)
        assertEquals(
            StreamSelector.REASON_NO_PLAIN_URL,
            (fallback as StreamSelection.WebFallback).reason
        )
    }
}
