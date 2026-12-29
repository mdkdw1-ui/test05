package com.dsa.test05

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 폰 직접 인증 InnerTube 호출을 단위 테스트에서 대체할 수 있게 분리한 함수형 인터페이스.
 * 요청 헤더(쿠키·SAPISIDHASH 포함)는 요청 바이트로만 쓰이며 로그·진단·토스트에 절대 남기지 않습니다.
 */
fun interface PhoneInnerTubeFetcher {
    fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult
}

/** InnerTube 클라이언트 설정(v1.47 우선순위: TVHTML5 → MWEB → WEB → WEB_CREATOR). */
data class InnerTubeClient(
    val clientName: String,
    val clientVersion: String,
    val clientNameHeader: String,
    val userAgent: String
)

/**
 * 폰 직접 인증 InnerTube(Stage -1) 해석 결과.
 * - [status] 는 진단에 넣어도 안전한 고정 코드만 가집니다.
 * - 성공 [Success] 의 선택 객체에는 스트림 URL 이 내부 값으로만 들어가며,
 *   [Success.httpHeaders] 에는 User-Agent / Origin / Referer 만 들어갑니다(Cookie·Authorization 없음).
 */
sealed class PhoneInnerTubeOutcome {
    abstract val status: String
    abstract val elapsedMs: Long

    data class Success(
        val selection: StreamSelection,
        val height: Int,
        val qualityLabel: String,
        val kind: String,
        val qualities: List<QualityOption>,
        val httpHeaders: Map<String, String>,
        val client: String,
        override val elapsedMs: Long,
        /**
         * TV 단일 MP4 우선 모드용 보조 후보: 같은 응답에 평문 progressive(영상+오디오 한 파일)가 있으면
         * 그 선택을 담습니다. 폰 재생 선택([selection])과 [kind]/[height] 는 그대로 유지됩니다.
         */
        val progressive: StreamSelection.Progressive? = null,
        /**
         * v1.48: TVHTML5/MWEB 360p(itag=18) progressive 임시 빠른 시작 결과.
         * [selection] 의 source 는 [StreamSource.PHONE_FAST] 이며, 뒤에서 서버 HD 로 업그레이드합니다.
         */
        val fastStart: Boolean = false
    ) : PhoneInnerTubeOutcome() {
        override val status: String get() = PhoneInnerTubeResolver.STATUS_OK

        /** [StreamPrefetchCache] 저장용(서버 Stage 0 성공과 같은 형태). source 는 PHONE 그대로 유지됩니다. */
        fun toServerSuccess(): ServerResolveOutcome.Success = ServerResolveOutcome.Success(
            selection = selection,
            height = height,
            qualityLabel = qualityLabel,
            kind = kind,
            qualities = qualities,
            httpHeaders = httpHeaders,
            client = client
        )
    }

    data class Failure(
        override val status: String,
        override val elapsedMs: Long,
        val httpStatus: Int = 0,
        val client: String = "",
        /** 진단용 안전 원인 코드(쿠키·URL 없음): IO_ERR / PARSE_ERR / NO_SD / PS_... / EMPTY_BODY 등. */
        val detail: String = ""
    ) : PhoneInnerTubeOutcome()
}

/**
 * v1.22 Stage -1: 폰에 저장된 WebView 로그인 쿠키 + `SAPISIDHASH` 로 YouTube InnerTube `player` 를
 * 직접 호출해 서버(oravm1) 부하 0 으로 HD(>=720p, 최대 2160p) 평문 스트림을 즉시 얻는 순수 Kotlin 로직.
 *
 * - Android 의존성이 없어 JVM 단위 테스트로 검증합니다(쿠키 문자열은 호출자가 넘겨줍니다).
 * - 공개 저장소이므로 API 키·토큰·실서버 주소를 하드코딩하지 않습니다(keyless 공개 엔드포인트만 사용).
 * - 쿠키·SAPISID·SAPISIDHASH·스트림 URL 은 로그/진단/토스트/결과 상태 문자열에 절대 넣지 않습니다.
 * - 실패 시 안전한 고정 코드만 돌려주고, 호출부가 기존 서버 Stage 0 → Stage 1 → Stage 2 → 웹 폴백으로
 *   지체 없이 내려가게 합니다.
 */
object PhoneInnerTubeResolver {

    const val STATUS_OK = "OK"
    const val STATUS_NO_COOKIE = "NO_COOKIE"
    const val STATUS_CIPHER_ONLY = "CIPHER_ONLY"
    const val STATUS_LOW_RES_ONLY = "LOW_RES_ONLY"
    const val STATUS_LOGIN_REQUIRED = "LOGIN_REQUIRED"
    const val STATUS_BOT_CHECK = "BOT_CHECK"
    const val STATUS_HTTP_ERR = "HTTP_ERR"
    const val STATUS_TIMEOUT = "TIMEOUT"
    const val STATUS_ERROR = "ERROR"
    /** v1.51: 유튜브에서 삭제·제거된 영상(playabilityStatus ERROR + 삭제 사유). */
    const val STATUS_VIDEO_DELETED = DeletedVideoRules.STATUS_VIDEO_DELETED

    const val ORIGIN = "https://www.youtube.com"
    const val REFERER = "https://www.youtube.com/"
    const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
    @Volatile var connectionOpener: ((URL) -> HttpURLConnection)? = null

