package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject

/** 유튜브 재생 응답에서 뽑아낸 포맷 하나(필요한 필드만). */
data class StreamFormat(
    val itag: Int,
    val url: String,
    val hasCipher: Boolean,
    val mimeType: String,
    val bitrate: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
    val qualityLabel: String,
    val audioQuality: String,
    val audioSampleRate: Int,
    val contentLength: Long,
    val approxDurationMs: Long
) {
    val isAudio: Boolean get() = mimeType.startsWith("audio/", ignoreCase = true)
    val isVideo: Boolean get() = mimeType.startsWith("video/", ignoreCase = true)

    /** 평문 URL이 있고 signatureCipher/cipher 로 암호화되지 않은 포맷인지. */
    val hasPlainUrl: Boolean
        get() = !hasCipher && (url.startsWith("https://", true) || url.startsWith("http://", true))
}

/** 재생 응답 파싱 결과. */
data class ParsedPlayerResponse(
    val found: Boolean,
    val status: String,
    val reason: String,
    val videoId: String,
    val streamingData: ParsedStreamingData?
)

data class ParsedStreamingData(
    val formats: List<StreamFormat>,
    val adaptiveFormats: List<StreamFormat>
)

/** 수동 화질 메뉴에 보여줄 후보. */
data class QualityOption(val height: Int, val label: String)

/** 화질 후보 목록. */
enum class StreamKind { MERGED, PROGRESSIVE }

sealed class StreamSelection {
    abstract val height: Int
    abstract val qualityLabel: String
    abstract val qualities: List<QualityOption>
    abstract val autoHeight: Int
    abstract val autoLabel: String
    abstract val source: StreamSource
    /** 서버(Stage 0) 해석 시 받은 재생 헤더(안전 필터된 User-Agent/Referer/Origin만). */
    abstract val httpHeaders: Map<String, String>

    /** 분리된 비디오 + 오디오 스트림을 MergingMediaSource 로 합쳐 재생. */
    data class Merged(
        val videoUrl: String,
        val audioUrl: String,
        override val height: Int,
        override val qualityLabel: String,
        val videoCodec: String,
        val audioCodec: String,
        override val qualities: List<QualityOption>,
        override val autoHeight: Int,
        override val autoLabel: String,
        override val source: StreamSource = StreamSource.DIRECT,
        override val httpHeaders: Map<String, String> = emptyMap()
    ) : StreamSelection() {
        val kind: StreamKind get() = StreamKind.MERGED
    }

    /** 비디오+오디오가 한 파일에 담긴 progressive MP4 재생. */
    data class Progressive(
        val url: String,
        override val height: Int,
        override val qualityLabel: String,
        val codec: String,
        override val qualities: List<QualityOption>,
        override val autoHeight: Int,
        override val autoLabel: String,
        override val source: StreamSource = StreamSource.DIRECT,
        override val httpHeaders: Map<String, String> = emptyMap()
    ) : StreamSelection() {
        val kind: StreamKind get() = StreamKind.PROGRESSIVE
    }

    /** 앱 재생 불가 → 깨끗한 웹 폴백. */
    data class WebFallback(
        val reason: String,
        val detail: String = ""
    ) : StreamSelection() {
        override val height: Int get() = 0
        override val qualityLabel: String get() = ""
        override val qualities: List<QualityOption> get() = emptyList()
        override val autoHeight: Int get() = 0
        override val autoLabel: String get() = ""
        override val source: StreamSource get() = StreamSource.DIRECT
        override val httpHeaders: Map<String, String> get() = emptyMap()
    }
}

/** Stage 2(가로채기) 판단에 쓰는 streamingData 요약. */
data class StreamInventory(
    val cipherCount: Int,
    val plainCount: Int,
    val maxAvailableHeight: Int,
    val maxCipherVideoHeight: Int,
    val maxPlainHeight: Int,
    val metaByItag: Map<Int, StreamMeta>
)

/**
 * 유튜브 `ytInitialPlayerResponse.streamingData` 에서 앱 재생에 쓸 스트림을 고르는 순수 로직.
 * Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 *
 * 선택 순서:
 * 1. `playabilityStatus.status != "OK"` → 즉시 웹 폴백
 * 2. 평문 URL adaptive 비디오 + 평문 URL 오디오가 호환 코덱이면 최고 해상도 비디오 + 최고 비트레이트 오디오
 *    (같은 해상도에서는 avc1 > vp9 > av01, 오디오는 mp4a/opus 중 최고 비트레이트)
 * 3. 불가하면 평문 URL progressive MP4 중 최고 해상도
 * 4. 평문 URL이 없거나(전부 signatureCipher/cipher) 후보가 없으면 웹 폴백
 */
object StreamSelector {

