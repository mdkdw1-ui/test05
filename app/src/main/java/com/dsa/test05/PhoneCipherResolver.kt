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
    private const val SEED_VIDEO_ID = "jNQXAC9IVRw"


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
        return YoutubeJavaScriptPlayerManager.deobfuscateSignature(SEED_VIDEO_ID, obfuscatedSig)
    }

    override fun deobfuscateThrottling(videoId: String, url: String): String {
        ensureInitialized()
        return YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(SEED_VIDEO_ID, url)
    }
}

/** NewPipeExtractor 전용 HttpURLConnection Downloader (추가 HTTP 라이브러리 불필요). */
private object UrlConnectionNewPipeDownloader : Downloader() {

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_BODY_CHARS = 8 * 1024 * 1024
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
                if (k.equals("accept-encoding", ignoreCase = true)) continue
                if (k.equals("user-agent", ignoreCase = true)) hasUa = true
                for (v in values) conn.addRequestProperty(k, v)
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
 * - HD(>=720p)가 우선이며, preferHeight == null 일 때 HD가 없으면 360p+ 로 즉시 시작합니다.
 *   (호출부가 백그라운드에서 서버 HD 업그레이드를 이어서 수행합니다.)
 */
object PhoneCipherHelper {

    private const val MIN_INSTANT_HEIGHT = 360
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
        compareBy<CipherFormat> { CapturedStreamRules.audioCodecRank(it.codec) }
            .thenByDescending { it.bitrate }
            .thenBy { it.itag }

    /**
     * v1.49: [fastStart360] = true 이면 TVHTML5/MWEB 의 암호화(CIPHER_ONLY) `itag=18` progressive 360p 를
     * HD 미달로 버리지 않고 [StreamSource.PHONE_FAST] fast-start 후보로 채택합니다(HD 가 복호화되면 HD 우선).
     */
    fun selectAndDecipher(
        body: String,
        videoId: String,
        client: InnerTubeClient,
        preferHeight: Int?,
        elapsedMs: Long,
        decipher: PhoneCipherDecipher,
        fastStart360: Boolean = false
    ): PhoneInnerTubeOutcome {
        fun fail(detail: String): PhoneInnerTubeOutcome.Failure =
            PhoneInnerTubeOutcome.Failure(
                PhoneInnerTubeResolver.STATUS_CIPHER_ONLY,
                elapsedMs,
                200,
                client.clientName,
                detail
            )

        if (!YouTubeParser.isValidVideoId(videoId)) return fail("BAD_ID")
        val sd = try {
            JSONObject(body).optJSONObject("streamingData") ?: return fail("NO_SD")
        } catch (_: Exception) {
            return fail("BAD_JSON")
        }

        val all = ArrayList<CipherFormat>()
        val fArr = sd.optJSONArray("formats")
        val aArr = sd.optJSONArray("adaptiveFormats")
        var sabrSkipped = 0
        sabrSkipped += parseArray(fArr, all, muxedHint = true)
        sabrSkipped += parseArray(aArr, all, muxedHint = false)
        val rf = fArr?.length() ?: 0
        val ra = aArr?.length() ?: 0
        if (all.isEmpty()) return fail(if (sabrSkipped > 0) "SABR_ALL_$sabrSkipped" else "NO_FMT")

        val rawMaxVideoH = all.filter { it.isVideo }.maxOfOrNull { it.height } ?: 0
        val headers = ServerResolverRules.sanitizeHeaders(
            mapOf(
                "User-Agent" to client.userAgent,
                "Origin" to PhoneInnerTubeResolver.ORIGIN,
                "Referer" to PhoneInnerTubeResolver.REFERER
            )
        )

        // v1.49: fast-start 는 fastStart360 && TVHTML5/MWEB 일 때만 허용합니다.
        //  - 재생 시작(preferHeight == null): HD 복호화를 먼저 시도하고, HD 가 없거나 복호화 실패일 때만 360p fast-start 로 내려갑니다.
        //  - 403 복구 재해석(preferHeight == 360): 360p fast-start 후보만 찾습니다(itag=18 이 빠지지 않게).
        //  - fastStart360 == false 또는 WEB/WEB_CREATOR: 기존 동작(HD 미달 시 LOW_RES)을 그대로 유지합니다.
        val fastStartAllowed = fastStart360 &&
            FastStartUpgradeRules.isFastStartClient(client.clientName) &&
            (preferHeight == null || preferHeight == FastStartUpgradeRules.FAST_START_MAX_HEIGHT)

        if (fastStartAllowed && preferHeight == FastStartUpgradeRules.FAST_START_MAX_HEIGHT) {
            return fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)
                ?: fail("NO_FS_${rawMaxVideoH}")
        }

