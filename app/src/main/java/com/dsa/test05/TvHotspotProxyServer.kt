package com.dsa.test05

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object TvHotspotProxyServer {
    data class CatalogItem(val videoId: String, val title: String)
    private data class CachedStream(
        val videoId: String,
        val title: String,
        val selection: StreamSelection,
        /** TV 단일 MP4 우선 모드용 progressive 후보(없으면 null → Merged 분리 재생 폴백). */
        val progressive: StreamSelection.Progressive? = null,
        val cachedAtMs: Long
    )

    private const val TTL_MS = 20L * 60L * 1000L
    private const val CHUNK = 2L * 1024L * 1024L
    private const val BUF = 64 * 1024
    private const val FALLBACK_IP = "192.168.43.1"
    private const val MAX_POST_BODY = 16 * 1024
    private val CR_RE = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    private val REQ_RANGE_RE = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE)
    private val IPV4_RE = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    private val running = AtomicBoolean(false)
    private val active = AtomicInteger(0)
    private val bytesServed = AtomicLong(0L)
    private val permits = Semaphore(12)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val upstreams = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val cache = ConcurrentHashMap<String, CachedStream>()
    private val locks = ConcurrentHashMap<String, Any>()

    @Volatile private var pool: ExecutorService? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var port = TvHotspotConfig.DEFAULT_PORT
    @Volatile private var curId = ""
    @Volatile private var curTitle = ""
    @Volatile private var lastErr = ""
    @Volatile private var catalog: List<CatalogItem> = emptyList()
    @Volatile private var cookieProvider: (() -> String)? = null

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        EjsWebViewCipherDecipher.init(c)
        PhoneNetworkProvider.init(c)
        PhoneInnerTubeResolver.connectionOpener = { u -> PhoneNetworkProvider.openHttpConnection(u) }
    }
    fun setCookieProvider(p: () -> String) { cookieProvider = p }
    fun setCatalog(items: List<TravelVideo>) { catalog = items.map { CatalogItem(it.videoId, it.title) } }
    fun setCurrentStream(id: String, title: String, sel: StreamSelection) {
        if (!YouTubeParser.isValidVideoId(id) || sel is StreamSelection.WebFallback) return
        curId = id; curTitle = title.ifBlank { id }
        cache[id] = CachedStream(id, curTitle, sel, sel as? StreamSelection.Progressive, System.currentTimeMillis())
    }
    fun isRunning() = running.get()
    fun currentPort() = port
    fun activeCount() = active.get()
    fun servedMegabytes() = bytesServed.get().toDouble() / (1024.0 * 1024.0)
    fun lastErrorMessage() = lastErr
    fun currentVideoTitle() = curTitle.ifBlank { curId }

    /** TV에서 실제로 연결된 LAN IPv4 (핫스팟 swlan/ap 우선, 없으면 사설 IP). DLNA LOCATION 에 씁니다. */
    fun primaryLanIp(): String? {
        val first = detectLanUrls().firstOrNull().orEmpty()
        val host = first.removePrefix("http://").substringBefore(':').substringBefore('/')
        return host.takeIf { IPV4_RE.matches(it) }
    }

    @Synchronized fun start(preferredPort: Int = TvHotspotConfig.DEFAULT_PORT): Boolean {
        if (running.get()) return true
        lastErr = ""
        val base = if (preferredPort in 1024..65535 && preferredPort !in TvHotspotConfig.RESERVED_PORTS) preferredPort else TvHotspotConfig.DEFAULT_PORT
        var bound: ServerSocket? = null
        for (p in (base..(base + 5)).filter { it !in TvHotspotConfig.RESERVED_PORTS }) {
            try {
                val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), p), 32) }
                bound = ss; port = p; break
            } catch (_: Exception) {}
        }
        if (bound == null) { lastErr = "포트 바인딩 실패"; return false }
        val ex = Executors.newCachedThreadPool { r -> Thread(r, "tv-proxy").apply { isDaemon = true } }
        pool = ex; serverSocket = bound; running.set(true)
        Thread({
            while (running.get() && !bound.isClosed) {
                val s = try { bound.accept() } catch (_: Exception) { break }
                if (!isLan(s.inetAddress) || !permits.tryAcquire()) { try { s.close() } catch (_: Exception) {}; continue }
                clients.add(s)
                try {
                    ex.execute {
                        active.incrementAndGet()
                        try { handle(s) } catch (_: Exception) {}
                        finally { active.decrementAndGet(); clients.remove(s); permits.release(); try { s.close() } catch (_: Exception) {} }
                    }
                } catch (_: Exception) { clients.remove(s); permits.release(); try { s.close() } catch (_: Exception) {} }
            }
        }, "tv-accept").apply { isDaemon = true; start() }
        PlaybackDebugLog.add("TV", "started 0.0.0.0:$port")
        return true
    }

    @Synchronized fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}; serverSocket = null
        for (u in upstreams) try { u.disconnect() } catch (_: Exception) {}; upstreams.clear()
        for (s in clients) try { s.close() } catch (_: Exception) {}; clients.clear()
        try { pool?.shutdownNow() } catch (_: Exception) {}; pool = null
        TvDlnaServer.stop()
        PlaybackDebugLog.add("TV", "stopped")
    }

    fun detectLanUrls(): List<String> {
        val out = ArrayList<Pair<Int, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val n = nif.name.orEmpty().lowercase(Locale.ROOT)
                if (n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("rmnet") || n.startsWith("ccmni")) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a !is Inet4Address || a.isLoopbackAddress || !a.isSiteLocalAddress) continue
                    val ip = a.hostAddress ?: continue
                    val sc = when {
                        n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("softap") -> 0
                        ip == FALLBACK_IP || ip == "192.168.42.129" -> 1
                        n.startsWith("wlan") -> 2
                        n.startsWith("rndis") || n.startsWith("usb") -> 3
                        else -> 4
                    }
                    out.add(sc to "http://$ip:$port/")
                }
            }
        } catch (_: Exception) {}
        return out.sortedBy { it.first }.map { it.second }.distinct().ifEmpty { listOf("http://$FALLBACK_IP:$port/") }
    }

    private fun isLan(a: InetAddress?): Boolean {
        a ?: return false
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        val b = a.address
        return b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xFF) in 64..127
    }

    /** 클라이언트가 실제로 접속한 로컬 IP 기준의 `http://IP:port` (M3U·DLNA URL 용). */
    private fun baseUrlFor(sock: Socket, hdr: Map<String, String>): String {
        val local = sock.localAddress?.hostAddress?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
        val hostFromHeader = hdr["host"].orEmpty().substringBefore(':').trim().takeIf { IPV4_RE.matches(it) }
        val host = local ?: hostFromHeader ?: primaryLanIp() ?: FALLBACK_IP
        return "http://$host:$port"
    }

    private fun mediaItems(): List<TvMediaItem> = catalog.map { TvMediaItem(it.videoId, it.title) }

    /** TV 단일 MP4 우선 모드: 설정 ON 이고 progressive 후보가 있으면 그것을, 없으면 원래 선택(Merged 분리)을 씁니다. */
    private fun effectiveSelection(e: CachedStream): StreamSelection {
        val prefer = PhoneNetworkProvider.currentConfig().preferProgressiveForTv
        return if (prefer && e.progressive != null) e.progressive else e.selection
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 20_000; sock.tcpNoDelay = true
        val ins = sock.getInputStream()
        val out = BufferedOutputStream(sock.getOutputStream(), BUF)
        val hb = readHdr(ins) ?: return
        val lines = hb.toString(Charsets.ISO_8859_1).split("\r\n")
        val p = lines.firstOrNull()?.trim().orEmpty().split(' ')
        if (p.size < 2) return
        val m = p[0].uppercase(Locale.ROOT)
        val path = p[1].substringBefore('?')
        // POST 는 DLNA 제어 경로(/dlna/control/*)에서만 허용, 나머지는 405 유지.
        if (!TvMediaRules.isMethodAllowed(m, path)) {
            send(out, 405, "Method Not Allowed", "text/plain", "Method Not Allowed", m == "HEAD"); return
        }
        val q = if (p[1].contains('?')) parseQ(p[1].substringAfter('?')) else emptyMap()
        val hdr = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val c = lines[i].indexOf(':'); if (c > 0) hdr[lines[i].substring(0, c).trim().lowercase(Locale.ROOT)] = lines[i].substring(c + 1).trim()
        }
        val head = m == "HEAD"
        val baseUrl = baseUrlFor(sock, hdr)
        if (m == "POST") {
            val body = readBody(ins, hdr["content-length"]?.toIntOrNull() ?: 0)
            val soapAction = hdr["soapaction"]
            when (path) {
                TvMediaRules.PATH_CDS_CONTROL -> send(
                    out, 200, "OK", TvMediaRules.XML_CONTENT_TYPE,
                    TvMediaRules.soapBrowseResponse(soapAction, body, baseUrl, curId, curTitle, mediaItems()), false
                )
                TvMediaRules.PATH_CM_CONTROL -> send(
                    out, 200, "OK", TvMediaRules.XML_CONTENT_TYPE,
                    TvMediaRules.soapConnectionManagerResponse(soapAction, body), false
                )
                else -> send(out, 404, "Not Found", "text/plain", "Not Found", false)
            }
            return
        }
        when (path) {
            "/" -> send(out, 200, "OK", "text/html; charset=utf-8", homeHtml(), head)
            "/watch" -> {
                val id = q["id"].orEmpty().ifBlank { curId }
                val e = if (YouTubeParser.isValidVideoId(id)) resolve(id, false) else null
                if (e == null) send(out, 502, "Bad Gateway", "text/plain; charset=utf-8", "스트림 준비 실패", head)
                else send(out, 200, "OK", "text/html; charset=utf-8", watchHtml(e), head)
            }
            "/media" -> {
                val id = q["id"].orEmpty().ifBlank { curId }
                val tr = q["track"].orEmpty().lowercase(Locale.ROOT).ifBlank { "video" }
                if (!YouTubeParser.isValidVideoId(id)) { send(out, 400, "Bad Request", "text/plain", "Bad ID", head); return }
                var e = resolve(id, false) ?: run { send(out, 502, "Bad Gateway", "text/plain", "Resolve failed", head); return }
                if (!stream(out, head, e, tr, hdr["range"], true) && running.get()) {
                    cache.remove(id); e = resolve(id, true) ?: run { send(out, 502, "Bad Gateway", "text/plain", "Refresh failed", head); return }
                    stream(out, head, e, tr, hdr["range"], false)
                }
            }
            "/playlist.m3u" -> send(
                out, 200, "OK", TvMediaRules.M3U_CONTENT_TYPE,
                TvMediaRules.buildM3u(baseUrl, curId, curTitle, mediaItems()), head
            )
            TvMediaRules.PATH_DEVICE_XML -> send(out, 200, "OK", TvMediaRules.XML_CONTENT_TYPE, TvMediaRules.deviceXml(baseUrl), head)
            TvMediaRules.PATH_CDS_XML -> send(out, 200, "OK", TvMediaRules.XML_CONTENT_TYPE, TvMediaRules.cdsScpdXml(), head)
            TvMediaRules.PATH_CM_XML -> send(out, 200, "OK", TvMediaRules.XML_CONTENT_TYPE, TvMediaRules.cmScpdXml(), head)
            TvMediaRules.PATH_CDS_CONTROL, TvMediaRules.PATH_CM_CONTROL ->
                send(out, 405, "Method Not Allowed", "text/plain", "POST only", head)
            "/api/status" -> {
                val arr = JSONArray(); catalog.take(100).forEach { arr.put(JSONObject().put("id", it.videoId).put("title", it.title)) }
                val j = JSONObject().put("currentId", curId).put("currentTitle", curTitle).put("route", PhoneNetworkProvider.routeLabel())
                    .put("active", active.get()).put("videos", arr).put("m3u", TvMediaRules.playlistUrl(baseUrl))
                    .put("dlna", TvDlnaServer.isRunning()).put("dlnaError", TvDlnaServer.lastError)
                    .put("port", port).put("lastError", lastErr).toString()
                send(out, 200, "OK", "application/json; charset=utf-8", j, head)
            }
            else -> send(out, 404, "Not Found", "text/plain", "Not Found", head)
        }
    }

    private fun stream(out: OutputStream, head: Boolean, e: CachedStream, track: String, rng: String?, retry: Boolean): Boolean {
        val sel = effectiveSelection(e)
        val tr = track.lowercase(Locale.ROOT)
        val (url, mime) = when (sel) {
            is StreamSelection.Merged -> when (tr) {
                "audio" -> sel.audioUrl to (if (sel.audioCodec.contains("opus", true) || sel.audioCodec.contains("webm", true)) "audio/webm" else "audio/mp4")
                "prog" -> sel.videoUrl to (if (sel.videoCodec.contains("vp9", true) || sel.videoCodec.contains("webm", true)) "video/webm" else "video/mp4")
                else -> sel.videoUrl to (if (sel.videoCodec.contains("vp9", true) || sel.videoCodec.contains("webm", true)) "video/webm" else "video/mp4")
            }
            is StreamSelection.Progressive -> sel.url to when (tr) {
                "audio" -> "audio/mp4"
                else -> if (sel.codec.contains("vp9", true)) "video/webm" else "video/mp4"
            }
            is StreamSelection.WebFallback -> { send(out, 404, "Not Found", "text/plain", "No stream", head); return true }
        }
        val ua = sel.httpHeaders["User-Agent"].orEmpty().ifBlank { "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36" }
        val origin = sel.httpHeaders["Origin"].orEmpty().ifBlank { "https://www.youtube.com" }
        val ref = sel.httpHeaders["Referer"].orEmpty().ifBlank { "https://www.youtube.com/" }
        val rp = rng?.let { REQ_RANGE_RE.find(it.trim()) }?.let { m -> (m.groupValues[1].toLongOrNull() ?: return@let null) to m.groupValues[2].toLongOrNull() }
        var pos = rp?.first ?: 0L; val endReq = rp?.second
        var sent = false; var total = -1L; var left = -1L; val buf = ByteArray(BUF)

        while (running.get()) {
            val end = when { endReq != null -> minOf(endReq, pos + CHUNK - 1L); total > 0L -> minOf(total - 1L, pos + CHUNK - 1L); else -> pos + CHUNK - 1L }
            if ((total > 0L && pos >= total) || left == 0L) break
            val conn = try { openUp(url, pos, end, ua, origin, ref) } catch (_: Exception) {
                lastErr = "업스트림 오류"; if (!sent) send(out, 502, "Bad Gateway", "text/plain", "Upstream error", head); return true
            }
            upstreams.add(conn)
            try {
                val code = conn.responseCode
                if (code == 403 && !sent && retry) return false
                if (code != 206 && code != 200) { lastErr = "HTTP $code"; if (!sent) send(out, code.coerceIn(400, 599), "Error", "text/plain", "HTTP $code", head); return true }
                if (code == 206) CR_RE.find(conn.getHeaderField("Content-Range").orEmpty())?.groupValues?.get(3)?.takeIf { it != "*" }?.toLongOrNull()?.let { total = it }
                else conn.getHeaderField("Content-Length")?.toLongOrNull()?.let { total = it }
                if (!sent) {
                    val ct = conn.getHeaderField("Content-Type").orEmpty().ifBlank { mime }
                    val fEnd = when { endReq != null && total > 0L -> minOf(endReq, total - 1L); endReq != null -> endReq; total > 0L -> total - 1L; else -> -1L }
                    val cl = if (fEnd >= pos) fEnd - pos + 1L else -1L; left = cl
                    val sb = StringBuilder()
                    if (rp != null && fEnd >= pos) sb.append("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $pos-$fEnd/${if (total > 0L) total else "*"}\r\n")
                    else sb.append("HTTP/1.1 200 OK\r\n")
                    sb.append("Content-Type: $ct\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n")
                    if (cl >= 0L) sb.append("Content-Length: $cl\r\n")
                    sb.append("\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1)); out.flush(); sent = true
                    if (head) return true
                }
                val ins = conn.inputStream; var read = 0L
                while (running.get()) {
                    val n = ins.read(buf); if (n == -1) break
                    val w = if (left >= 0L) minOf(n.toLong(), left).toInt() else n
                    if (w <= 0) break
                    out.write(buf, 0, w); read += w; bytesServed.addAndGet(w.toLong())
                    if (left >= 0L) { left -= w; if (left == 0L) break }
                }
                out.flush(); if (read <= 0L) break; pos += read
                if (code == 200 && total <= 0L) break
            } catch (_: IOException) { return true }
            finally { upstreams.remove(conn); try { conn.disconnect() } catch (_: Exception) {} }
        }
        return true
    }

    private fun openUp(initUrl: String, s: Long, e: Long, ua: String, org: String, ref: String): HttpURLConnection {
        var u = initUrl
        repeat(6) {
            val c = PhoneNetworkProvider.openHttpConnection(URL(u)).apply {
                requestMethod = "GET"; instanceFollowRedirects = false; connectTimeout = 6_000; readTimeout = 15_000
                setRequestProperty("Range", "bytes=$s-$e"); setRequestProperty("User-Agent", ua)
                setRequestProperty("Origin", org); setRequestProperty("Referer", ref)
            }
            val code = c.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location"); c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("BAD_REDIR")
                u = URL(URL(u), loc).toString()
            } else return c
        }
        throw IOException("TOO_MANY_REDIR")
    }

    private fun resolve(id: String, force: Boolean): CachedStream? {
        val now = System.currentTimeMillis()
        val prefer = PhoneNetworkProvider.currentConfig().preferProgressiveForTv
        val cached = cache[id]?.takeIf { now - it.cachedAtMs < TTL_MS }
        if (!force && cached != null) {
            // progressive 후보가 이미 있거나 선택 자체가 Progressive 면 그대로 사용.
            // 폰 재생에서 등록된 Merged 캐시만 단일 MP4 후보 보강을 시도한다.
            if (!prefer || cached.selection is StreamSelection.Progressive || cached.progressive != null) return cached
        }
        val lk = locks.computeIfAbsent(id) { Any() }
        synchronized(lk) {
            val fresh = cache[id]?.takeIf { System.currentTimeMillis() - it.cachedAtMs < TTL_MS }
            if (!force && fresh != null) {
                if (!prefer || fresh.selection is StreamSelection.Progressive || fresh.progressive != null) return fresh
            }
            val ck = readCookie()
            if (ck.isBlank()) {
                lastErr = "로그인 쿠키 없음"
                return if (!force) cached else null
            }
            val r = try { PhoneInnerTubeResolver.resolve(id, ck, decipher = EjsWebViewCipherDecipher) }
            catch (_: Exception) { lastErr = "해석 오류"; return if (!force) cached else null }
            if (r is PhoneInnerTubeOutcome.Success) {
                val t = catalog.firstOrNull { it.videoId == id }?.title ?: if (curId == id) curTitle else id
                val prog = r.progressive
                PlaybackDebugLog.add("TV", "resolved sel=${r.kind} h=${r.height} prog=${prog?.height?.let { "${it}p" } ?: "none"}")
                return CachedStream(id, t, r.selection, prog, System.currentTimeMillis()).also { cache[id] = it; lastErr = "" }
            }
            PlaybackDebugLog.add("TV", "resolve_fail st=${r.status}")
            lastErr = "해석 실패: ${r.status}"
            return if (!force) cached else null
        }
    }

    private fun readCookie(): String {
        cookieProvider?.invoke()?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val cm = CookieManager.getInstance()
            val raw = linkedMapOf<String, String?>()
            listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com").forEach { raw[it] = cm.getCookie(it) }
            NetscapeCookieFormatter.merge(raw).filter { it.domain == NetscapeCookieFormatter.DOMAIN_YOUTUBE && it.value.isNotEmpty() }.joinToString("; ") { "${it.name}=${it.value}" }
        } catch (_: Exception) { "" }
    }

    private fun readHdr(ins: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512); var st = 0
        while (out.size() < 8192) {
            val b = ins.read(); if (b == -1) return null; out.write(b)
            st = when { st == 0 && b == 13 -> 1; st == 1 && b == 10 -> 2; st == 2 && b == 13 -> 3; st == 3 && b == 10 -> return out.toByteArray(); b == 13 -> 1; else -> 0 }
        }; return null
    }
    private fun readBody(ins: InputStream, contentLength: Int): String {
        val len = contentLength.coerceIn(0, MAX_POST_BODY)
        if (len <= 0) return ""
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = try { ins.read(buf, off, len - off) } catch (_: Exception) { -1 }
            if (n <= 0) break
            off += n
        }
        return String(buf, 0, off, Charsets.UTF_8)
    }
    private fun parseQ(qs: String) = qs.split('&').mapNotNull { val e = it.indexOf('='); if (e <= 0) null else try { URLDecoder.decode(it.substring(0, e), "UTF-8") to URLDecoder.decode(it.substring(e + 1), "UTF-8") } catch (_: Exception) { null } }.toMap()
    private fun send(out: OutputStream, code: Int, reason: String, ct: String, body: String, head: Boolean) {
        val b = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $ct\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        if (!head) out.write(b); out.flush()
    }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun homeHtml(): String {
        val sb = StringBuilder()
        if (curId.isNotBlank()) sb.append("<a class='c cur' href='/watch?id=${URLEncoder.encode(curId, "UTF-8")}'><div class='g'>현재 재생 중</div><div>${esc(curTitle.ifBlank { curId })}</div></a>")
        catalog.take(60).filter { it.videoId != curId }.forEach { sb.append("<a class='c' href='/watch?id=${URLEncoder.encode(it.videoId, "UTF-8")}'>${esc(it.title.ifBlank { it.videoId })}</a>") }
        if (sb.isEmpty()) sb.append("<div style='color:#9ca3af;font-size:18px'>폰에서 동영상을 열거나 저장된 목록을 확인해 주세요.</div>")
        return "<!doctype html><html lang='ko'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>여행 동영상 TV</title><style>body{margin:0;padding:24px;background:#0b1220;color:#fff;font-family:sans-serif}h1{margin:0 0 6px;font-size:26px}.s{color:#9ca3af;margin-bottom:20px}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(260px,1fr));gap:14px}.c{display:block;padding:18px;background:#1f2937;border:2px solid #374151;border-radius:12px;color:#fff;text-decoration:none;font-size:18px}.c:focus,.c:hover{border-color:#60a5fa;background:#273449;outline:none}.cur{border-color:#22c55e}.g{font-size:12px;color:#86efac;margin-bottom:4px}</style></head><body><h1>여행 동영상 · TV</h1><div class='s'>경로: ${esc(PhoneNetworkProvider.routeLabel())} · VLC/Kodi 재생목록: <a style='color:#93c5fd' href='/playlist.m3u'>/playlist.m3u</a> · DLNA: ${if (TvDlnaServer.isRunning()) "켜짐" else "꺼짐"}</div><div class='grid'>$sb</div></body></html>"
    }

    private fun watchHtml(e: CachedStream): String {
        val id = URLEncoder.encode(e.videoId, "UTF-8"); val t = esc(e.title.ifBlank { e.videoId })
        val sel = effectiveSelection(e)
        val single = sel is StreamSelection.Progressive
        val media: String
        val links: String
        if (single) {
            media = "<video id='v' src='/media?id=$id&track=prog' controls autoplay playsinline></video>" +
                "<script>const v=document.getElementById('v');function sk(d){v.currentTime=Math.max(0,(v.currentTime||0)+d)}" +
                "v.addEventListener('click',function(){if(v.paused){v.play().catch(function(){})}else{v.pause()}});</script>"
            links = "<a class='b' href='/media?id=$id&track=prog'>MP4</a>"
        } else {
            media = "<video id='v' src='/media?id=$id&track=video' controls autoplay playsinline></video>" +
                "<audio id='a' src='/media?id=$id&track=audio' preload='auto'></audio>" +
                "<div id='tip' class='tip'>TV 리모컨 OK 또는 화면을 한 번 클릭 · 소리 안 나면 화면 한 번 클릭/확인</div>" +
                "<script>const v=document.getElementById('v'),a=document.getElementById('a'),tip=document.getElementById('tip');" +
                "function gate(){try{v.play();a.play().catch(function(){})}catch(_){}if(tip)tip.style.display='none'}" +
                "function sy(f){if(f||Math.abs(v.currentTime-a.currentTime)>0.18){try{a.currentTime=v.currentTime}catch(_){}}}" +
                "v.onplay=function(){sy(1);a.play().catch(function(){});if(tip)tip.style.display='none'};" +
                "v.onpause=function(){a.pause()};v.onseeking=function(){sy(1)};" +
                "v.onseeked=function(){sy(1);if(!v.paused)a.play().catch(function(){})};" +
                "v.onratechange=function(){a.playbackRate=v.playbackRate};" +
                "v.onvolumechange=function(){a.volume=v.volume;a.muted=v.muted};" +
                "v.addEventListener('click',gate);" +
                "document.addEventListener('keydown',function(e){var k=e.keyCode||e.which;if(k===13||k===32||e.key==='Enter'||e.key===' ')gate()});" +
                "setInterval(function(){if(!v.paused){sy(0);if(a.paused)a.play().catch(function(){})}},600);" +
                "function sk(d){v.currentTime=Math.max(0,(v.currentTime||0)+d);sy(1)}</script>"
            links = "<button class='b' onclick='gate()'>▶ 재생</button><a class='b' href='/media?id=$id&track=video'>비디오</a><a class='b' href='/media?id=$id&track=audio'>오디오</a>"
        }
        return "<!doctype html><html lang='ko'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>$t</title><style>body{margin:0;background:#000;color:#fff;font-family:sans-serif}video{width:100vw;height:78vh;display:block;background:#000}.bar{display:flex;flex-wrap:wrap;gap:10px;align-items:center;padding:12px 16px;background:#111827}.t{font-size:17px;font-weight:700;margin-right:auto}.b{padding:10px 14px;background:#374151;color:#fff;border:2px solid #4b5563;border-radius:10px;text-decoration:none;font-size:15px}.b:focus,.b:hover{border-color:#60a5fa;background:#2563eb;outline:none}.tip{position:fixed;left:0;right:0;top:30vh;text-align:center;font-size:20px;font-weight:700;color:#fff;background:rgba(0,0,0,.6);padding:14px;pointer-events:none}</style></head><body>$media<div class='bar'><div class='t'>$t (${esc(sel.qualityLabel)})</div><button class='b' onclick='sk(-10)'>-10초</button><button class='b' onclick='sk(10)'>+10초</button>$links<a class='b' href='/'>목록</a></div></body></html>"
    }
}