    const val REASON_INVALID_RESPONSE = "INVALID_RESPONSE"
    const val REASON_NOT_PLAYABLE = "NOT_PLAYABLE"
    const val REASON_NO_STREAMING_DATA = "NO_STREAMING_DATA"
    const val REASON_NO_PLAIN_URL = "NO_PLAIN_URL"

    private const val UNSUPPORTED = 99

    private val VIDEO_ORDER: Comparator<StreamFormat> =
        compareByDescending<StreamFormat> { it.height }
            .thenBy { videoCodecRank(it) }
            .thenByDescending { it.bitrate }
            .thenBy { it.itag }

    private val AUDIO_ORDER: Comparator<StreamFormat> =
        compareByDescending<StreamFormat> { it.bitrate }
            .thenBy { audioCodecRank(it) }
            .thenBy { it.itag }

    /**
     * 추출 스크립트가 돌려준 JSON(또는 원본 ytInitialPlayerResponse)을 파싱합니다.
     * 형식:
     * {"found":true,"status":"OK","reason":"","videoId":"...","streamingData":{"formats":[...],"adaptiveFormats":[...]}}
     */
    fun parse(json: String?): ParsedPlayerResponse {
        val root = try {
            JSONObject(json ?: return ParsedPlayerResponse(false, "", "", "", null))
        } catch (_: Exception) {
            return ParsedPlayerResponse(false, "", "", "", null)
        }
        if (!root.optBoolean("found", true)) {
            return ParsedPlayerResponse(false, "", "", "", null)
        }
        val ps = root.optJSONObject("playabilityStatus")
        val status = ps?.optString("status", "").orEmpty().ifBlank { root.optString("status", "") }
        val reason = ps?.optString("reason", "").orEmpty().ifBlank { root.optString("reason", "") }
        val videoId = root.optJSONObject("videoDetails")?.optString("videoId", "").orEmpty()
            .ifBlank { root.optString("videoId", "") }
        val sdObj = root.optJSONObject("streamingData")
        val streamingData = sdObj?.let {
            ParsedStreamingData(
                formats = parseFormats(it.optJSONArray("formats")),
                adaptiveFormats = parseFormats(it.optJSONArray("adaptiveFormats"))
            )
        }
        return ParsedPlayerResponse(true, status, reason, videoId, streamingData)
    }

    /**
     * @param preferHeight null 이면 자동(최고 화질). 값이 있으면 그 해상도 후보가 있을 때만 그 화질을 선택합니다.
     */
    fun select(playerResponseJson: String?, preferHeight: Int? = null): StreamSelection {
        val parsed = parse(playerResponseJson)
        if (!parsed.found) {
            return StreamSelection.WebFallback(REASON_INVALID_RESPONSE)
        }
        if (parsed.status != "OK") {
            return StreamSelection.WebFallback(
                REASON_NOT_PLAYABLE,
                parsed.status.ifBlank { parsed.reason }
            )
        }
        val sd = parsed.streamingData
            ?: return StreamSelection.WebFallback(REASON_NO_STREAMING_DATA)

        val adaptiveVideo = sd.adaptiveFormats.filter {
            it.isVideo && it.hasPlainUrl && it.height > 0 && videoCodecRank(it) < UNSUPPORTED
        }
        val adaptiveAudio = sd.adaptiveFormats.filter {
            it.isAudio && it.hasPlainUrl && audioCodecRank(it) < UNSUPPORTED
        }

        if (adaptiveVideo.isNotEmpty() && adaptiveAudio.isNotEmpty()) {
            val sortedVideo = adaptiveVideo.sortedWith(VIDEO_ORDER)
            val autoVideo = sortedVideo.first()
            val video = preferHeight?.let { h -> sortedVideo.firstOrNull { it.height == h } } ?: autoVideo
            val audio = adaptiveAudio.sortedWith(AUDIO_ORDER).first()
            return StreamSelection.Merged(
                videoUrl = video.url,
                audioUrl = audio.url,
                height = video.height,
                qualityLabel = qualityLabel(video),
                videoCodec = videoCodecFamily(video),
                audioCodec = audioCodecFamily(audio),
                qualities = qualitiesFrom(sortedVideo),
                autoHeight = autoVideo.height,
                autoLabel = qualityLabel(autoVideo)
            )
        }

        val progressive = sd.formats.filter {
            it.isVideo && it.hasPlainUrl && it.height > 0 && videoCodecRank(it) < UNSUPPORTED
        }
        if (progressive.isNotEmpty()) {
            val sorted = progressive.sortedWith(VIDEO_ORDER)
            val auto = sorted.first()
            val chosen = preferHeight?.let { h -> sorted.firstOrNull { it.height == h } } ?: auto
            return StreamSelection.Progressive(
                url = chosen.url,
                height = chosen.height,
                qualityLabel = qualityLabel(chosen),
                codec = videoCodecFamily(chosen),
                qualities = qualitiesFrom(sorted),
                autoHeight = auto.height,
                autoLabel = qualityLabel(auto)
            )
        }

        if (sd.formats.isEmpty() && sd.adaptiveFormats.isEmpty()) {
            return StreamSelection.WebFallback(REASON_NO_STREAMING_DATA)
        }
        return StreamSelection.WebFallback(REASON_NO_PLAIN_URL)
    }