        val minAllowed = if (preferHeight != null) PhoneInnerTubeResolver.MIN_HD_HEIGHT else MIN_INSTANT_HEIGHT

        val adaptiveVideos = all.filter {
            it.isVideo && !it.isMuxed &&
                it.height in minAllowed..PhoneInnerTubeResolver.MAX_HEIGHT_CAP &&
                CapturedStreamRules.isSupportedVideoCodec(it.codec)
        }.sortedWith(VIDEO_ORDER)

        val progressiveVideos = all.filter {
            it.isVideo && it.isMuxed &&
                it.height in minAllowed..PhoneInnerTubeResolver.MAX_HEIGHT_CAP &&
                CapturedStreamRules.isSupportedVideoCodec(it.codec)
        }.sortedWith(VIDEO_ORDER)

        val audios = all.filter {
            it.isAudio && !it.isMuxed && CapturedStreamRules.isSupportedAudioCodec(it.codec)
        }.sortedWith(AUDIO_ORDER)

        val allVideos = (adaptiveVideos + progressiveVideos).sortedWith(VIDEO_ORDER)
        if (allVideos.isEmpty()) {
            if (fastStartAllowed) {
                fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
            }
            val suf = if (sabrSkipped > 0) "_S$sabrSkipped" else ""
            return fail("NO_HD_${rawMaxVideoH}$suf")
        }

        val qualities = LinkedHashMap<Int, QualityOption>()
        for (v in allVideos) {
            if (!qualities.containsKey(v.height)) {
                qualities[v.height] = QualityOption(v.height, v.qualityLabel.ifBlank { "${v.height}p" })
            }
        }
        val autoBest = allVideos.first()
        val chosenVideo: CipherFormat
        if (preferHeight != null) {
            val match = allVideos.firstOrNull { it.height == preferHeight }
            if (match == null) {
                if (fastStartAllowed) {
                    fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
                }
                return fail("NO_PREF")
            }
            chosenVideo = match
        } else {
            chosenVideo = autoBest
        }