    const val WEB_CLIENT_VERSION = "2.20250312.01.00"
    const val TV_CLIENT_VERSION = "7.20250312.16.00"
    const val WEB_CREATOR_CLIENT_VERSION = "1.20250312.01.00"

    const val CONNECT_TIMEOUT_MS = 2_000
    const val READ_TIMEOUT_MS = 2_500
    const val TOTAL_BUDGET_MS = 3_500L

    /** 이 아래(360p 등) 화질만 평문이면 채택하지 않고 기존 경로로 내려갑니다. */
    const val MIN_HD_HEIGHT = 720
    /** v1.48: fast-start 로 허용하는 최대 높이(360p)와 전용 progressive itag(18). */
    const val FAST_START_MAX_HEIGHT = FastStartUpgradeRules.FAST_START_MAX_HEIGHT
    const val FAST_START_ITAG = FastStartUpgradeRules.FAST_START_ITAG
    /** 최대 4K(2160p) 상한. */
    const val MAX_HEIGHT_CAP = 2160

    const val KIND_MERGED = "merged"
    const val KIND_PROGRESSIVE = "progressive"

    const val HEADER_CONTENT_TYPE = "Content-Type"
    const val CONTENT_TYPE_JSON_UTF8 = "application/json; charset=utf-8"
    const val HEADER_COOKIE = "Cookie"
    const val HEADER_AUTHORIZATION = "Authorization"

    private const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val UA_TV =
        "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.1.1026294-gold " +
            "(unlike Gecko) v8/8.8.278.8-jit gles Starboard/17"

    /**
     * v1.47 시도·채택 우선순위: TVHTML5 → MWEB → WEB → WEB_CREATOR.
     * v1.46 실기기 로그에서 WEB_CREATOR(1순위) 스트림이 오프셋 403을 냈기 때문에
     * 같은 HTTP 200을 주던 TVHTML5/MWEB/WEB를 먼저 채택하는 실험입니다.
     */
    val CLIENTS: List<InnerTubeClient> = listOf(
        InnerTubeClient("TVHTML5", TV_CLIENT_VERSION, "7", UA_TV),
        InnerTubeClient("MWEB", WEB_CLIENT_VERSION, "2", UA_MOBILE),
        InnerTubeClient("WEB", WEB_CLIENT_VERSION, "1", UA_DESKTOP),
        InnerTubeClient("WEB_CREATOR", WEB_CREATOR_CLIENT_VERSION, "62", UA_DESKTOP)
    )

    /** 로그의 `c=` 값으로 쓰는 안전한 짧은 클라이언트 태그(버전·요청 내용 없음). */
    fun clientTagOf(clientName: String?): String {
        val t = clientName?.trim().orEmpty().uppercase(Locale.ROOT)
        val safe = t.filter { it.isLetterOrDigit() || it == '_' }.take(12)
        return safe.ifBlank { "none" }
    }

    /** 제외 목록(exclude used client)을 뺀 우선순위 후보. 모두 제외되면 전체 순서로 순환합니다. */
    fun candidateClients(excludeClients: Set<String>): List<InnerTubeClient> {
        val excluded = excludeClients.map { it.trim().uppercase(Locale.ROOT) }.toSet()
        val remaining = CLIENTS.filter { it.clientName.uppercase(Locale.ROOT) !in excluded }
        return remaining.ifEmpty { CLIENTS }
    }

    private const val HEX = "0123456789abcdef"
    private val KNOWN_DIAG_STATUSES = listOf(
        STATUS_NO_COOKIE,
        STATUS_CIPHER_ONLY,
        STATUS_VIDEO_DELETED,
        STATUS_LOW_RES_ONLY,
        STATUS_LOGIN_REQUIRED,
        STATUS_BOT_CHECK,
        STATUS_HTTP_ERR,
        STATUS_TIMEOUT,
        STATUS_ERROR,
        STATUS_OK
    )
    private val MS_SUFFIX = Regex("^\\d{1,5}ms$")
    private val HEIGHT_MS_SUFFIX = Regex("^\\d{3,4}p_\\d{1,5}ms$")

    // ---------------------------------------------------------------- SAPISIDHASH / 쿠키

    /**
     * 표준 `SAPISIDHASH` 헤더 값을 만듭니다.
     * `SAPISIDHASH ${nowSec}_${sha1("${nowSec} ${sapisid} ${origin}")}` (소문자 40자리 hex).
     */
    fun buildSapisidHash(sapisid: String, origin: String = ORIGIN, nowSec: Long): String {
        val input = "$nowSec $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sha1 = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
        return "SAPISIDHASH ${nowSec}_$sha1"
    }

    /**
     * Cookie 헤더 문자열에서 SAPISID 값을 꺼냅니다.
     * 우선순위: `SAPISID` → `__Secure-3PAPISID` → `__Secure-1PAPISID`. 없으면 null.
     */
    fun extractSapisid(cookieHeader: String?): String? {
        val text = cookieHeader?.trim().orEmpty()
        if (text.isEmpty()) return null
        val values = LinkedHashMap<String, String>()
        for (part in text.split(';')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val eq = p.indexOf('=')
            if (eq <= 0) continue
            val name = p.substring(0, eq).trim()
            val value = p.substring(eq + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty() && !values.containsKey(name)) {
                values[name] = value
            }
        }
        return values["SAPISID"]
            ?: values["__Secure-3PAPISID"]
            ?: values["__Secure-1PAPISID"]
    }

    // ---------------------------------------------------------------- 요청 생성