    /**
     * TV 단일 MP4 우선 모드용 보조 선택: `formats`(영상+오디오 한 파일) 중 평문 URL 이 있는 최고 화질.
     * 폰 재생의 [select] 선택(적응형 Merged 우선)은 바꾸지 않고, TV 서버가 소리·싱크가 안정적인
     * 단일 MP4 후보를 함께 쓰기 위한 용도입니다. 없으면 null.
     */
    fun selectProgressive(playerResponseJson: String?, preferHeight: Int? = null): StreamSelection.Progressive? {
        val parsed = parse(playerResponseJson)
        if (!parsed.found || parsed.status != "OK") return null
        val sd = parsed.streamingData ?: return null
        val muxed = sd.formats.filter {
            it.isVideo && it.hasPlainUrl && it.height > 0 && videoCodecRank(it) < UNSUPPORTED
        }
        if (muxed.isEmpty()) return null
        val sorted = muxed.sortedWith(VIDEO_ORDER)
        val auto = sorted.first()
        val chosen = preferHeight?.let { h -> sorted.firstOrNull { it.height == h } } ?: auto
        return StreamSelection.Progressive(
            url = chosen.url,
            height = chosen.height,
            qualityLabel = qualityLabel(chosen),
            codec = videoCodecFamily(chosen),
            qualities = qualitiesFrom(sorted),
            autoHeight = auto.height,
            autoLabel = qualityLabel(auto)
        )
    }

    /**
     * v1.48: 360p fast-start 전용 — `formats`(영상+오디오 한 파일) 중 평문 URL 이고 지정 itag 인 항목만 고릅니다.
     * 예: itag=18 progressive 360p. 없으면 null.
     */
    fun selectProgressiveByItag(
        playerResponseJson: String?,
        itag: Int,
        maxHeight: Int = 0
    ): StreamSelection.Progressive? {
        val parsed = parse(playerResponseJson)
        if (!parsed.found || parsed.status != "OK") return null
        val sd = parsed.streamingData ?: return null
        val match = sd.formats.firstOrNull {
            it.itag == itag && it.isVideo && it.hasPlainUrl && it.height > 0 &&
                videoCodecRank(it) < UNSUPPORTED && (maxHeight <= 0 || it.height <= maxHeight)
        } ?: return null
        return StreamSelection.Progressive(
            url = match.url,
            height = match.height,
            qualityLabel = qualityLabel(match),
            codec = videoCodecFamily(match),
            qualities = qualitiesFrom(listOf(match)),
            autoHeight = match.height,
            autoLabel = qualityLabel(match)
        )
    }

    /**
     * streamingData 전체를 요약합니다(cipher 개수, 최고 가용 해상도, 최고 cipher 해상도, itag 메타 맵).
     * Stage 2 진입 판단과 가로챈 후보의 메타 교차 매칭에 쓰입니다.
     */
    fun inventory(playerResponseJson: String?): StreamInventory {
        val parsed = parse(playerResponseJson)
        val sd = parsed.streamingData
        if (!parsed.found || sd == null) {
            return StreamInventory(0, 0, 0, 0, 0, emptyMap())
        }
        val all = sd.formats + sd.adaptiveFormats
        var cipherCount = 0
        var plainCount = 0
        var maxAvailable = 0
        var maxCipher = 0
        var maxPlain = 0
        val meta = LinkedHashMap<Int, StreamMeta>()
        for (f in all) {
            if (f.hasCipher) cipherCount++
            if (f.hasPlainUrl) plainCount++
            if (f.itag > 0 && !meta.containsKey(f.itag)) {
                meta[f.itag] = StreamMeta(
                    itag = f.itag,
                    height = f.height,
                    bitrate = f.bitrate,
                    qualityLabel = f.qualityLabel,
                    mimeType = f.mimeType,
                    audioSampleRate = f.audioSampleRate
                )
            }
            if (f.isVideo && f.height > 0 && videoCodecRank(f) < UNSUPPORTED) {
                if (f.height > maxAvailable) maxAvailable = f.height
                if (f.hasCipher && f.height > maxCipher) maxCipher = f.height
                if (f.hasPlainUrl && f.height > maxPlain) maxPlain = f.height
            }
        }
        return StreamInventory(cipherCount, plainCount, maxAvailable, maxCipher, maxPlain, meta)
    }