        val selection: StreamSelection
        val kind: String
        var fastStart = false
        if (!chosenVideo.isMuxed && audios.isNotEmpty()) {
            val chosenAudio = audios.first()
            val vRes: Pair<String?, String?>
            val aRes: Pair<String?, String?>
            if (decipher is EjsWebViewCipherDecipher) {
                val batchRes = resolvePairWithEjsBatch(chosenVideo, chosenAudio, decipher)
                vRes = batchRes.first
                aRes = batchRes.second
            } else {
                vRes = resolveFormatUrl(chosenVideo, videoId, decipher)
                aRes = resolveFormatUrl(chosenAudio, videoId, decipher)
            }
            if (vRes.second != null) {
                if (fastStartAllowed) {
                    fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
                }
                return fail("V_${vRes.second}")
            }
            if (aRes.second != null) {
                if (fastStartAllowed) {
                    fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
                }
                return fail("A_${aRes.second}")
            }
            selection = StreamSelection.Merged(
                videoUrl = vRes.first!!,
                audioUrl = aRes.first!!,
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
            PlaybackDebugLog.add(
                "CIPHER",
                "client=${client.clientName} kind=merged h=${chosenVideo.height} " +
                    "v=[${PlaybackDebugLog.summarizeUrl(vRes.first)}] " +
                    "a=[${PlaybackDebugLog.summarizeUrl(aRes.first)}] " +
                    "vSp=${chosenVideo.cipherSp} vS=${chosenVideo.cipherS.length} aS=${chosenAudio.cipherS.length}"
            )
            kind = PhoneInnerTubeResolver.KIND_MERGED
        } else {
            val prog = if (chosenVideo.isMuxed) {
                chosenVideo
            } else {
                val fallbackProg = progressiveVideos.firstOrNull()
                if (fallbackProg == null) {
                    if (fastStartAllowed) {
                        fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
                    }
                    return fail("NO_AUD")
                }
                fallbackProg
            }
            val pRes = resolveFormatUrl(prog, videoId, decipher)
            if (pRes.second != null) {
                if (fastStartAllowed && prog.itag != FastStartUpgradeRules.FAST_START_ITAG) {
                    fastStartDecipher(all, videoId, client, headers, elapsedMs, decipher)?.let { return it }
                }
                return fail("P_${pRes.second}")
            }
            // v1.49: 암호화 응답에서 복호화된 itag=18 progressive 360p → PHONE_FAST fast-start.
            fastStart = fastStartAllowed && FastStartUpgradeRules.isFastStartCandidate(
                client.clientName, prog.itag, prog.height, PhoneInnerTubeResolver.KIND_PROGRESSIVE
            )
            selection = StreamSelection.Progressive(
                url = pRes.first!!,
                height = prog.height,
                qualityLabel = prog.qualityLabel.ifBlank { "${prog.height}p" },
                codec = prog.codec,
                qualities = qualities.values.toList(),
                autoHeight = autoBest.height,
                autoLabel = autoBest.qualityLabel.ifBlank { "${autoBest.height}p" },
                source = if (fastStart) StreamSource.PHONE_FAST else StreamSource.PHONE,
                httpHeaders = headers
            )
            PlaybackDebugLog.add(
                "CIPHER",
                "client=${client.clientName} kind=prog h=${prog.height}${if (fastStart) " fs=1" else ""} " +
                    "p=[${PlaybackDebugLog.summarizeUrl(pRes.first)}] " +
                    "pSp=${prog.cipherSp} pS=${prog.cipherS.length}"
            )
            kind = PhoneInnerTubeResolver.KIND_PROGRESSIVE
        }

        return PhoneInnerTubeOutcome.Success(
            selection = selection,
            height = selection.height,
            qualityLabel = selection.qualityLabel,
            kind = kind,
            qualities = selection.qualities,
            httpHeaders = headers,
            client = client.clientName,
            elapsedMs = elapsedMs,
            fastStart = fastStart
        )
    }