    /** 클라이언트별 요청 헤더(쿠키·SAPISIDHASH 포함 — 외부 노출 금지). */
    fun buildClientHeaders(
        client: InnerTubeClient,
        cookieHeader: String,
        sapisid: String,
        nowSec: Long
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers[HEADER_CONTENT_TYPE] = CONTENT_TYPE_JSON_UTF8
        headers["Accept"] = "application/json"
        headers["User-Agent"] = client.userAgent
        headers[HEADER_COOKIE] = cookieHeader
        headers[HEADER_AUTHORIZATION] = buildSapisidHash(sapisid, ORIGIN, nowSec)
        headers["X-YouTube-Client-Name"] = client.clientNameHeader
        headers["X-YouTube-Client-Version"] = client.clientVersion
        headers["Origin"] = ORIGIN
        headers["Referer"] = REFERER
        if (client.clientName == "WEB" || client.clientName == "WEB_CREATOR") headers["X-Origin"] = ORIGIN
        return headers
    }

    /** InnerTube player 요청 본문(JSON). */
    fun buildRequestBody(
        client: InnerTubeClient,
        videoId: String,
        hl: String = "ko",
        gl: String = "KR",
        signatureTimestamp: Int? = null
    ): String {
        val clientJson = JSONObject()
            .put("clientName", client.clientName)
            .put("clientVersion", client.clientVersion)
            .put("hl", hl)
            .put("gl", gl)
        val root = JSONObject()
            .put("context", JSONObject().put("client", clientJson))
            .put("videoId", videoId)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        if (signatureTimestamp != null && signatureTimestamp > 0) {
            root.put(
                "playbackContext",
                JSONObject().put(
                    "contentPlaybackContext",
                    JSONObject()
                        .put("html5Preference", "HTML5_PREF_WANTS")
                        .put("signatureTimestamp", signatureTimestamp)
                )
            )
        }
        return root.toString()
    }

    // ---------------------------------------------------------------- 해석

    /**
     * 폰 직접 인증 InnerTube 로 HD 평문 스트림을 해석합니다(블로킹 — 백그라운드 스레드에서 호출).
     *
     * - 쿠키가 없거나 SAPISID 계열 값이 없으면 네트워크 호출 없이 [STATUS_NO_COOKIE].
     * - 각 요청 connect 2초 / read 3초, 전체 경과가 [TOTAL_BUDGET_MS] 를 넘으면 남은 클라이언트 시도를 중단합니다.
     * - 성공 시 평문 URL 이 있는 720p~2160p 최고 화질만 채택하고, 360p 등 저화질뿐이면 [STATUS_LOW_RES_ONLY].
     * - 반환값의 상태·진단 토큰에는 쿠키·해시·URL 이 절대 들어가지 않습니다.
     */
    fun resolve(
        videoId: String,
        cookieHeader: String?,
        preferHeight: Int? = null,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        fetcher: PhoneInnerTubeFetcher = UrlConnectionPhoneInnerTubePoster,
        clock: () -> Long = { System.currentTimeMillis() },
        parallel: Boolean = (fetcher === UrlConnectionPhoneInnerTubePoster),
        decipher: PhoneCipherDecipher? = null,
        /** v1.47: 이미 써 본(스트림 403을 낸) 클라이언트를 재해석에서 제외합니다. */
        excludeClients: Set<String> = emptySet(),
        /**
         * v1.48: TVHTML5/MWEB 의 itag=18 360p progressive 를 HD 미달로 버리지 않고
         * 임시 빠른 시작([PhoneInnerTubeOutcome.Success.fastStart]) 후보로 채택합니다.
         * 기본 false(기존 호출·테스트 동작 유지). 앱 재생 시작 경로는 true 로 호출합니다.
         */
        fastStart360: Boolean = false
    ): PhoneInnerTubeOutcome {
        val startMs = clock()
        val id = videoId.trim()
        if (!YouTubeParser.isValidVideoId(id)) {
            return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsed(startMs, clock()))
        }
        val cookie = cookieHeader?.trim().orEmpty()
        val sapisid = extractSapisid(cookie)
        if (cookie.isEmpty() || sapisid == null) {
            return PhoneInnerTubeOutcome.Failure(STATUS_NO_COOKIE, elapsed(startMs, clock()))
        }
        val candidates = candidateClients(excludeClients)
        if (parallel && candidates.size > 1) {
            return resolveParallel(
                id, cookie, sapisid, preferHeight, nowSec, fetcher, clock, startMs, decipher, candidates, fastStart360
            )
        }

