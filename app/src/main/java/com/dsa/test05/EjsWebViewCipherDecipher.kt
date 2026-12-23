package com.dsa.test05

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * yt-dlp-ejs (0.9.0) 를 숨김 Android WebView(Chrome V8)에서 실행해
 * signatureCipher(`s`) 및 스로틀링 파라미터(`n`)를 폰 안에서 직접 해석합니다.
 *
 * - 외부 네트워크 호출은 공개 시드(jNQXAC9IVRw)의 watch 페이지 및 base.js 조회만 수행합니다.
 * - 헬퍼 WebView 자체는 blockNetworkLoads=true 로 오프라인 로컬 실행만 허용합니다.
 * - preprocessed_player 를 메모리 + cacheDir 에 캐시해 두 번째 영상부터 빠르게 해석합니다.
 * - 쿠키·토큰·스트림 URL 은 로그·예외 메시지에 절대 남기지 않습니다.
 */
object EjsWebViewCipherDecipher : PhoneCipherDecipher {

    private const val SEED_VIDEO_ID = "jNQXAC9IVRw"
    private const val ORIGIN = "https://www.youtube.com"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024

    private const val WEBVIEW_READY_TIMEOUT_MS = 8_000L
    private const val SOLVE_FIRST_TIMEOUT_MS = 25_000L
    private const val SOLVE_CACHED_TIMEOUT_MS = 10_000L
    private const val PLAYER_META_TTL_MS = 60L * 60L * 1000L

    private const val CACHE_PREFIX = "ejs_pre_"
    private const val CACHE_SUFFIX = ".txt"

    private val JS_URL_REGEX = Regex(""""jsUrl"\s*:\s*"([^"]+)"""")
    private val STS_REGEX = Regex(""""STS"\s*:\s*(\d+)""")
    private val SIG_TS_REGEX = Regex("""signatureTimestamp[:=]\s*(\d+)""")
    private val PLAYER_HASH_REGEX = Regex("""/s/player/([a-fA-F0-9]{6,16})/""")
    private val N_PARAM_REGEX = Regex("""([?&])n=([^&#]+)""")
    private val SCRIPT_CLOSE_REGEX = Regex("</script", RegexOption.IGNORE_CASE)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val readyLatch = AtomicReferenceLatch()
    private val solveLock = Any()
    private val reqSeq = AtomicInteger(0)

    private val pendingRequests = ConcurrentHashMap<Int, String>()
    private val pendingResults = ConcurrentHashMap<Int, PendingResult>()

    @Volatile private var appContext: Context? = null
    @Volatile private var webView: WebView? = null
    @Volatile private var webViewReady: Boolean = false
    @Volatile private var webViewInitError: String = ""

    @Volatile private var cachedPlayerUrl: String = ""
    @Volatile private var cachedPlayerHash: String = ""
    @Volatile private var cachedPlayerAtMs: Long = 0L
    @Volatile private var cachedPreprocessed: String = ""
    @Volatile private var cachedSignatureTimestamp: Int = 0

    private data class PendingResult(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var ok: Boolean = false,
        @Volatile var payload: String = ""
    )

    private class AtomicReferenceLatch {
        @Volatile var latch: CountDownLatch = CountDownLatch(1)
        fun reset() { latch = CountDownLatch(1) }
    }

    /** 앱 Activity onCreate() 에서 호출해 숨김 WebView 를 미리 데워둡니다. */
    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!initStarted.compareAndSet(false, true)) return
        mainHandler.post { createWebViewOnMain(ctx) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebViewOnMain(ctx: Context) {
        try {
            val libJs = readAsset(ctx, "ejs/lib.min.js")
            val coreJs = readAsset(ctx, "ejs/core.min.js")
            val safeLib = SCRIPT_CLOSE_REGEX.replace(libJs, """<\/script""")
            val safeCore = SCRIPT_CLOSE_REGEX.replace(coreJs, """<\/script""")

            val html = """
                <!doctype html>
                <html><head><meta charset="utf-8"></head><body>
                <script>
                $safeLib
                function require(name) {
                  var mod = (typeof lib !== "undefined" && lib && lib.lib) ? lib.lib : (typeof lib !== "undefined" ? lib : null);
                  var result = mod ? mod[name] : null;
                  if (!result) throw new Error("Missing library: " + name);
                  return result;
                }
                if (typeof structuredClone !== "function") {
                  function structuredClone(x) { return JSON.parse(JSON.stringify(x)); }
                }
                $safeCore
                window.__ejsRun = function(reqId) {
                  try {
                    var raw = EjsBridge.getRequestJson(reqId);
                    var payload = JSON.parse(raw);
                    var out = jsc.default(payload);
                    EjsBridge.postResult(reqId, JSON.stringify(out));
                  } catch (e) {
                    var msg = (e && e.message) ? String(e.message) : String(e);
                    EjsBridge.postError(reqId, msg);
                  }
                };
                try {
                  var ok = (typeof jsc !== "undefined" && jsc && typeof jsc.default === "function");
                  EjsBridge.onReady(ok, ok ? "" : "NO_JSC");
                } catch (e) {
                  EjsBridge.onReady(false, String(e));
                }
                </script>
                </body></html>
            """.trimIndent()

            val wv = WebView(ctx)
            val s: WebSettings = wv.settings
            s.javaScriptEnabled = true
            s.allowFileAccess = false
            s.allowContentAccess = false
            s.domStorageEnabled = false
            s.blockNetworkLoads = true
            s.cacheMode = WebSettings.LOAD_NO_CACHE
            wv.addJavascriptInterface(EjsBridge(), "EjsBridge")
            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
            }
            webView = wv
            wv.loadDataWithBaseURL("https://localhost/", html, "text/html", "UTF-8", null)
        } catch (e: Throwable) {
            webViewInitError = e.javaClass.simpleName
            webViewReady = false
            readyLatch.latch.countDown()
        }
    }