    /**
     * v1.49: 암호화(CIPHER_ONLY) 응답에서 TVHTML5/MWEB 의 `itag=18` progressive 360p 만 골라
     * 서명·n 파라미터를 복호화하고 [StreamSource.PHONE_FAST] fast-start 결과로 돌려줍니다.
     * 후보가 없거나 복호화에 실패하면 null(호출부가 기존 실패 처리).
     */
    private fun fastStartDecipher(
        all: List<CipherFormat>,
        videoId: String,
        client: InnerTubeClient,
        headers: Map<String, String>,
        elapsedMs: Long,
        decipher: PhoneCipherDecipher
    ): PhoneInnerTubeOutcome.Success? {
        if (!FastStartUpgradeRules.isFastStartClient(client.clientName)) return null
        val fmt = all.filter {
            it.isVideo && it.isMuxed &&
                it.itag == FastStartUpgradeRules.FAST_START_ITAG &&
                it.height in 1..FastStartUpgradeRules.FAST_START_MAX_HEIGHT &&
                CapturedStreamRules.isSupportedVideoCodec(it.codec)
        }.sortedWith(VIDEO_ORDER).firstOrNull() ?: return null
        if (!FastStartUpgradeRules.isFastStartCandidate(
                client.clientName, fmt.itag, fmt.height, PhoneInnerTubeResolver.KIND_PROGRESSIVE
            )
        ) return null
        val pRes = resolveFormatUrl(fmt, videoId, decipher)
        if (pRes.second != null) {
            PlaybackDebugLog.add(
                "CIPHER",
                "client=${client.clientName} kind=prog h=${fmt.height} fs=1 d=${CapturedStreamRules.sanitizeToken(pRes.second, 16)}"
            )
            return null
        }
        val label = fmt.qualityLabel.ifBlank { "${fmt.height}p" }
        val selection = StreamSelection.Progressive(
            url = pRes.first!!,
            height = fmt.height,
            qualityLabel = label,
            codec = fmt.codec,
            qualities = listOf(QualityOption(fmt.height, label)),
            autoHeight = fmt.height,
            autoLabel = label,
            source = StreamSource.PHONE_FAST,
            httpHeaders = headers
        )
        PlaybackDebugLog.add(
            "CIPHER",
            "client=${client.clientName} kind=prog h=${fmt.height} fs=1 " +
                "p=[${PlaybackDebugLog.summarizeUrl(pRes.first)}] " +
                "pSp=${fmt.cipherSp} pS=${fmt.cipherS.length}"
        )
        return PhoneInnerTubeOutcome.Success(
            selection = selection,
            height = fmt.height,
            qualityLabel = label,
            kind = PhoneInnerTubeResolver.KIND_PROGRESSIVE,
            qualities = selection.qualities,
            httpHeaders = headers,
            client = client.clientName,
            elapsedMs = elapsedMs,
            progressive = selection,
            fastStart = true
        )
    }

    private val N_KV_REGEX = Regex("([?&])n=([^&#]+)")

    /**
     * v1.50: `st=OK` 평문 URL 에도 변환 전 `n=`(스로틀링) 파라미터가 그대로 들어 있어
     * (2026-12-28 01:20 실기기 로그: EJS_S 없이 `nLen=16` 원문으로 pos=0 403) 206 대신 403 이 났습니다.
     * CIPHER_ONLY 경로([resolveFormatUrl])와 같은 규칙으로 `n=` 이 있으면 [decipher] 로 변환해 돌려줍니다.
     * `n=` 이 없거나 [decipher] 가 null, 변환 실패 시에는 원래 URL 을 그대로 유지합니다(기존 동작 보존).
     */
    fun deobfuscateNIfPresent(url: String, videoId: String, decipher: PhoneCipherDecipher?): String {
        if (decipher == null || url.isBlank()) return url
        if (!N_PARAM_REGEX.containsMatchIn(url)) return url
        return try {
            decipher.deobfuscateThrottling(videoId, url).ifBlank { url }
        } catch (_: Throwable) {
            url
        }
    }

    private fun resolvePairWithEjsBatch(
        video: CipherFormat,
        audio: CipherFormat,
        ejs: EjsWebViewCipherDecipher
    ): Pair<Pair<String?, String?>, Pair<String?, String?>> {
        val rawSigs = listOfNotNull(
            video.cipherS.takeIf { it.isNotEmpty() },
            audio.cipherS.takeIf { it.isNotEmpty() }
        )
        val vNMatch = N_KV_REGEX.find(video.rawUrl)
        val aNMatch = N_KV_REGEX.find(audio.rawUrl)
        val vRawN = vNMatch?.groupValues?.get(2)?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }.orEmpty()
        val aRawN = aNMatch?.groupValues?.get(2)?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }.orEmpty()
        val rawNs = listOfNotNull(vRawN.takeIf { it.isNotEmpty() }, aRawN.takeIf { it.isNotEmpty() })

        val batch = try {
            ejs.solveBatch(rawSigs, rawNs)
        } catch (t: Throwable) {
            return (null to shortErr("B", t)) to (null to null)
        }