    /**
     * Stage 1 결과만으로는 고화질 재생이 어려워 Stage 2 가로채기로 넘어가야 하는지 판단합니다.
     * - 평문 URL 이 없고(REASON_NO_PLAIN_URL) streamingData 에 cipher 비디오가 있음
     * - 또는 평문 URL 이 저화질(<= 480p)뿐이고 더 높은 해상도의 cipher 비디오가 있음
     */
    fun shouldTryStage2(playerResponseJson: String?, selection: StreamSelection): Boolean {
        val parsed = parse(playerResponseJson)
        if (!parsed.found || parsed.status != "OK") return false
        val inv = inventory(playerResponseJson)
        if (inv.cipherCount <= 0) return false
        return when (selection) {
            is StreamSelection.WebFallback ->
                selection.reason == REASON_NO_PLAIN_URL && inv.maxCipherVideoHeight > 0
            is StreamSelection.Merged ->
                selection.height <= 480 && inv.maxCipherVideoHeight > selection.height
            is StreamSelection.Progressive ->
                selection.height <= 480 && inv.maxCipherVideoHeight > selection.height
        }
    }

    private fun parseFormats(arr: JSONArray?): List<StreamFormat> {
        if (arr == null) return emptyList()
        val out = ArrayList<StreamFormat>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url", "")
            val hasCipher = o.optString("signatureCipher", "").isNotBlank() ||
                o.optString("cipher", "").isNotBlank()
            out.add(
                StreamFormat(
                    itag = o.optInt("itag", 0),
                    url = url,
                    hasCipher = hasCipher,
                    mimeType = o.optString("mimeType", ""),
                    bitrate = o.optInt("bitrate", 0),
                    width = o.optInt("width", 0),
                    height = o.optInt("height", 0),
                    fps = o.optInt("fps", 0),
                    qualityLabel = o.optString("qualityLabel", ""),
                    audioQuality = o.optString("audioQuality", ""),
                    audioSampleRate = o.optString("audioSampleRate", "0").toIntOrNull() ?: 0,
                    contentLength = o.optString("contentLength", "0").toLongOrNull() ?: 0L,
                    approxDurationMs = o.optString("approxDurationMs", "0").toLongOrNull() ?: 0L
                )
            )
        }
        return out
    }

    /** mimeType 예: `video/mp4; codecs="avc1.640028"` → 첫 번째 코덱 토큰 소문자. */
    private fun firstCodec(mimeType: String): String {
        val idx = mimeType.indexOf("codecs", ignoreCase = true)
        if (idx < 0) return ""
        val quoteStart = mimeType.indexOf('"', idx)
        val codecs = if (quoteStart >= 0) {
            val quoteEnd = mimeType.indexOf('"', quoteStart + 1)
            if (quoteEnd > quoteStart) mimeType.substring(quoteStart + 1, quoteEnd) else ""
        } else {
            val eq = mimeType.indexOf('=', idx)
            if (eq >= 0) mimeType.substring(eq + 1) else ""
        }
        return codecs.substringBefore(',').substringBefore(';').trim().lowercase()
    }

    fun videoCodecFamily(format: StreamFormat): String {
        val c = firstCodec(format.mimeType)
        return when {
            c.startsWith("avc1") || c.startsWith("avc3") -> "avc1"
            c.startsWith("vp9") || c.startsWith("vp09") -> "vp9"
            c.startsWith("av01") -> "av01"
            else -> c.take(8)
        }
    }

    fun audioCodecFamily(format: StreamFormat): String {
        val c = firstCodec(format.mimeType)
        return when {
            c.startsWith("mp4a") -> "mp4a"
            c.startsWith("opus") -> "opus"
            else -> c.take(8)
        }
    }

    private fun videoCodecRank(format: StreamFormat): Int = when (videoCodecFamily(format)) {
        "avc1" -> 0
        "vp9" -> 1
        "av01" -> 2
        else -> UNSUPPORTED
    }

    private fun audioCodecRank(format: StreamFormat): Int = when (audioCodecFamily(format)) {
        "mp4a" -> 0
        "opus" -> 1
        else -> UNSUPPORTED
    }

    private fun qualityLabel(format: StreamFormat): String {
        val label = format.qualityLabel.trim()
        if (label.isNotBlank()) return label
        return if (format.height > 0) "${format.height}p" else ""
    }

    private fun qualitiesFrom(sorted: List<StreamFormat>): List<QualityOption> {
        val seen = LinkedHashMap<Int, QualityOption>()
        for (f in sorted) {
            if (!seen.containsKey(f.height)) {
                seen[f.height] = QualityOption(f.height, qualityLabel(f))
            }
        }
        return seen.values.toList()
    }
}
