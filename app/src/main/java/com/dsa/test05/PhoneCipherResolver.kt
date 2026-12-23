package com.dsa.test05

import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** signatureCipher / n 파라미터 로컬 복호화 인터페이스 (JVM 테스트 분리용). */
interface PhoneCipherDecipher {
    fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String
    fun deobfuscateThrottling(videoId: String, url: String): String
}

/**
 * NewPipeExtractor 의 YoutubeJavaScriptPlayerManager(Rhino + base.js 캐시)로
 * signatureCipher(`s`) 및 스로틀링 파라미터(`n`)를 폰 안에서 직접 복호화합니다.
 * 쿠키·토큰·스트림 URL 은 로그·진단·토스트에 절대 남기지 않습니다.
 */
object NewPipeCipherDecipher : PhoneCipherDecipher {

    @Volatile
    private var initialized = false
    private val initLock = Any()

    private fun ensureInitialized() {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            NewPipe.init(UrlConnectionNewPipeDownloader)
            initialized = true
        }
    }

    override fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String {
        ensureInitialized()
        return YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, obfuscatedSig)
    }

    override fun deobfuscateThrottling(videoId: String, url: String): String {
        ensureInitialized()
        return YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url)
    }
}

/** NewPipeExtractor 전용 HttpURLConnection Downloader (추가 HTTP 라이브러리 불필요). */
private object UrlConnectionNewPipeDownloader : Downloader() {

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_BODY_CHARS = 8 * 1024 * 1024 // base.js(약 2~3MB) 충분 수용
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @Throws(IOException::class)
    override fun execute(request: Request): Response {
        val url = request.url()
        val method = request.httpMethod().uppercase(Locale.ROOT)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            useCaches = false
        }
        return try {
            var hasUa = false
            for ((k, values) in request.headers()) {
                // Accept-Encoding 을 수동 지정하면 HttpURLConnection 자동 gzip 해제가 꺼집니다.
                if (k.equals("accept-encoding", ignoreCase = true)) continue
                if (k.equals("user-agent", ignoreCase = true)) hasUa = true
                for (v in values) {
                    conn.addRequestProperty(k, v)
                }
            }
            if (!hasUa) conn.setRequestProperty("User-Agent", DEFAULT_UA)

            val data = request.dataToSend()
            if (data != null && data.isNotEmpty() && method != "GET" && method != "HEAD") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
            }

            val code = conn.responseCode
            val message = conn.responseMessage.orEmpty()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < MAX_BODY_CHARS) {
                    val n = reader.read(buf, 0, minOf(buf.size, MAX_BODY_CHARS - sb.length))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }.orEmpty()

            val respHeaders = LinkedHashMap<String, List<String>>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v != null) respHeaders[k] = v
            }
            val latestUrl = conn.url?.toString() ?: url
            Response(code, message, respHeaders, body, latestUrl)
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * InnerTube JSON 에서 최고 화질 비디오(+오디오) 또는 progressive 1~2개만 골라
 * 필요한 경우에만 로컬 복호화(signatureCipher + n 파라미터)를 수행합니다.
 */
object PhoneCipherHelper {

    private val N_PARAM_REGEX = Regex("[?&]n=[^&]+")

    private data class CipherFormat(
        val itag: Int,
        val rawUrl: String,
        val cipherS: String,
        val cipherSp: String,
        val isVideo: Boolean,
        val isAudio: Boolean,
        val isMuxed: Boolean,
        val height: Int,
        val bitrate: Int,
        val qualityLabel: String,
        val codec: String
    )

    private val VIDEO_ORDER: Comparator<CipherFormat> =
        compareByDescending<CipherFormat> { it.height }
            .thenBy { CapturedStreamRules.videoCodecRank(it.codec) }
            .thenByDescending { it.bitrate }
            .thenBy { it.itag }

    private val AUDIO_ORDER: Comparator<CipherFormat> =
        compareByDescending<CipherFormat> { it.bitrate }
            .thenBy { CapturedStreamRules.audioCodecRank(it.codec) }
            .thenBy { it.itag }

