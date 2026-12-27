package com.dsa.test05

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube `*.c.youtube.com` / `googlevideo.com` 은 DefaultHttpDataSource 가 보내는
 * 무-Range 요청 / `Accept-Encoding: identity` 조합에서 403 을 돌려줄 수 있습니다.
 * PROBE 에서 206 이 검증된 HttpURLConnection + bounded `Range: bytes=start-end` 로 청크 재생합니다.
 *
 * v1.43 재생경로·계측:
 * - PHONE: pos=0 256KB → 이후 512KB 고정(2MB 승격 제거). SERVER/프록시: pos=0 256KB → 이후 1MB.
 * - [RNG_OPEN] / [RNG] 에 track, pos, len, dns(v6/v4/v6/dual/v4/dual/err), dnsMs, ttfbMs, redir, host 를 기록합니다.
 *   (원본 IP·전체 URL 은 절대 기록하지 않습니다.)
 * - v1.45: 첫 206 직후 별도 연결을 열던 [PROBE_1M] 프로브는 기본 OFF(RangeRetryRules.PROBE_1M_ENABLED=false).
 * - v1.46: PHONE 재생 중 403(첫 청크·다음 청크 모두)을 ExoPlayer 로 넘기기 전에 내부에서 흡수합니다.
 *   1) 200~400ms 백오프 + 지터 후 같은 청크 크기로 1회 재시도(`retry`)
 *   2) 청크 축소 사다리 `512k` → `256k` → `128k`(현재 크기보다 작은 단계만)
 *   3) URL 재해석(`resolve`, 호출당 1회·영상당 2회) 후 같은 pos 를 새 URL 로 이어받기(성공 시 sticky)
 *   4) 그래도 실패하면 마지막 예외를 ExoPlayer 로 전달 → 기존 SERVER 경로 전환
 *   시도마다 `[RNG] 403recover ... itag= track= pos= len= step= code= ms= ok=`,
 *   재해석은 `[RNG_RESOLVE] ... newHost= newSig= ms= ok=`, 결과는 `[PHONE_RECOVER] ...` 한 줄.
 * - v1.46: phoneStable 은 activity 가 넘긴 [PhoneStabilityMonitor] 가 audio 포함 전체 2MB + READY 후 3초
 *   무사고를 모두 만족할 때만 참이 되고, 403 이 나면 즉시 해제됩니다.
 * - v1.48: [StreamSource.PHONE_FAST](360p itag=18 즉시 재생)도 PHONE 과 같은 청크·403 복구 사다리를 씁니다.
 *   단, phoneStable 판정(2MB+3초)은 PHONE HD 스트림에만 적용합니다(PHONE_FAST 는 판정하지 않음).
 */