        var lastFailure: PhoneInnerTubeOutcome.Failure? = null
        for (client in candidates) {
            val remaining = TOTAL_BUDGET_MS - elapsed(startMs, clock())
            if (remaining <= 0L) {
                return lastFailure ?: PhoneInnerTubeOutcome.Failure(
                    STATUS_TIMEOUT,
                    elapsed(startMs, clock()),
                    client = client.clientName
                )
            }
            val fetched = fetchSingleClient(
                client, id, cookie, sapisid, preferHeight, nowSec, fetcher, clock, startMs, remaining, null,
                allowFastStart360 = fastStart360
            )
            val outcome = fetched.first
            if (outcome is PhoneInnerTubeOutcome.Success) {
                // v1.50: st=OK 평문 URL 의 원문 n 파라미터를 채택 직전에 변환합니다.
                return adoptPlainSuccess(id, outcome, decipher, startMs, clock)
            }
            val failure = outcome as PhoneInnerTubeOutcome.Failure
            if (decipher != null && fetched.second != null &&
                (failure.status == STATUS_CIPHER_ONLY || failure.status == STATUS_LOW_RES_ONLY)
            ) {
                val solved = PhoneCipherHelper.selectAndDecipher(
                    fetched.second!!, id, client, preferHeight, elapsed(startMs, clock()), decipher,
                    fastStart360 = fastStart360
                )
                if (solved is PhoneInnerTubeOutcome.Success) return solved
            }
            // v1.51: 삭제는 다른 클라이언트 시도와 무관하게 확정 신호이므로 즉시 돌려줍니다.
            if (failure.status == STATUS_VIDEO_DELETED) return failure
            if (failure.status == STATUS_TIMEOUT) return failure
            lastFailure = failure
        }
        return lastFailure ?: PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsed(startMs, clock()))
    }

    private fun resolveParallel(
        videoId: String,
        cookie: String,
        sapisid: String,
        preferHeight: Int?,
        nowSec: Long,
        fetcher: PhoneInnerTubeFetcher,
        clock: () -> Long,
        startMs: Long,
        decipher: PhoneCipherDecipher?,
        candidates: List<InnerTubeClient>,
        fastStart360: Boolean = false
    ): PhoneInnerTubeOutcome {
        val n = candidates.size
        val results = arrayOfNulls<Pair<PhoneInnerTubeOutcome, String?>>(n)
        val lock = Object()
        val seq = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(n) { r ->
            Thread(r, "phone-it-${seq.incrementAndGet()}").apply { isDaemon = true }
        }
        // v1.43: 출발 전 STS 동기 블로킹 제거 — 캐시가 신선하면 즉시 사용하고, 미캐시면 비동기 워밍만 걸어 둡니다.
        val useEjs = decipher === EjsWebViewCipherDecipher
        if (useEjs && EjsWebViewCipherDecipher.cachedSignatureTimestampIfFresh() == null) {
            EjsWebViewCipherDecipher.warmSignatureTimestampAsync()
        }
        val stsProvider: () -> Int? = {
            if (useEjs) EjsWebViewCipherDecipher.cachedSignatureTimestampIfFresh() else null
        }
        try {
            // 네 요청은 동시에 보내되, 채택·복호화는 반드시 candidates 우선순위 순서로만 합니다.
            for ((index, client) in candidates.withIndex()) {
                executor.execute {
                    val fetched: Pair<PhoneInnerTubeOutcome, String?> = try {
                        val remaining = TOTAL_BUDGET_MS - elapsed(startMs, clock())
                        if (remaining <= 0L) {
                            PhoneInnerTubeOutcome.Failure(
                                STATUS_TIMEOUT, elapsed(startMs, clock()), client = client.clientName
                            ) to null
                        } else {
                            fetchSingleClient(
                                client, videoId, cookie, sapisid, preferHeight, nowSec,
                                fetcher, clock, startMs, remaining, null, stsProvider,
                                allowFastStart360 = fastStart360
                            )
                        }
                    } catch (_: Exception) {
                        PhoneInnerTubeOutcome.Failure(
                            STATUS_ERROR, elapsed(startMs, clock()), client = client.clientName
                        ) to null
                    }
                    synchronized(lock) {
                        results[index] = fetched
                        lock.notifyAll()
                    }
                }
            }
            val failures = ArrayList<PhoneInnerTubeOutcome.Failure>(n)
            var fallbackSuccess: PhoneInnerTubeOutcome.Success? = null
            var bestDetail = "DECIPHER_ERR"
            var bestClient = ""
            var bestRank = 99
            for ((index, client) in candidates.withIndex()) {
                var fetched: Pair<PhoneInnerTubeOutcome, String?>?
                synchronized(lock) {
                    while (results[index] == null) {
                        val remaining = TOTAL_BUDGET_MS - elapsed(startMs, clock())
                        if (remaining <= 0L) break
                        try {
                            lock.wait(minOf(remaining, 50L))
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                    fetched = results[index]
                }
                val pair = fetched
                if (pair == null) {
                    failures.add(PhoneInnerTubeOutcome.Failure(
                        STATUS_TIMEOUT, elapsed(startMs, clock()), client = client.clientName
                    ))
                    continue
                }
                val outcome = pair.first
                if (outcome is PhoneInnerTubeOutcome.Success) {
                    // 앞선 우선순위 후보들이 모두 실패했고 이 후보가 최초 성공 → 즉시 채택.
                    // v1.50: st=OK 평문 URL 의 원문 n 파라미터를 채택 직전에 변환합니다.
                    return adoptPlainSuccess(videoId, outcome, decipher, startMs, clock)
                }
                val failure = outcome as PhoneInnerTubeOutcome.Failure
                failures.add(failure)
                val body = pair.second
                if (decipher != null && !body.isNullOrBlank() &&
                    (failure.status == STATUS_CIPHER_ONLY || failure.status == STATUS_LOW_RES_ONLY)
                ) {
                    PlaybackDebugLog.add(
                        "ITUBE_EARLY",
                        "c=${client.clientName} st=${failure.status} ms=${elapsed(startMs, clock())}"
                    )
                    val solved = try {
                        PhoneCipherHelper.selectAndDecipher(
                            body, videoId, client, preferHeight, elapsed(startMs, clock()), decipher,
                            fastStart360 = fastStart360
                        )
                    } catch (_: Exception) {
                        null
                    }
                    // v1.49: fastStart360 이면 암호화 응답에서 복호화한 TVHTML5/MWEB itag=18 360p(PHONE_FAST)를
                    // HD 와 마찬가지로 즉시 채택합니다(서버 warm 은 병렬로 계속되어 720p 도착 시 업그레이드).
                    if (solved is PhoneInnerTubeOutcome.Success &&
                        (preferHeight != null || solved.fastStart || solved.height >= MIN_HD_HEIGHT)
                    ) {
                        val fsTag = if (solved.fastStart) " fs=1" else ""
                        PlaybackDebugLog.add(
                            "ITUBE_EARLY",
                            "c=${client.clientName} ok h=${solved.height}$fsTag ms=${elapsed(startMs, clock())}"
                        )
                        return solved.copy(elapsedMs = elapsed(startMs, clock()))
                    }
                    if (solved is PhoneInnerTubeOutcome.Success) {
                        if (fallbackSuccess == null || solved.height > fallbackSuccess.height) {
                            fallbackSuccess = solved
                        }
                        val d = "LOWRES_${solved.height}"
                        PlaybackDebugLog.add("ITUBE_EARLY", "c=${client.clientName} fail d=$d ms=${elapsed(startMs, clock())}")
                    } else {
                        val d = when (solved) {
                            is PhoneInnerTubeOutcome.Failure -> solved.detail.take(24).ifBlank { "none" }
                            else -> "none"
                        }
                        PlaybackDebugLog.add("ITUBE_EARLY", "c=${client.clientName} fail d=$d ms=${elapsed(startMs, clock())}")
                        if (solved is PhoneInnerTubeOutcome.Failure && solved.detail.isNotBlank()) {
                            val rank = when {
                                solved.detail.startsWith("V_") || solved.detail.startsWith("A_") || solved.detail.startsWith("P_") -> 0
                                solved.detail.startsWith("NO_HD_") -> 1
                                solved.detail.startsWith("SABR_") -> 2
                                else -> 3
                            }
                            if (rank < bestRank) {
                                bestRank = rank
                                bestDetail = solved.detail
                                bestClient = solved.client
                            }
                        }
                    }
                }
            }
            fallbackSuccess?.let { return it.copy(elapsedMs = elapsed(startMs, clock())) }
            val best = failures.minByOrNull { failurePriority(it.status) }
            return (best ?: PhoneInnerTubeOutcome.Failure(STATUS_CIPHER_ONLY, elapsed(startMs, clock())))
                .copy(
                    elapsedMs = elapsed(startMs, clock()),
                    client = bestClient.ifBlank { best?.client.orEmpty() },
                    detail = if (bestDetail != "DECIPHER_ERR") bestDetail else best?.detail.orEmpty()
                )
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * v1.50: `st=OK` 평문 URL 응답을 채택하기 직전에, 아직 변환되지 않은 `n=`(스로틀링) 파라미터를
     * CIPHER_ONLY 경로([PhoneCipherHelper.selectAndDecipher] → resolveFormatUrl)와 같은 [decipher] 로 변환합니다.
     *
     * 2026-12-28 01:20 실기기 로그에서 TVHTML5 `st=OK` 의 itag=18 평문 URL 은 `nLen=16`(원문) 이라
     * EJS_S 없이 pos=0 부터 403 이 났고, EJS 를 거친 CIPHER_ONLY 경로(nLen=14)만 206 으로 재생됐습니다.
     * `n=` 이 없거나 decipher 가 null, 변환 실패 시에는 기존 URL 을 그대로 유지합니다.
     */
    private fun adoptPlainSuccess(
        videoId: String,
        outcome: PhoneInnerTubeOutcome.Success,
        decipher: PhoneCipherDecipher?,
        startMs: Long,
        clock: () -> Long
    ): PhoneInnerTubeOutcome.Success {
        if (decipher == null) return outcome.copy(elapsedMs = elapsed(startMs, clock()))
        val sel = outcome.selection
        val newSel: StreamSelection = when (sel) {
            is StreamSelection.Progressive ->
                sel.copy(url = PhoneCipherHelper.deobfuscateNIfPresent(sel.url, videoId, decipher))
            is StreamSelection.Merged -> sel.copy(
                videoUrl = PhoneCipherHelper.deobfuscateNIfPresent(sel.videoUrl, videoId, decipher),
                audioUrl = PhoneCipherHelper.deobfuscateNIfPresent(sel.audioUrl, videoId, decipher)
            )
            is StreamSelection.WebFallback -> sel
        }
        val prog = outcome.progressive
        val newProg: StreamSelection.Progressive? = when {
            prog == null -> null
            sel is StreamSelection.Progressive && prog == sel -> newSel as StreamSelection.Progressive
            else -> prog.copy(url = PhoneCipherHelper.deobfuscateNIfPresent(prog.url, videoId, decipher))
        }
        if (newSel != sel || newProg != prog) {
            val sampleUrl = when (newSel) {
                is StreamSelection.Progressive -> newSel.url
                is StreamSelection.Merged -> newSel.videoUrl
                is StreamSelection.WebFallback -> ""
            }
            PlaybackDebugLog.add(
                "PHONE_N",
                "c=${clientTagOf(outcome.client)} h=${outcome.height} fs=${if (outcome.fastStart) 1 else 0} " +
                    "n=1 p=[${PlaybackDebugLog.summarizeUrl(sampleUrl)}]"
            )
            return outcome.copy(selection = newSel, progressive = newProg, elapsedMs = elapsed(startMs, clock()))
        }
        return outcome.copy(elapsedMs = elapsed(startMs, clock()))
    }

    private fun failurePriority(status: String): Int = when (status) {
        STATUS_VIDEO_DELETED -> -1
        STATUS_CIPHER_ONLY -> 0
        STATUS_LOW_RES_ONLY -> 1
        STATUS_BOT_CHECK -> 2
        STATUS_LOGIN_REQUIRED -> 3
        STATUS_HTTP_ERR -> 4
        STATUS_ERROR -> 5
        STATUS_TIMEOUT -> 6
        else -> 7
    }

    private fun fetchSingleClient(
        client: InnerTubeClient,
        videoId: String,
        cookie: String,
        sapisid: String,
        preferHeight: Int?,
        nowSec: Long,
        fetcher: PhoneInnerTubeFetcher,
        clock: () -> Long,
        startMs: Long,
        remainingMs: Long,
        cipherCandidates: ConcurrentLinkedQueue<Pair<String, InnerTubeClient>>?,
        signatureTimestampProvider: () -> Int? = { null },
        allowFastStart360: Boolean = false
    ): Pair<PhoneInnerTubeOutcome, String?> {
        val connectTimeout = minOf(CONNECT_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(1)
        val readTimeout = minOf(READ_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(1)
        val headers = buildClientHeaders(client, cookie, sapisid, nowSec)
        val wantsSts = client.clientName in setOf("TVHTML5", "MWEB", "WEB", "WEB_CREATOR")
        val signatureTimestamp = if (wantsSts) signatureTimestampProvider() else null
        val body = buildRequestBody(client, videoId, signatureTimestamp = signatureTimestamp)
        val result = try {
            fetcher.post(PLAYER_URL, headers, body, connectTimeout, readTimeout)
        } catch (_: SocketTimeoutException) {
            ServerHttpResult(timedOut = true)
        } catch (_: IOException) {
            ServerHttpResult(ioError = true)
        } catch (_: Exception) {
            ServerHttpResult(ioError = true)
        }
        val elapsedNow = elapsed(startMs, clock())
        if (result.timedOut) {
            return PhoneInnerTubeOutcome.Failure(STATUS_TIMEOUT, elapsedNow, client = client.clientName) to null
        }
        if (result.ioError) {
            return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsedNow, client = client.clientName, detail = "IO_ERR") to null
        }
        if (result.statusCode !in 200..299) {
            PlaybackDebugLog.add("ITUBE", "c=${client.clientName} http=${result.statusCode} ms=$elapsedNow")
            return PhoneInnerTubeOutcome.Failure(
                STATUS_HTTP_ERR,
                elapsedNow,
                httpStatus = result.statusCode,
                client = client.clientName
            ) to null
        }
        val outcome = evaluateResponse(result.body, preferHeight, elapsedNow, client, allowFastStart360)
        val stsTag = if (wantsSts) (signatureTimestamp ?: 0).toString() else "na"
        PlaybackDebugLog.add("ITUBE", "c=${client.clientName} http=${result.statusCode} sts=$stsTag st=${outcome.status} ms=$elapsedNow d=${(outcome as? PhoneInnerTubeOutcome.Failure)?.detail.orEmpty().ifBlank { "na" }}")
        if (outcome is PhoneInnerTubeOutcome.Failure &&
            (outcome.status == STATUS_CIPHER_ONLY || outcome.status == STATUS_LOW_RES_ONLY) &&
            result.body.isNotBlank()
        ) {
            cipherCandidates?.add(result.body to client)
            return outcome to result.body
        }
        return outcome to null
    }

    /**
     * InnerTube player 응답(200 OK 본문)을 해석합니다(순수 로직).
     * 기존 [StreamSelector.select] 를 재사용해 평문 URL 만 고르고, 720p 미만은 버립니다.
     * v1.48: [allowFastStart360] 이면 TVHTML5/MWEB 의 itag=18 360p progressive 만 fast-start 로 허용합니다.
     */
    fun evaluateResponse(
        body: String?,
        preferHeight: Int?,
        elapsedMs: Long,
        client: InnerTubeClient,
        allowFastStart360: Boolean = false
    ): PhoneInnerTubeOutcome {
        if (body.isNullOrBlank()) {
            return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsedMs, 200, client.clientName, "EMPTY_BODY")
        }
        val parsed = StreamSelector.parse(body)
        if (!parsed.found) {
            val truncated = body.length >= UrlConnectionPhoneInnerTubePoster.MAX_BODY_CHARS
            return PhoneInnerTubeOutcome.Failure(
                STATUS_ERROR, elapsedMs, 200, client.clientName,
                if (truncated) "BODY_TRUNC" else "PARSE_ERR"
            )
        }
        val status = parsed.status.trim().uppercase(Locale.ROOT)
        val reason = parsed.reason.lowercase(Locale.ROOT)
        if (status != "OK") {
            // v1.51: 유튜브에서 삭제·제거된 영상만 별도 상태로 확정합니다(비공개·지역·로그인/봇 확인은 제외).
            if (DeletedVideoRules.isDeletedPlayerStatus(status, parsed.reason)) {
                return PhoneInnerTubeOutcome.Failure(
                    STATUS_VIDEO_DELETED, elapsedMs, 200, client.clientName, "DELETED"
                )
            }
            if (reason.contains("bot") || reason.contains("captcha") || reason.contains("robot")) {
                return PhoneInnerTubeOutcome.Failure(STATUS_BOT_CHECK, elapsedMs, 200, client.clientName)
            }
            if (status == "LOGIN_REQUIRED" || status.startsWith("AGE_") ||
                reason.contains("sign in") || reason.contains("login")
            ) {
                return PhoneInnerTubeOutcome.Failure(STATUS_LOGIN_REQUIRED, elapsedMs, 200, client.clientName)
            }
            val psCode = CapturedStreamRules.sanitizeToken(status, 18).ifBlank { "OTHER" }
            return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsedMs, 200, client.clientName, "PS_$psCode")
        }
        if (parsed.streamingData == null) {
            return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsedMs, 200, client.clientName, "NO_SD")
        }

        val autoSel = StreamSelector.select(body, null)
        if (autoSel is StreamSelection.WebFallback) {
            return when (autoSel.reason) {
                StreamSelector.REASON_NO_PLAIN_URL ->
                    PhoneInnerTubeOutcome.Failure(STATUS_CIPHER_ONLY, elapsedMs, 200, client.clientName)
                else -> PhoneInnerTubeOutcome.Failure(
                    STATUS_ERROR, elapsedMs, 200, client.clientName,
                    CapturedStreamRules.sanitizeToken("SEL_${autoSel.reason}", 24)
                )
            }
        }

        var chosen: StreamSelection = autoSel
        if (chosen.height > MAX_HEIGHT_CAP) {
            val capped = chosen.qualities.firstOrNull { it.height in MIN_HD_HEIGHT..MAX_HEIGHT_CAP }
                ?: return PhoneInnerTubeOutcome.Failure(STATUS_LOW_RES_ONLY, elapsedMs, 200, client.clientName)
            val cappedSel = StreamSelector.select(body, capped.height)
            if (cappedSel is StreamSelection.WebFallback) {
                return PhoneInnerTubeOutcome.Failure(STATUS_ERROR, elapsedMs, 200, client.clientName, "CAP_FAIL")
            }
            chosen = cappedSel
        }

        // 재생 헤더에는 안전한 3종만: User-Agent / Origin / Referer (Cookie·Authorization 없음).
        val headers = ServerResolverRules.sanitizeHeaders(
            mapOf(
                "User-Agent" to client.userAgent,
                "Origin" to ORIGIN,
                "Referer" to REFERER
            )
        )

        if (preferHeight != null) {
            // v1.48: 360p fast-start 재해석·화질 선택(360) — TVHTML5/MWEB 의 itag=18 progressive 만 허용합니다.
            if (preferHeight == FAST_START_MAX_HEIGHT && allowFastStart360) {
                val fast = fastStartSelection(body, client, headers)
                    ?: return PhoneInnerTubeOutcome.Failure(STATUS_LOW_RES_ONLY, elapsedMs, 200, client.clientName)
                return fastStartSuccess(fast, client, elapsedMs)
            }
            if (preferHeight < MIN_HD_HEIGHT || preferHeight > MAX_HEIGHT_CAP) {
                return PhoneInnerTubeOutcome.Failure(STATUS_LOW_RES_ONLY, elapsedMs, 200, client.clientName)
            }
            val prefSel = StreamSelector.select(body, preferHeight)
            if (prefSel is StreamSelection.WebFallback || prefSel.height != preferHeight) {
                return PhoneInnerTubeOutcome.Failure(STATUS_LOW_RES_ONLY, elapsedMs, 200, client.clientName)
            }
            chosen = prefSel
        }

        if (chosen.height < MIN_HD_HEIGHT) {
            // v1.48: TVHTML5/MWEB 360p(itag=18) progressive 는 HD 미달로 버리지 않고 임시 빠른 시작으로 채택합니다.
            if (allowFastStart360) {
                val fast = fastStartSelection(body, client, headers)
                if (fast != null) return fastStartSuccess(fast, client, elapsedMs)
            }
            return PhoneInnerTubeOutcome.Failure(STATUS_LOW_RES_ONLY, elapsedMs, 200, client.clientName)
        }

        val selection = withPhoneSource(chosen, headers)
        val kind = if (selection is StreamSelection.Merged) KIND_MERGED else KIND_PROGRESSIVE
        // 폰 재생 선택은 그대로 두고, TV용 단일 MP4(progressive) 후보만 보조로 함께 담습니다.
        val progressive = StreamSelector.selectProgressive(body)
            ?.copy(source = StreamSource.PHONE, httpHeaders = headers)
            ?: (selection as? StreamSelection.Progressive)
        return PhoneInnerTubeOutcome.Success(
            selection = selection,
            height = selection.height,
            qualityLabel = selection.qualityLabel,
            kind = kind,
            qualities = selection.qualities,
            httpHeaders = headers,
            client = client.clientName,
            elapsedMs = elapsedMs,
            progressive = progressive
        )
    }

    /**
     * v1.48: TVHTML5/MWEB 응답에 평문 `itag=18` progressive 360p 가 있으면 [StreamSource.PHONE_FAST] 후보로 돌려줍니다.
     * 다른 클라이언트(WEB/WEB_CREATOR)나 다른 itag/해상도는 fast-start 로 채택하지 않습니다.
     */
    private fun fastStartSelection(
        body: String,
        client: InnerTubeClient,
        headers: Map<String, String>
    ): StreamSelection.Progressive? {
        if (!FastStartUpgradeRules.isFastStartClient(client.clientName)) return null
        val prog = StreamSelector.selectProgressiveByItag(body, FAST_START_ITAG, FAST_START_MAX_HEIGHT) ?: return null
        if (!FastStartUpgradeRules.isFastStartCandidate(client.clientName, FAST_START_ITAG, prog.height, KIND_PROGRESSIVE)) {
            return null
        }
        return prog.copy(source = StreamSource.PHONE_FAST, httpHeaders = headers)
    }

    private fun fastStartSuccess(
        progressive: StreamSelection.Progressive,
        client: InnerTubeClient,
        elapsedMs: Long
    ): PhoneInnerTubeOutcome.Success = PhoneInnerTubeOutcome.Success(
        selection = progressive,
        height = progressive.height,
        qualityLabel = progressive.qualityLabel,
        kind = KIND_PROGRESSIVE,
        qualities = progressive.qualities,
        httpHeaders = progressive.httpHeaders,
        client = client.clientName,
        elapsedMs = elapsedMs,
        progressive = progressive,
        fastStart = true
    )

    private fun withPhoneSource(
        selection: StreamSelection,
        headers: Map<String, String>
    ): StreamSelection = when (selection) {
        is StreamSelection.Merged -> selection.copy(source = StreamSource.PHONE, httpHeaders = headers)
        is StreamSelection.Progressive -> selection.copy(source = StreamSource.PHONE, httpHeaders = headers)
        is StreamSelection.WebFallback -> selection
    }

    // ---------------------------------------------------------------- 진단 토큰

    /**
     * 진단용 1토큰: `OK_1080p_480ms` / `CIPHER_ONLY_390ms` / `TIMEOUT_4500ms` / `NO_COOKIE`.
     * 쿠키·해시·URL·토큰은 절대 포함하지 않습니다.
     */
    fun diagToken(outcome: PhoneInnerTubeOutcome): String {
        if (outcome is PhoneInnerTubeOutcome.Success) {
            val ms = outcome.elapsedMs.coerceIn(0L, 99_999L)
            val h = outcome.height.coerceIn(0, 9_999)
            return normalizeDiagToken("OK_${h}p_${ms}ms")
        }
        if (outcome.status == STATUS_NO_COOKIE) return STATUS_NO_COOKIE
        val ms = outcome.elapsedMs.coerceIn(0L, 99_999L)
        return normalizeDiagToken("${outcome.status}_${ms}ms")
    }

    /** 캐시 히트 등에서 쓰는 높이 토큰(예: `OK_1080p_0ms`). 안전 형식이 아니면 `none`. */
    fun okDiagToken(height: Int): String =
        normalizeDiagToken("OK_${height.coerceIn(0, 9_999)}p_0ms")

    /**
     * 진단 토큰을 화이트리스트(허용된 상태 코드 + 선택적 `_<높이>p` + 선택적 `_<ms>ms`)로만 통과시킵니다.
     * 그 밖의 문자열은 모두 `none` 으로 바꿔 비밀값·URL 누출을 막습니다.
     */
    fun normalizeDiagToken(raw: String?): String {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return "none"
        for (status in KNOWN_DIAG_STATUSES) {
            if (t == status) return if (status == STATUS_OK) "none" else t
            if (t.startsWith("${status}_")) {
                val rest = t.substring(status.length + 1)
                if (status == STATUS_OK) {
                    // OK 는 항상 `OK_<높이>p_<ms>ms` 형식만 허용합니다.
                    if (HEIGHT_MS_SUFFIX.matches(rest)) return t
                } else if (MS_SUFFIX.matches(rest)) {
                    return t
                }
            }
        }
        return "none"
    }

    private fun elapsed(startMs: Long, nowMs: Long): Long = (nowMs - startMs).coerceAtLeast(0L)
}

/**
 * InnerTube `player` POST 기본 구현(HttpURLConnection).
 * 요청 헤더(쿠키·SAPISIDHASH)와 응답 본문은 요청/해석에만 쓰며 로그·예외 메시지에 남기지 않습니다.
 */
object UrlConnectionPhoneInnerTubePoster : PhoneInnerTubeFetcher {

    internal const val MAX_BODY_CHARS = 2 * 1024 * 1024

    override fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): ServerHttpResult {
        var conn: HttpURLConnection? = null
        return try {
            val pu = URL(url)
            val c = (PhoneInnerTubeResolver.connectionOpener?.invoke(pu) ?: (pu.openConnection() as HttpURLConnection)).apply {
                requestMethod = "POST"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                doOutput = true
                useCaches = false
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            conn = c
            val bytes = body.toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val responseBody = try {
                stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    val sb = StringBuilder()
                    val buf = CharArray(4096)
                    while (sb.length < MAX_BODY_CHARS) {
                        val n = reader.read(buf, 0, minOf(buf.size, MAX_BODY_CHARS - sb.length))
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                } ?: ""
            } catch (_: Exception) {
                ""
            }
            ServerHttpResult(statusCode = code, body = responseBody)
        } catch (_: SocketTimeoutException) {
            ServerHttpResult(timedOut = true)
        } catch (_: IOException) {
            ServerHttpResult(ioError = true)
        } catch (_: Exception) {
            ServerHttpResult(ioError = true)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