    fun selectAndDecipher(
        body: String,
        videoId: String,
        client: InnerTubeClient,
        preferHeight: Int?,
        elapsedMs: Long,
        decipher: PhoneCipherDecipher
    ): PhoneInnerTubeOutcome? {
        if (!YouTubeParser.isValidVideoId(videoId)) return null
        val sd = try {
            JSONObject(body).optJSONObject("streamingData") ?: return null
        } catch (_: Exception) {
            return null
        }
        val all = ArrayList<CipherFormat>()
        parseArray(sd.optJSONArray("formats"), all, muxedHint = true)
        parseArray(sd.optJSONArray("adaptiveFormats"), all, muxedHint = false)
        if (all.isEmpty()) return null

        val adaptiveVideos = all.filter {
            it.isVideo && !it.isMuxed &&
                it.height in PhoneInnerTubeResolver.MIN_HD_HEIGHT..PhoneInnerTubeResolver.MAX_HEIGHT_CAP &&
                CapturedStreamRules.isSupportedVideoCodec(it.codec)
        }.sortedWith(VIDEO_ORDER)

        val progressiveVideos = all.filter {
            it.isVideo && it.isMuxed &&
                it.height in PhoneInnerTubeResolver.MIN_HD_HEIGHT..PhoneInnerTubeResolver.MAX_HEIGHT_CAP &&
                CapturedStreamRules.isSupportedVideoCodec(it.codec)
        }.sortedWith(VIDEO_ORDER)

        val audios = all.filter {
            it.isAudio && !it.isMuxed && CapturedStreamRules.isSupportedAudioCodec(it.codec)
        }.sortedWith(AUDIO_ORDER)

        val allVideos = (adaptiveVideos + progressiveVideos).sortedWith(VIDEO_ORDER)
        if (allVideos.isEmpty()) return null

        val qualities = LinkedHashMap<Int, QualityOption>()
        for (v in allVideos) {
            if (!qualities.containsKey(v.height)) {
                qualities[v.height] = QualityOption(v.height, v.qualityLabel.ifBlank { "${v.height}p" })
            }
        }
        val autoBest = allVideos.first()
        val chosenVideo = if (preferHeight != null) {
            allVideos.firstOrNull { it.height == preferHeight } ?: return null
        } else {
            autoBest
        }

        val headers = ServerResolverRules.sanitizeHeaders(
            mapOf(
                "User-Agent" to client.userAgent,
                "Origin" to PhoneInnerTubeResolver.ORIGIN,
                "Referer" to PhoneInnerTubeResolver.REFERER
            )
        )

        val selection: StreamSelection
        val kind: String
        try {
            if (!chosenVideo.isMuxed && audios.isNotEmpty()) {
                val chosenAudio = audios.first()
                val videoUrl = resolveFormatUrl(chosenVideo, videoId, decipher) ?: return null
                val audioUrl = resolveFormatUrl(chosenAudio, videoId, decipher) ?: return null
                selection = StreamSelection.Merged(
                    videoUrl = videoUrl,
                    audioUrl = audioUrl,
                    height = chosenVideo.height,
                    qualityLabel = chosenVideo.qualityLabel.ifBlank { "${chosenVideo.height}p" },
                    videoCodec = chosenVideo.codec,
                    audioCodec = chosenAudio.codec,
                    qualities = qualities.values.toList(),
                    autoHeight = autoBest.height,
                    autoLabel = autoBest.qualityLabel.ifBlank { "${autoBest.height}p" },
                    source = StreamSource.PHONE,
                    httpHeaders = headers
                )
                kind = PhoneInnerTubeResolver.KIND_MERGED
            } else {
                val prog = if (chosenVideo.isMuxed) chosenVideo else (progressiveVideos.firstOrNull() ?: return null)
                val url = resolveFormatUrl(prog, videoId, decipher) ?: return null
                selection = StreamSelection.Progressive(
                    url = url,
                    height = prog.height,
                    qualityLabel = prog.qualityLabel.ifBlank { "${prog.height}p" },
                    codec = prog.codec,
                    qualities = qualities.values.toList(),
                    autoHeight = autoBest.height,
                    autoLabel = autoBest.qualityLabel.ifBlank { "${autoBest.height}p" },
                    source = StreamSource.PHONE,
                    httpHeaders = headers
                )
                kind = PhoneInnerTubeResolver.KIND_PROGRESSIVE
            }
        } catch (_: Exception) {
            return null
        }

        return PhoneInnerTubeOutcome.Success(
            selection = selection,
            height = selection.height,
            qualityLabel = selection.qualityLabel,
            kind = kind,
            qualities = selection.qualities,
            httpHeaders = headers,
            client = client.clientName,
            elapsedMs = elapsedMs
        )
    }