        fun assemble(fmt: CipherFormat, nMatch: MatchResult?, rawN: String): Pair<String?, String?> {
            var url = fmt.rawUrl
            if (fmt.cipherS.isNotEmpty()) {
                val sig = batch.sigs[fmt.cipherS] ?: return null to "S_EMPTY"
                val sep = if (url.contains('?')) '&' else '?'
                val sp = URLEncoder.encode(fmt.cipherSp.ifBlank { "signature" }, "UTF-8")
                val encSig = URLEncoder.encode(sig, "UTF-8").replace("+", "%20").replace("%7E", "~")
                url = "$url$sep$sp=$encSig"
            }
            if (nMatch != null && rawN.isNotEmpty()) {
                val solvedN = batch.ns[rawN] ?: return null to "N_EMPTY"
                val encN = URLEncoder.encode(solvedN, "UTF-8").replace("+", "%20")
                url = url.replaceRange(nMatch.range, "${nMatch.groupValues[1]}n=$encN")
            }
            return if (url.startsWith("https://", true) || url.startsWith("http://", true)) url to null else null to "BAD_URL"
        }

        return assemble(video, vNMatch, vRawN) to assemble(audio, aNMatch, aRawN)
    }

    private fun resolveFormatUrl(
        fmt: CipherFormat,
        videoId: String,
        decipher: PhoneCipherDecipher
    ): Pair<String?, String?> {
        var url = fmt.rawUrl
        if (fmt.cipherS.isNotEmpty()) {
            val sig = try {
                decipher.deobfuscateSignature(videoId, fmt.cipherS)
            } catch (t: Throwable) {
                return null to shortErr("S", t)
            }
            if (sig.isBlank()) return null to "S_EMPTY"
            val sep = if (url.contains('?')) '&' else '?'
            val sp = URLEncoder.encode(fmt.cipherSp.ifBlank { "signature" }, "UTF-8")
            val encSig = URLEncoder.encode(sig, "UTF-8").replace("+", "%20").replace("%7E", "~")
            url = "$url$sep$sp=$encSig"
        }
        if (N_PARAM_REGEX.containsMatchIn(url)) {
            url = try {
                decipher.deobfuscateThrottling(videoId, url)
            } catch (t: Throwable) {
                return null to shortErr("N", t)
            }
        }
        return if (url.startsWith("https://", true) || url.startsWith("http://", true)) {
            url to null
        } else {
            null to "BAD_URL"
        }
    }

    private fun shortErr(prefix: String, t: Throwable): String {
        val raw = t::class.java.simpleName.ifBlank { "Err" }
        val short = when {
            raw.contains("Parsing", true) -> "Parse"
            raw.contains("Extraction", true) -> "Extr"
            raw.contains("ReCaptcha", true) -> "Cap"
            raw.contains("ContentNotAvailable", true) -> "NA"
            raw.contains("SignIn", true) -> "Login"
            raw.contains("NoClassDef", true) -> "NoCls"
            raw.contains("NoSuchMethod", true) -> "NoMtd"
            raw.contains("IOException", true) -> "IO"
            raw.contains("Timeout", true) -> "Time"
            raw.contains("NullPointer", true) -> "NPE"
            else -> raw.take(8)
        }
        return CapturedStreamRules.sanitizeToken("${prefix}_$short", 14)
    }

    private fun parseArray(arr: JSONArray?, out: MutableList<CipherFormat>, muxedHint: Boolean): Int {
        if (arr == null) return 0
        var sabrCount = 0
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
                if (CapturedStreamRules.isSabrOrUmp(plain)) {
                    sabrCount++
                    continue
                }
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
            if (CapturedStreamRules.isSabrOrUmp(rawUrl)) {
                sabrCount++
                continue
            }
            out.add(CipherFormat(itag, rawUrl, s, sp, isVideo, isAudio, isMuxed, height, bitrate, label, codec))
        }
        return sabrCount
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