class PhoneRangeDataSource(
    private val userAgent: String,
    private val defaultHeaders: Map<String, String>,
    private val source: StreamSource = StreamSource.PHONE,
    private val track: String = "video",
    private val videoId: String = "",
    /** v1.45 호환: 모니터가 없을 때만 쓰는 기존(video 트랙 2MB) phoneStable 콜백. */
    private val onPhoneStable: (() -> Unit)? = null,
    private val stabilityMonitor: PhoneStabilityMonitor? = null,
    private val recoveryHooks: PhoneRecoveryHooks? = null,
    /** v1.47: 이 스트림 URL 을 해석한 InnerTube 클라이언트(짧은 태그, 로그 `c=`). */
    private val clientTag: String = ""
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val userAgent: String,
        private val defaultHeaders: Map<String, String>,
        private val source: StreamSource = StreamSource.PHONE,
        private val track: String = "video",
        private val videoId: String = "",
        private val onPhoneStable: (() -> Unit)? = null,
        private val stabilityMonitor: PhoneStabilityMonitor? = null,
        private val recoveryHooks: PhoneRecoveryHooks? = null,
        private val clientTag: String = ""
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PhoneRangeDataSource(
                userAgent, HashMap(defaultHeaders), source, track, videoId,
                onPhoneStable, stabilityMonitor, recoveryHooks, clientTag
            )
    }

    companion object {
        const val INITIAL_POS0_CHUNK_SIZE = 256L * 1024L
        /** PHONE: pos=0 256KB → 이후 512KB 고정. */
        const val PHONE_CHUNK_SIZE = 512L * 1024L
        /** SERVER / /private-proxy: pos=0 256KB → 이후 1MB. */
        const val SERVER_CHUNK_SIZE = 1024L * 1024L
        /** 403 방어 시 줄이는 청크 크기(v1.46: 512KB 방어 기준값 유지). */
        const val FALLBACK_CHUNK_SIZE = 512L * 1024L
        /** phoneStable 판정 임계값: audio 포함 전체 2MB. */
        const val PHONE_STABLE_BYTES = 2L * 1024L * 1024L
        /** [PROBE_1M] Range: bytes=0-1048575 (정확히 1MB = 1,048,576 바이트). */
        const val PROBE_1M_RANGE_END = 1_048_575L
        const val PROBE_1M_LEN = 1_048_576L
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 12_000
        const val MAX_REDIRECTS = 5
        val CONTENT_RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

        /** 영상당 1회만 [PROBE_1M] 을 수행하기 위한 프로세스 메모리 집합(영속 안 함). */
        private val probe1MDone: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** "다시 시도" 시 해당 영상의 [PROBE_1M] 1회 제한을 다시 엽니다. */
        fun resetProbe1M(videoId: String) {
            val id = videoId.trim()
            if (id.isNotEmpty()) probe1MDone.remove(id)
        }
    }

    private var activeSpec: DataSpec? = null
    private var activeUri: Uri? = null
    private var conn: HttpURLConnection? = null
    private var input: InputStream? = null

    private var currentPos = 0L
    private var requestedLength = C.LENGTH_UNSET.toLong()
    private var remainingRequested = C.LENGTH_UNSET.toLong()
    private var totalLength = C.LENGTH_UNSET.toLong()
    private var chunkRemaining = C.LENGTH_UNSET.toLong()
    private var chunkSize = INITIAL_POS0_CHUNK_SIZE
    private var defaultChunkSize = PHONE_CHUNK_SIZE
    private var opened = false
    private var eof = false
    private var chunkOpenMs = 0L
    private var chunkBytes = 0L
    private var chunksDone = 0

    // v1.43 계측
    private var openLogged = false
    private var cumulativeBytes = 0L
    private var stableNotified = false

    // v1.46 403 복구 상태
    /** 이번 복구 시도에서만 쓰는 URL 재정의(재해석된 새 URL 또는 null). */
    private var perAttemptUrlOverride: String? = null
    /** 재해석으로 성공한 URL — 이후 청크에도 유지합니다(sticky, hooks 로 DataSource 재생성 후에도 공유). */
    private var stickyResolvedUrl: String? = null
    /** v1.47: 재해석으로 URL 이 바뀌면 그 URL 을 해석한 클라이언트도 함께 바꿉니다. */
    private var resolvedClientTag: String? = null

    private fun stickyUrl(): String? = stickyResolvedUrl ?: recoveryHooks?.stickyUrl(track)

    /** v1.47: 현재 URL 에 연결된 InnerTube 클라이언트 태그(초기 선택 → 재해석 회전 반영). */
    private fun currentClientTag(): String =
        resolvedClientTag?.takeIf { it.isNotBlank() }
            ?: recoveryHooks?.stickyClient(track)
            ?: clientTag.trim()
    /** 가장 최근 openChunk 가 실제로 요청한(리다이렉트 포함) 최종 URL. */
    private var lastFinalUrl: String? = null
    /** 가장 최근 openChunk 응답 코드(200/206/416/오류). */
    private var lastResponseCode = 0
    /** pos=0 첫 256KB 청크를 아직 마치지 않았는지(끝나면 defaultChunkSize 로 전환). */
    private var pos0FirstChunk = false

    /** v1.48: PHONE(HD) 과 PHONE_FAST(360p fast-start) 모두 폰 직접 스트림이라 같은 청크·복구 규칙을 씁니다. */
    private val isPhoneSource: Boolean
        get() = source == StreamSource.PHONE || source == StreamSource.PHONE_FAST

    override fun open(dataSpec: DataSpec): Long {
        activeSpec = dataSpec
        activeUri = dataSpec.uri
        currentPos = dataSpec.position.coerceAtLeast(0L)
        requestedLength = dataSpec.length
        remainingRequested = dataSpec.length
        totalLength = C.LENGTH_UNSET.toLong()
        chunkRemaining = C.LENGTH_UNSET.toLong()
        defaultChunkSize = if (isPhoneSource) PHONE_CHUNK_SIZE else SERVER_CHUNK_SIZE
        chunkSize = if (currentPos == 0L) INITIAL_POS0_CHUNK_SIZE else defaultChunkSize
        chunkOpenMs = System.currentTimeMillis()
        chunkBytes = 0L
        chunksDone = 0
        openLogged = false
        cumulativeBytes = 0L
        stableNotified = false
        eof = false
        perAttemptUrlOverride = null
        stickyResolvedUrl = null
        resolvedClientTag = null
        lastFinalUrl = null
        lastResponseCode = 0
        pos0FirstChunk = currentPos == 0L && chunkSize == INITIAL_POS0_CHUNK_SIZE

        transferInitializing(dataSpec)
        // v1.46: 첫 청크(pos=0 256KB) 403 도 내부 복구(백오프 → 축소 → 재해석)로 흡수합니다.
        openWithRecovery(isFirst = true)

        opened = true
        transferStarted(dataSpec)

        return when {
            requestedLength != C.LENGTH_UNSET.toLong() -> {
                if (totalLength != C.LENGTH_UNSET.toLong()) {
                    minOf(requestedLength, (totalLength - currentPos).coerceAtLeast(0L))
                } else {
                    requestedLength
                }
            }
            totalLength != C.LENGTH_UNSET.toLong() -> (totalLength - currentPos).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (eof || remainingRequested == 0L) return C.RESULT_END_OF_INPUT

        while (true) {
            val stream = input
            if (stream == null || chunkRemaining == 0L) {
                if (stream != null && chunksDone < 2) {
                    PlaybackDebugLog.add(
                        "RNG_DONE",
                        "track=$track pos=$currentPos bytes=$chunkBytes ms=${System.currentTimeMillis() - chunkOpenMs}"
                    )
                    chunksDone++
                }
                if (stream != null && pos0FirstChunk) {
                    pos0FirstChunk = false
                    chunkSize = defaultChunkSize
                }
                chunkOpenMs = System.currentTimeMillis()
                chunkBytes = 0L
                closeChunk()
                if (totalLength != C.LENGTH_UNSET.toLong() && currentPos >= totalLength) {
                    eof = true
                    return C.RESULT_END_OF_INPUT
                }
                // v1.46: 다음 청크 403 도 내부 복구(백오프 → 축소 → 재해석)로 흡수합니다.
                val openedNext = openWithRecovery(isFirst = false)
                if (!openedNext) {
                    eof = true
                    return C.RESULT_END_OF_INPUT
                }
                continue
            }

            var toRead = length.toLong()
            if (chunkRemaining != C.LENGTH_UNSET.toLong()) {
                toRead = minOf(toRead, chunkRemaining)
            }
            if (remainingRequested != C.LENGTH_UNSET.toLong()) {
                toRead = minOf(toRead, remainingRequested)
            }
            if (toRead <= 0L) {
                eof = true
                return C.RESULT_END_OF_INPUT
            }

            val bytesRead = stream.read(buffer, offset, toRead.toInt())
            if (bytesRead > 0) {
                chunkBytes += bytesRead
                cumulativeBytes += bytesRead
                onBytesRead(bytesRead)
            }
            if (bytesRead == -1) {
                closeChunk()
                if (chunkRemaining == C.LENGTH_UNSET.toLong()) {
                    eof = true
                    return C.RESULT_END_OF_INPUT
                }
                continue
            }

            currentPos += bytesRead
            if (chunkRemaining != C.LENGTH_UNSET.toLong()) chunkRemaining -= bytesRead
            if (remainingRequested != C.LENGTH_UNSET.toLong()) remainingRequested -= bytesRead
            bytesTransferred(bytesRead)
            return bytesRead
        }
    }

    override fun getUri(): Uri? = activeUri

    override fun close() {
        closeChunk()
        activeUri = null
        activeSpec = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /**
     * v1.46: 읽은 바이트를 activity 공유 모니터([PhoneStabilityMonitor])에 전달합니다.
     * 모니터가 없으면 v1.45 호환( video 트랙 누적 2MB )으로 기존 콜백을 호출합니다.
     */
    private fun onBytesRead(bytesRead: Int) {
        if (source != StreamSource.PHONE) return
        val mon = stabilityMonitor
        if (mon != null) {
            mon.onBytes(track, bytesRead.toLong())
            return
        }
        if (stableNotified) return
        if (track != "video") return
        if (cumulativeBytes < PHONE_STABLE_BYTES) return
        stableNotified = true
        PlaybackDebugLog.add(
            "PHONE_STABLE",
            "track=$track bytes=$cumulativeBytes chunk=${chunkSize} id=${videoId.take(11)}"
        )
        try {
            onPhoneStable?.invoke()
        } catch (_: Exception) {
        }
    }

    /** 호스트 DNS 응답의 주소 계열 구성만 분류합니다: v6 / v4 / v6/dual / v4/dual / err. 원본 IP 는 돌려주지 않습니다. */
    private fun measureDns(host: String): Pair<String, Long> {
        val t0 = System.nanoTime()
        return try {
            val addrs: Array<InetAddress> = InetAddress.getAllByName(host)
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            val hasV6 = addrs.any { it is Inet6Address }
            val hasV4 = addrs.any { it is Inet4Address }
            val firstIsV6 = addrs.firstOrNull() is Inet6Address
            PlaybackRouteRules.dnsFamilyTag(firstIsV6, hasV6, hasV4) to ms
        } catch (_: Exception) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            "err" to ms
        }
    }

    /**
     * 한 번의 HTTP 청크 요청을 엽니다(200/206 성공 시 true, 416 비첫 청크는 false).
     * 403 을 포함한 비정상 응답 코드는 [HttpDataSource.InvalidResponseCodeException] 을 던집니다.
     */
    private fun openChunk(isFirst: Boolean): Boolean {
        val spec = activeSpec ?: throw IOException("NO_DATASPEC")
        if (totalLength != C.LENGTH_UNSET.toLong() && currentPos >= totalLength) return false

        var want = chunkSize
        if (remainingRequested != C.LENGTH_UNSET.toLong()) {
            want = minOf(want, remainingRequested)
        }
        if (totalLength != C.LENGTH_UNSET.toLong()) {
            want = minOf(want, (totalLength - currentPos).coerceAtLeast(1L))
        }
        val endPos = currentPos + want - 1L

        var targetUrl = perAttemptUrlOverride ?: stickyUrl() ?: spec.uri.toString()
        var redirects = 0
        var dnsTag = "none"
        var dnsMs = 0L
        val reqStartNs = System.nanoTime()
        if (isFirst && !openLogged) {
            val host = try {
                URL(targetUrl).host.orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (host.isNotEmpty()) {
                val (tag, ms) = measureDns(host)
                dnsTag = tag
                dnsMs = ms
            }
        }

        while (redirects <= MAX_REDIRECTS) {
            val pu = URL(targetUrl)
            lastFinalUrl = targetUrl
            val c = (PhoneInnerTubeResolver.connectionOpener?.invoke(pu) ?: (pu.openConnection() as HttpURLConnection)).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Range", "bytes=$currentPos-$endPos")
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                for ((k, v) in defaultHeaders) {
                    if (k.equals("User-Agent", true) || k.equals("Range", true) || k.equals("Accept-Encoding", true)) continue
                    if (v.isNotBlank()) setRequestProperty(k, v)
                }
                for ((k, v) in spec.httpRequestHeaders) {
                    if (k.equals("Range", true) || k.equals("Accept-Encoding", true)) continue
                    if (v.isNotBlank()) setRequestProperty(k, v)
                }
            }

            val code = c.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("EMPTY_REDIRECT")
                targetUrl = URL(URL(targetUrl), loc).toString()
                redirects++
                continue
            }

            // v1.43: 첫 청크의 최종 응답에서 DNS 계열·DNS 시간·TTFB·리다이렉트·호스트 토큰을 한 줄로 기록합니다.
            if (isFirst && !openLogged) {
                openLogged = true
                val ttfbMs = ((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L)
                PlaybackDebugLog.add(
                    "RNG_OPEN",
                    "track=$track pos=$currentPos len=$want dns=$dnsTag dnsMs=$dnsMs ttfbMs=$ttfbMs " +
                        "redir=$redirects code=$code host=${PlaybackDebugLog.hostTagOf(targetUrl)} " +
                        "c=${PhoneInnerTubeResolver.clientTagOf(currentClientTag())}"
                )
            }
            val reqInfo = "track=$track len=$want dns=$dnsTag dnsMs=$dnsMs ttfbMs=${((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L)} redir=$redirects"

            lastResponseCode = code
            if (code == 416) {
                val hdrs = safeHeaders(c)
                val msg = c.responseMessage
                c.disconnect()
                if (!isFirst) return false
                throw HttpDataSource.InvalidResponseCodeException(code, msg, null, hdrs, spec, ByteArray(0))
            }

            if (code == 206) {
                val cr = c.getHeaderField("Content-Range").orEmpty()
                val m = CONTENT_RANGE_REGEX.find(cr)
                if (m != null) {
                    val tot = m.groupValues[3]
                    if (tot != "*") tot.toLongOrNull()?.let { totalLength = it }
                }
                val cl = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                chunkRemaining = if (cl >= 0L) cl else (endPos - currentPos + 1L)
                conn = c
                input = c.inputStream
                if (isFirst) {
                    PlaybackDebugLog.add(
                        "RNG",
                        "206 $reqInfo pos=$currentPos-$endPos/$totalLength ct=${c.contentType.orEmpty().take(16)} host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
                    )
                    maybeProbe1M(targetUrl, spec)
                }
                return true
            }

            if (code == 200) {
                val cl = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                if (cl >= 0L) totalLength = cl
                val ins = c.inputStream
                if (currentPos > 0L) skipFully(ins, currentPos)
                chunkRemaining = if (cl >= 0L) (cl - currentPos).coerceAtLeast(0L) else C.LENGTH_UNSET.toLong()
                conn = c
                input = ins
                if (isFirst) {
                    PlaybackDebugLog.add(
                        "RNG",
                        "200 $reqInfo pos=$currentPos cl=$cl ct=${c.contentType.orEmpty().take(16)} host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
                    )
                }
                return true
            }

            val ct = c.contentType.orEmpty().take(16)
            val hdrs = safeHeaders(c)
            val msg = c.responseMessage
            c.disconnect()
            PlaybackDebugLog.add(
                "RNG",
                "HTTP_$code track=$track itag=${RangeRetryRules.itagOf(targetUrl)} len=$want " +
                    "pos=$currentPos-$endPos ct=$ct host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
            )
            throw HttpDataSource.InvalidResponseCodeException(code, msg, null, hdrs, spec, ByteArray(0))
        }
        throw IOException("TOO_MANY_REDIRECTS")
    }

    /**
     * v1.46: openChunk 을 감싸 403 을 내부 복구로 흡수합니다.
     * - PHONE: 1단계 백오프 재시도 → 2단계 512/256/128KB 축소 → 3단계 URL 재해석(호출당 1회) → 그래도 실패면 마지막 예외.
     * - SERVER/프록시의 첫 청크 403 은 기존처럼 즉시 예외(proxyFailed 처리 유지). 다음 청크 403 은 축소 사다리만 수행.
     */
    private fun openWithRecovery(isFirst: Boolean): Boolean {
        return try {
            openChunk(isFirst)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 403) throw e
            if (!isPhoneSource && isFirst) throw e
            recoverOn403(isFirst, e)
        }
    }

    /**
     * 403 복구 파이프라인 실행. 성공하면 true(청크가 열림), 실패하면 마지막 예외를 ExoPlayer 로 던집니다.
     */
    private fun recoverOn403(
        isFirst: Boolean,
        firstError: HttpDataSource.InvalidResponseCodeException
    ): Boolean {
        val primaryUrl = activeSpec?.uri?.toString().orEmpty()
        val attemptedUrl = perAttemptUrlOverride ?: stickyUrl() ?: primaryUrl
        val failedUrl = lastFinalUrl ?: attemptedUrl
        val itag = RangeRetryRules.itagOf(failedUrl)
        val hooks = recoveryHooks
        val budget = hooks?.budget
        // 403 관찰 즉시 phoneStable 해제(활동 콜백). 복구로 이어져도 이번 재생은 stable 아님.
        hooks?.on403?.invoke(track, itag, currentPos, "first")

        var lastError: Exception = firstError
        val canResolve = hooks != null && (budget == null || budget.canResolve())

        val outcome = RangeRetryRules.run(
            videoId = videoId,
            track = track,
            pos = currentPos,
            currentChunkSize = chunkSize,
            currentUrl = failedUrl,
            canResolve = canResolve,
            clockMs = { System.nanoTime() / 1_000_000L },
            attempt = { step, urlOverride ->
                // 재해석 단계(resolve)만 새 URL 을 강제 지정하고, 나머지 단계는 현재(sticky) URL 을 씁니다.
                perAttemptUrlOverride = urlOverride
                chunkSize = step.chunkSize
                tryOpenForAttempt(isFirst, step.label) { err ->
                    lastError = err
                }
            },
            resolve = { req ->
                val b = budget
                if (b != null && !b.consumeResolve()) {
                    RangeRetryRules.ResolveResult(false, ms = 0L, status = "BUDGET")
                } else {
                    try {
                        hooks?.resolveUrl?.invoke(req) ?: RangeRetryRules.ResolveResult(false, status = "NO_HOOK")
                    } catch (_: Exception) {
                        RangeRetryRules.ResolveResult(false, ms = 0L, status = "ERR")
                    }
                }
            },
            totalResolv = { budget?.resolveCount() ?: 0 },
            clientTag = clientTagForRecover()
        )
        perAttemptUrlOverride = null
        if (outcome.ok) {
            chunkSize = outcome.winningChunkSize
            if (!outcome.winningUrl.isNullOrBlank()) {
                stickyResolvedUrl = outcome.winningUrl
                recoveryHooks?.putStickyUrl(track, outcome.winningUrl)
            }
            val resolvedClient = outcome.resolve?.client.orEmpty()
            if (resolvedClient.isNotBlank()) {
                resolvedClientTag = resolvedClient
                recoveryHooks?.putStickyClient(track, resolvedClient)
            }
            return true
        }
        throw lastError
    }

    /** v1.47: [PHONE_RECOVER] c= 에 넣을 현재(회전 반영) 클라이언트 태그. */
    private fun clientTagForRecover(): String = currentClientTag().ifBlank { "none" }

    /** 한 번의 복구 시도에서 실제로 openChunk 를 열어 결과를 [RangeRetryRules.AttemptResult] 로 돌려줍니다. */
    private fun tryOpenForAttempt(
        isFirst: Boolean,
        stage: String,
        onError: (Exception) -> Unit
    ): RangeRetryRules.AttemptResult {
        val targetUrl = perAttemptUrlOverride ?: stickyUrl() ?: activeSpec?.uri?.toString().orEmpty()
        return try {
            val opened = openChunk(isFirst)
            val code = if (opened) lastResponseCode else 416
            RangeRetryRules.AttemptResult(
                ok = opened,
                code = code,
                hostTag = PlaybackDebugLog.hostTagOf(lastFinalUrl ?: targetUrl)
            )
        } catch (err: HttpDataSource.InvalidResponseCodeException) {
            onError(err)
            if (err.responseCode == 403) {
                val itag = RangeRetryRules.itagOf(lastFinalUrl ?: targetUrl)
                recoveryHooks?.on403?.invoke(track, itag, currentPos, stage)
            }
            RangeRetryRules.AttemptResult(false, err.responseCode, PlaybackDebugLog.hostTagOf(lastFinalUrl ?: targetUrl))
        } catch (err: IOException) {
            onError(err)
            // v1.47: code=-2(HTTP 코드 아닌 예외)에도 예외 클래스명만 짧게 남깁니다(메시지·URL·IP 금지).
            RangeRetryRules.AttemptResult(
                false, -2, PlaybackDebugLog.hostTagOf(lastFinalUrl ?: targetUrl), RangeRetryRules.errorTagOf(err)
            )
        } catch (err: Exception) {
            onError(err)
            RangeRetryRules.AttemptResult(
                false, -2, PlaybackDebugLog.hostTagOf(lastFinalUrl ?: targetUrl), RangeRetryRules.errorTagOf(err)
            )
        }
    }

    /**
     * 첫 206 직후 백그라운드에서 영상당 1회만 `Range: bytes=0-1048575`(정확히 1MB) 응답 코드를 확인하고
     * 본문은 읽지 않고 즉시 disconnect 합니다([PROBE_1M]).
     * v1.45: 기본 OFF — RangeRetryRules.PROBE_1M_ENABLED=false 이면 네트워크·스레드 없이 영상당 1줄만 남깁니다.
     */
    internal fun maybeProbe1M(url: String, spec: DataSpec? = null) {
        val id = videoId.trim()
        val enabled = RangeRetryRules.PROBE_1M_ENABLED
        if (!enabled) {
            if (track == "video" && !url.contains("/private-proxy?") && id.isNotEmpty() && probe1MDone.add(id)) {
                PlaybackDebugLog.add("PROBE_1M", "skipped=disabled_v146")
            }
            return
        }
        if (!RangeRetryRules.shouldRunProbe1M(enabled, track, url, id)) return
        if (!probe1MDone.add(id)) return
        val headersSnapshot = HashMap(defaultHeaders)
        val specHeaders = HashMap(spec?.httpRequestHeaders ?: emptyMap())
        val ua = userAgent
        Thread({
            var conn: HttpURLConnection? = null
            val t0 = System.nanoTime()
            try {
                var target = url
                var redirects = 0
                var code = -1
                while (redirects <= MAX_REDIRECTS) {
                    val pu = URL(target)
                    val c = (PhoneInnerTubeResolver.connectionOpener?.invoke(pu) ?: (pu.openConnection() as HttpURLConnection)).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("Range", "bytes=0-$PROBE_1M_RANGE_END")
                        if (ua.isNotBlank()) setRequestProperty("User-Agent", ua)
                        for ((k, v) in headersSnapshot) {
                            if (k.equals("User-Agent", true) || k.equals("Range", true) || k.equals("Accept-Encoding", true)) continue
                            if (v.isNotBlank()) setRequestProperty(k, v)
                        }
                        for ((k, v) in specHeaders) {
                            if (k.equals("Range", true) || k.equals("Accept-Encoding", true)) continue
                            if (v.isNotBlank()) setRequestProperty(k, v)
                        }
                    }
                    conn = c
                    code = c.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        conn = null
                        if (loc.isNullOrBlank()) break
                        target = URL(URL(target), loc).toString()
                        redirects++
                        continue
                    }
                    val ct = c.contentType.orEmpty().take(16)
                    val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                    // 응답 코드·헤더만 확인하고 본문은 읽지 않고 즉시 끊습니다.
                    c.disconnect()
                    conn = null
                    PlaybackDebugLog.add(
                        "PROBE_1M",
                        "code=$code len=$PROBE_1M_LEN range=0-$PROBE_1M_RANGE_END ct=$ct redir=$redirects ms=$ms host=${PlaybackDebugLog.hostTagOf(target)}"
                    )
                    return@Thread
                }
                val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                PlaybackDebugLog.add("PROBE_1M", "code=$code len=$PROBE_1M_LEN redir=$redirects ms=$ms host=bad")
            } catch (e: Exception) {
                PlaybackDebugLog.add(
                    "PROBE_1M",
                    "code=ERR_${e.javaClass.simpleName.take(12)} len=$PROBE_1M_LEN"
                )
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }, "probe-1m").start()
    }

    private fun safeHeaders(c: HttpURLConnection): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        val raw = try { c.headerFields } catch (_: Exception) { null } ?: return out
        for ((k, v) in raw) {
            if (k != null && v != null) out[k] = v
        }
        return out
    }

    private fun skipFully(ins: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val buf = ByteArray(8 * 1024)
        while (remaining > 0L) {
            val n = ins.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (n == -1) break
            remaining -= n
        }
    }

    private fun closeChunk() {
        try { input?.close() } catch (_: Exception) {}
        input = null
        try { conn?.disconnect() } catch (_: Exception) {}
        conn = null
        chunkRemaining = C.LENGTH_UNSET.toLong()
    }
}
