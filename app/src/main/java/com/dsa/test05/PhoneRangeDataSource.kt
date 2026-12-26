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
 * v1.43 재생경로·계측 업그레이드:
 * - PHONE: pos=0 256KB → 이후 512KB 고정(2MB 승격 제거). SERVER/프록시: pos=0 256KB → 이후 1MB.
 * - openChunk(isFirst=false) 에서도 403 이면 512KB 로 줄여 재시도합니다.
 * - [RNG_OPEN] / [RNG] 에 track, pos, len, dns(v6/v4/v6/dual/v4/dual/err), dnsMs, ttfbMs, redir, host 를 기록합니다.
 *   (원본 IP·전체 URL 은 절대 기록하지 않습니다.)
 * - 첫 206 직후 백그라운드에서 영상당 1회 `Range: bytes=0-1048575`(정확히 1MB) 응답 코드만 확인 후 즉시 disconnect ([PROBE_1M]).
 * - 누적 바이트 콜백: video 트랙 기준 2MB 돌파 시 [PHONE_STABLE] 기록 + phoneStable 영속화 콜백.
 */
class PhoneRangeDataSource(
    private val userAgent: String,
    private val defaultHeaders: Map<String, String>,
    private val source: StreamSource = StreamSource.PHONE,
    private val track: String = "video",
    private val videoId: String = "",
    private val onPhoneStable: (() -> Unit)? = null
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val userAgent: String,
        private val defaultHeaders: Map<String, String>,
        private val source: StreamSource = StreamSource.PHONE,
        private val track: String = "video",
        private val videoId: String = "",
        private val onPhoneStable: (() -> Unit)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PhoneRangeDataSource(userAgent, HashMap(defaultHeaders), source, track, videoId, onPhoneStable)
    }

    companion object {
        const val INITIAL_POS0_CHUNK_SIZE = 256L * 1024L
        /** PHONE: pos=0 256KB → 이후 512KB 고정. */
        const val PHONE_CHUNK_SIZE = 512L * 1024L
        /** SERVER / /private-proxy: pos=0 256KB → 이후 1MB. */
        const val SERVER_CHUNK_SIZE = 1024L * 1024L
        /** 403 방어 시 줄이는 청크 크기. */
        const val FALLBACK_CHUNK_SIZE = 512L * 1024L
        /** phoneStable 판정: video 트랙 누적 2MB. */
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

    override fun open(dataSpec: DataSpec): Long {
        activeSpec = dataSpec
        activeUri = dataSpec.uri
        currentPos = dataSpec.position.coerceAtLeast(0L)
        requestedLength = dataSpec.length
        remainingRequested = dataSpec.length
        totalLength = C.LENGTH_UNSET.toLong()
        chunkRemaining = C.LENGTH_UNSET.toLong()
        defaultChunkSize = if (source == StreamSource.PHONE) PHONE_CHUNK_SIZE else SERVER_CHUNK_SIZE
        chunkSize = if (currentPos == 0L) INITIAL_POS0_CHUNK_SIZE else defaultChunkSize
        chunkOpenMs = System.currentTimeMillis()
        chunkBytes = 0L
        chunksDone = 0
        openLogged = false
        cumulativeBytes = 0L
        stableNotified = false
        eof = false

        transferInitializing(dataSpec)
        try {
            openChunk(isFirst = true)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 403 && chunkSize > FALLBACK_CHUNK_SIZE) {
                PlaybackDebugLog.add("RNG", "retry_512k track=$track pos=$currentPos first=1")
                chunkSize = FALLBACK_CHUNK_SIZE
                openChunk(isFirst = true)
            } else {
                throw e
            }
        }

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
                if (stream != null && chunkSize == INITIAL_POS0_CHUNK_SIZE) {
                    chunkSize = defaultChunkSize
                }
                chunkOpenMs = System.currentTimeMillis()
                chunkBytes = 0L
                closeChunk()
                if (totalLength != C.LENGTH_UNSET.toLong() && currentPos >= totalLength) {
                    eof = true
                    return C.RESULT_END_OF_INPUT
                }
                // v1.43: 다음 청크(isFirst=false) 에서도 403 이면 512KB 로 줄여 재시도합니다.
                val openedNext = try {
                    openChunk(isFirst = false)
                } catch (e: HttpDataSource.InvalidResponseCodeException) {
                    if (e.responseCode == 403 && chunkSize > FALLBACK_CHUNK_SIZE) {
                        PlaybackDebugLog.add("RNG", "retry_512k track=$track pos=$currentPos next=1")
                        chunkSize = FALLBACK_CHUNK_SIZE
                        openChunk(isFirst = false)
                    } else {
                        throw e
                    }
                }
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
                maybeNotifyPhoneStable()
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
     * video 트랙 누적 2MB 돌파 시 1회만 [PHONE_STABLE] 을 기록하고 phoneStable 영속화 콜백을 호출합니다.
     */
    private fun maybeNotifyPhoneStable() {
        if (stableNotified) return
        if (source != StreamSource.PHONE) return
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

        var targetUrl = spec.uri.toString()
        var redirects = 0
        var dnsTag = "none"
        var dnsMs = 0L
        val reqStartNs = System.nanoTime()
        if (isFirst) {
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
                        "redir=$redirects code=$code host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
                )
            }
            val reqInfo = "track=$track len=$want dns=$dnsTag dnsMs=$dnsMs ttfbMs=${((System.nanoTime() - reqStartNs) / 1_000_000L).coerceAtLeast(0L)} redir=$redirects"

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
                "HTTP_$code $reqInfo pos=$currentPos-$endPos ct=$ct host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
            )
            throw HttpDataSource.InvalidResponseCodeException(code, msg, null, hdrs, spec, ByteArray(0))
        }
        throw IOException("TOO_MANY_REDIRECTS")
    }

    /**
     * 첫 206 직후 백그라운드에서 영상당 1회만 `Range: bytes=0-1048575`(정확히 1MB) 응답 코드를 확인하고
     * 본문은 읽지 않고 즉시 disconnect 합니다([PROBE_1M]).
     */
    private fun maybeProbe1M(url: String, spec: DataSpec) {
        if (track != "video") return
        // 프록시(우리 서버) 경로는 1GB 서버 보호를 위해 프로브하지 않습니다(googlevideo 직접 URL 만).
        if (url.contains("/private-proxy?")) return
        val id = videoId.trim()
        if (id.isEmpty()) return
        if (!probe1MDone.add(id)) return
        val headersSnapshot = HashMap(defaultHeaders)
        val specHeaders = HashMap(spec.httpRequestHeaders)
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