    private class EjsBridge {
        @JavascriptInterface
        fun onReady(ok: Boolean, err: String?) {
            webViewReady = ok
            if (!ok) webViewInitError = (err ?: "READY_FALSE").take(40)
            readyLatch.latch.countDown()
        }

        @JavascriptInterface
        fun getRequestJson(reqId: Int): String {
            return pendingRequests.remove(reqId) ?: "{}"
        }

        @JavascriptInterface
        fun postResult(reqId: Int, json: String) {
            val slot = pendingResults[reqId] ?: return
            slot.ok = true
            slot.payload = json
            slot.latch.countDown()
        }

        @JavascriptInterface
        fun postError(reqId: Int, message: String?) {
            val slot = pendingResults[reqId] ?: return
            slot.ok = false
            slot.payload = (message ?: "JS_ERR").take(80)
            slot.latch.countDown()
        }
    }


    /** WEB_CREATOR InnerTube 요청에 넣을 signatureTimestamp(STS) 를 반환합니다(백그라운드 전용). */
    fun currentSignatureTimestamp(): Int? {
        val now = System.currentTimeMillis()
        if (cachedSignatureTimestamp > 0 && (now - cachedPlayerAtMs) < PLAYER_META_TTL_MS) {
            return cachedSignatureTimestamp
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return cachedSignatureTimestamp.takeIf { it > 0 }
        }
        return try {
            val (playerUrl, _) = resolvePlayerMeta()
            if (cachedSignatureTimestamp > 0) {
                cachedSignatureTimestamp
            } else {
                val baseJs = fetchText(playerUrl)
                val sts = SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (sts > 0) {
                    cachedSignatureTimestamp = sts
                    sts
                } else null
            }
        } catch (_: Exception) {
            cachedSignatureTimestamp.takeIf { it > 0 }
        }
    }

    override fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String {
        val sig = obfuscatedSig.trim()
        if (sig.isEmpty()) throw IllegalStateException("EJS_EMPTY_SIG")
        return solveOne("sig", sig)
    }

