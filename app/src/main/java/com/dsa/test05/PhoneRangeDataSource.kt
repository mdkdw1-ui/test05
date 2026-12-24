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
import java.net.URL

/**
 * YouTube `*.c.youtube.com` / `googlevideo.com` 은 DefaultHttpDataSource 가 보내는
 * 무-Range 요청 / `Accept-Encoding: identity` 조합에서 403 을 돌려줄 수 있습니다.
 * PROBE 에서 206 이 검증된 HttpURLConnection + bounded `Range: bytes=start-end` 로 청크 재생합니다.
 */
class PhoneRangeDataSource(
    private val userAgent: String,
    private val defaultHeaders: Map<String, String>
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val userAgent: String,
        private val defaultHeaders: Map<String, String>
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PhoneRangeDataSource(userAgent, HashMap(defaultHeaders))
    }

    private companion object {
        const val DEFAULT_CHUNK_SIZE = 2L * 1024L * 1024L
        const val INITIAL_POS0_CHUNK_SIZE = 256L * 1024L
        const val FALLBACK_CHUNK_SIZE = 512L * 1024L
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 12_000
        const val MAX_REDIRECTS = 5
        val CONTENT_RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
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
    private var chunkSize = DEFAULT_CHUNK_SIZE
    private var opened = false
    private var eof = false
    private var chunkOpenMs = 0L
    private var chunkBytes = 0L
    private var chunksDone = 0

    override fun open(dataSpec: DataSpec): Long {
        activeSpec = dataSpec
        activeUri = dataSpec.uri
        currentPos = dataSpec.position.coerceAtLeast(0L)
        requestedLength = dataSpec.length
        remainingRequested = dataSpec.length
        totalLength = C.LENGTH_UNSET.toLong()
        chunkRemaining = C.LENGTH_UNSET.toLong()
        chunkSize = if (currentPos == 0L) INITIAL_POS0_CHUNK_SIZE else DEFAULT_CHUNK_SIZE
        chunkOpenMs = System.currentTimeMillis()
        chunkBytes = 0L
        chunksDone = 0
        eof = false

        transferInitializing(dataSpec)
        try {
            openChunk(isFirst = true)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 403 && chunkSize == DEFAULT_CHUNK_SIZE) {
                PlaybackDebugLog.add("RNG", "retry_512k pos=$currentPos")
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
                    PlaybackDebugLog.add("RNG_DONE", "pos=$currentPos bytes=$chunkBytes ms=${System.currentTimeMillis() - chunkOpenMs}")
                    chunksDone++
                }
                if (stream != null && chunkSize == INITIAL_POS0_CHUNK_SIZE) {
                    chunkSize = DEFAULT_CHUNK_SIZE
                }
                chunkOpenMs = System.currentTimeMillis()
                chunkBytes = 0L
                closeChunk()
                if (totalLength != C.LENGTH_UNSET.toLong() && currentPos >= totalLength) {
                    eof = true
                    return C.RESULT_END_OF_INPUT
                }
                if (!openChunk(isFirst = false)) {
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
            if (bytesRead > 0) chunkBytes += bytesRead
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
                        "206 pos=$currentPos-$endPos/$totalLength ct=${c.contentType.orEmpty().take(16)} host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
                    )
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
                        "200 pos=$currentPos len=$cl ct=${c.contentType.orEmpty().take(16)} host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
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
                "HTTP_$code pos=$currentPos-$endPos ct=$ct host=${PlaybackDebugLog.hostTagOf(targetUrl)}"
            )
            throw HttpDataSource.InvalidResponseCodeException(code, msg, null, hdrs, spec, ByteArray(0))
        }
        throw IOException("TOO_MANY_REDIRECTS")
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