    private fun resolveFormatUrl(
        fmt: CipherFormat,
        videoId: String,
        decipher: PhoneCipherDecipher
    ): String? {
        var url = fmt.rawUrl
        if (fmt.cipherS.isNotEmpty()) {
            val sig = decipher.deobfuscateSignature(videoId, fmt.cipherS)
            if (sig.isBlank()) return null
            val sep = if (url.contains('?')) '&' else '?'
            val sp = URLEncoder.encode(fmt.cipherSp.ifBlank { "signature" }, "UTF-8")
            val encSig = URLEncoder.encode(sig, "UTF-8")
            url = "$url$sep$sp=$encSig"
        }
        if (N_PARAM_REGEX.containsMatchIn(url)) {
            url = decipher.deobfuscateThrottling(videoId, url)
        }
        return if (url.startsWith("https://", true) || url.startsWith("http://", true)) url else null
    }

    private fun parseArray(arr: JSONArray?, out: MutableList<CipherFormat>, muxedHint: Boolean) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val mime = obj.optString("mimeType", "")
            val isAudio = mime.startsWith("audio/", ignoreCase = true)
            val isVideo = mime.startsWith("video/", ignoreCase = true)
            if (!isVideo && !isAudio) continue
            val isMuxed = isVideo && (muxedHint || mime.contains("mp4a", true) || mime.contains("opus", true))
            val itag = obj.optInt("itag", 0)
            val height = obj.optInt("height", 0).takeIf { it > 0 } ?: CapturedStreamRules.itagHeight(itag)
            val bitrate = obj.optInt("bitrate", 0)
            val label = obj.optString("qualityLabel", "").ifBlank { if (isVideo && height > 0) "${height}p" else "" }
            val codec = CapturedStreamRules.codecFamilyFromMime(mime)

            val plain = obj.optString("url", "")
            if (plain.startsWith("https://", true) || plain.startsWith("http://", true)) {
                if (CapturedStreamRules.isSabrOrUmp(plain)) continue
                out.add(CipherFormat(itag, plain, "", "", isVideo, isAudio, isMuxed, height, bitrate, label, codec))
                continue
            }
            val cipher = obj.optString("signatureCipher", "").ifBlank { obj.optString("cipher", "") }
            if (cipher.isBlank()) continue
            val params = parseQuery(cipher)
            val rawUrl = params["url"].orEmpty()
            val s = params["s"].orEmpty()
            val sp = params["sp"].orEmpty().ifBlank { "signature" }
            if (!rawUrl.startsWith("https://", true) && !rawUrl.startsWith("http://", true)) continue
            if (CapturedStreamRules.isSabrOrUmp(rawUrl)) continue
            out.add(CipherFormat(itag, rawUrl, s, sp, isVideo, isAudio, isMuxed, height, bitrate, label, codec))
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in qs.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = try { URLDecoder.decode(part.substring(0, eq), "UTF-8") } catch (_: Exception) { continue }
            val v = try { URLDecoder.decode(part.substring(eq + 1), "UTF-8") } catch (_: Exception) { continue }
            out[k] = v
        }
        return out
    }
}