    override fun deobfuscateThrottling(videoId: String, url: String): String {
        val match = N_PARAM_REGEX.find(url) ?: return url
        val prefix = match.groupValues[1]
        val rawN = match.groupValues[2]
        val decodedN = try {
            URLDecoder.decode(rawN, "UTF-8")
        } catch (_: Exception) {
            rawN
        }
        if (decodedN.isEmpty()) return url
        val solvedN = solveOne("n", decodedN)
        val encodedN = URLEncoder.encode(solvedN, "UTF-8").replace("+", "%20")
        return url.replaceRange(match.range, "${prefix}n=$encodedN")
    }

    private fun solveOne(kind: String, challenge: String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException("EJS_MAIN_THREAD")
        }
        synchronized(solveLock) {
            ensureWebViewReady()
            val (playerUrl, playerHash) = resolvePlayerMeta()
            var pre = getCachedPreprocessed(playerHash)

            if (pre.isNotEmpty()) {
                val cachedReq = JSONObject()
                    .put("type", "preprocessed")
                    .put("preprocessed_player", pre)
                    .put("requests", JSONArray().put(
                        JSONObject()
                            .put("type", kind)
                            .put("challenges", JSONArray().put(challenge))
                    ))
                val out = runInWebView(cachedReq.toString(), SOLVE_CACHED_TIMEOUT_MS)
                val solved = extractFirstResult(out, challenge)
                if (solved != null) return solved
                // 캐시 손상/불일치 시 아래에서 base.js 로 재전처리합니다.
                clearCachedPreprocessed(playerHash)
            }

            val baseJs = fetchText(playerUrl)
            val fullReq = JSONObject()
                .put("type", "player")
                .put("player", baseJs)
                .put("output_preprocessed", true)
                .put("requests", JSONArray().put(
                    JSONObject()
                        .put("type", kind)
                        .put("challenges", JSONArray().put(challenge))
                ))
            val out = runInWebView(fullReq.toString(), SOLVE_FIRST_TIMEOUT_MS)
            if (cachedSignatureTimestamp <= 0) {
                SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull()?.let { cachedSignatureTimestamp = it }
            }
            val newPre = out.optString("preprocessed_player", "")
            if (newPre.isNotEmpty()) {
                saveCachedPreprocessed(playerHash, newPre)
            }
            return extractFirstResult(out, challenge)
                ?: throw IllegalStateException("EJS_SOLVE_${kind.uppercase()}")
        }
    }

    private fun ensureWebViewReady() {
        val ctx = appContext ?: throw IllegalStateException("EJS_NOT_INIT")
        if (!initStarted.get()) init(ctx)
        if (!webViewReady) {
            val done = readyLatch.latch.await(WEBVIEW_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!done) throw IllegalStateException("EJS_WV_TIMEOUT")
            if (!webViewReady) {
                throw IllegalStateException("EJS_WV_INIT_${webViewInitError.ifBlank { "FAIL" }}")
            }
        }
    }

    private fun runInWebView(requestJson: String, timeoutMs: Long): JSONObject {
        val wv = webView ?: throw IllegalStateException("EJS_NO_WV")
        val id = reqSeq.incrementAndGet()
        val slot = PendingResult()
        pendingRequests[id] = requestJson
        pendingResults[id] = slot
        try {
            mainHandler.post {
                try {
                    wv.evaluateJavascript("window.__ejsRun($id);", null)
                } catch (e: Throwable) {
                    slot.ok = false
                    slot.payload = e.javaClass.simpleName
                    slot.latch.countDown()
                }
            }
            val finished = slot.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) throw IllegalStateException("EJS_TIMEOUT")
            if (!slot.ok) throw IllegalStateException("EJS_JS_${slot.payload.take(24).replace(Regex("[^A-Za-z0-9_]"), "_")}")
            return JSONObject(slot.payload)
        } finally {
            pendingRequests.remove(id)
            pendingResults.remove(id)
        }
    }

    private fun extractFirstResult(out: JSONObject, challenge: String): String? {
        val responses = out.optJSONArray("responses") ?: return null
        if (responses.length() == 0) return null
        val first = responses.optJSONObject(0) ?: return null
        if (first.optString("type") != "result") return null
        val data = first.optJSONObject("data") ?: return null
        if (!data.has(challenge)) return null
        val value = data.optString(challenge, "")
        return value.takeIf { it.isNotEmpty() }
    }

    private fun resolvePlayerMeta(): Pair<String, String> {
        val now = System.currentTimeMillis()
        if (cachedPlayerUrl.isNotEmpty() && cachedPlayerHash.isNotEmpty() && (now - cachedPlayerAtMs) < PLAYER_META_TTL_MS) {
            return cachedPlayerUrl to cachedPlayerHash
        }
        val html = fetchText("$ORIGIN/watch?v=$SEED_VIDEO_ID")
        val rawPath = JS_URL_REGEX.find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")
            ?: throw IllegalStateException("EJS_NO_JSURL")
        val fullUrl = when {
            rawPath.startsWith("https://") -> rawPath
            rawPath.startsWith("//") -> "https:$rawPath"
            rawPath.startsWith("/") -> "$ORIGIN$rawPath"
            else -> "$ORIGIN/$rawPath"
        }
        val hash = PLAYER_HASH_REGEX.find(fullUrl)?.groupValues?.get(1) ?: "unknown"
        val sts = (STS_REGEX.find(html)?.groupValues?.get(1)
            ?: SIG_TS_REGEX.find(html)?.groupValues?.get(1))?.toIntOrNull() ?: 0
        if (sts > 0) {
            cachedSignatureTimestamp = sts
        } else if (cachedPlayerHash != hash) {
            cachedSignatureTimestamp = 0
        }
        cachedPlayerUrl = fullUrl
        cachedPlayerHash = hash
        cachedPlayerAtMs = now
        return fullUrl to hash
    }

    private fun getCachedPreprocessed(hash: String): String {
        if (cachedPlayerHash == hash && cachedPreprocessed.isNotEmpty()) {
            return cachedPreprocessed
        }
        val ctx = appContext ?: return ""
        val file = File(ctx.cacheDir, "$CACHE_PREFIX$hash$CACHE_SUFFIX")
        return if (file.isFile && file.length() > 0L) {
            try {
                file.readText(Charsets.UTF_8).also {
                    cachedPlayerHash = hash
                    cachedPreprocessed = it
                }
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
    }

    private fun saveCachedPreprocessed(hash: String, content: String) {
        cachedPlayerHash = hash
        cachedPreprocessed = content
        val ctx = appContext ?: return
        try {
            val dir = ctx.cacheDir
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith(CACHE_PREFIX) && f.name.endsWith(CACHE_SUFFIX) && f.name != "$CACHE_PREFIX$hash$CACHE_SUFFIX") {
                    f.delete()
                }
            }
            val tmp = File(dir, "$CACHE_PREFIX$hash.tmp")
            val dst = File(dir, "$CACHE_PREFIX$hash$CACHE_SUFFIX")
            tmp.writeText(content, Charsets.UTF_8)
            tmp.renameTo(dst)
        } catch (_: Exception) {
            // 디스크 캐시 실패는 메모리 캐시로 계속 진행
        }
    }

    private fun clearCachedPreprocessed(hash: String) {
        if (cachedPlayerHash == hash) cachedPreprocessed = ""
        val ctx = appContext ?: return
        try {
            File(ctx.cacheDir, "$CACHE_PREFIX$hash$CACHE_SUFFIX").delete()
        } catch (_: Exception) {
        }
    }

    private fun readAsset(ctx: Context, path: String): String {
        return ctx.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun fetchText(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP_$code")
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BODY_BYTES) throw IOException("BODY_TOO_LARGE")
                    out.write(buf, 0, n)
                }
                return out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }
}
