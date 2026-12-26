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
 * signatureCipher(`s`) 및 스로틀링 파라미터(`n`)를 폰 안에서 고속으로 해석합니다.
 *
 * - preprocessed_player 는 V8 메모리(window.__ejsPre)에 상주시켜 반복 호출 시 ~200B 만 주고받습니다.
 * - solveBatch(sigs, ns) 로 비디오/오디오 sig·n 을 단 1회 호출로 일괄 해석합니다.
 * - 디스크 캐시 저장은 백그라운드 스레드에서 비동기로 수행해 재생 시작을 막지 않습니다.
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
    private val SIG_TS_REGEX = Regex("""signatureTimestamp"?\s*[:=]\s*(\d+)""")
    private val PLAYER_HASH_REGEX = Regex("""/s/player/([a-fA-F0-9]{6,16})/""")
    private val N_PARAM_REGEX = Regex("""([?&])n=([^&#]+)""")
    private val SCRIPT_CLOSE_REGEX = Regex("</script", RegexOption.IGNORE_CASE)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val readyLatch = CountDownLatch(1)
    private val solveLock = Any()
    private val metaLock = Any()
    private val warmStsStarted = AtomicBoolean(false)
    private val reqSeq = AtomicInteger(0)

    private val pendingRequests = ConcurrentHashMap<Int, String>()
    private val pendingResults = ConcurrentHashMap<Int, PendingResult>()
    private val sigCache = ConcurrentHashMap<String, String>()
    private val nCache = ConcurrentHashMap<String, String>()

    @Volatile private var appContext: Context? = null
    @Volatile private var webView: WebView? = null
    @Volatile private var webViewReady: Boolean = false
    @Volatile private var webViewInitError: String = ""

    @Volatile private var cachedPlayerUrl: String = ""
    @Volatile private var cachedPlayerHash: String = ""
    @Volatile private var cachedPlayerAtMs: Long = 0L
    @Volatile private var cachedSignatureTimestamp: Int = 0
    @Volatile private var lastStsSource: String = "none"

    fun cachedSts(): Int = cachedSignatureTimestamp
    fun currentPlayerHash(): String = cachedPlayerHash
    fun lastMetaSummary(): String = "hash=${cachedPlayerHash.ifBlank { "none" }} sts=$cachedSignatureTimestamp src=$lastStsSource"

    fun forceRefreshMeta() {
        cachedPlayerAtMs = 0L
        cachedSignatureTimestamp = 0
        lastStsSource = "refresh"
        PlaybackDebugLog.add("EJS", "forceRefreshMeta")
    }
    @Volatile private var residentHash: String = ""

    data class BatchResult(
        val sigs: Map<String, String>,
        val ns: Map<String, String>
    )

    private data class PendingResult(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var ok: Boolean = false,
        @Volatile var payload: String = ""
    )

    /**
     * 앱 Activity onCreate() 에서 호출해 숨김 WebView 를 미리 데워둡니다.
     * v1.43: 백그라운드 1회 메타/STS 조회 + 디스크 캐시 V8 메모리(window.__ejsPre) 사전 시딩을 함께 시작합니다.
     */
    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!initStarted.compareAndSet(false, true)) return
        mainHandler.post { createWebViewOnMain(ctx) }
        Thread({ warmInit() }, "ejs-warm-init").start()
    }

    /** v1.43: 백그라운드에서 watch 메타/STS 를 미리 조회하고 디스크 캐시 전처리 플레이어를 V8 메모리에 시딩합니다. */
    private fun warmInit() {
        val t0 = System.currentTimeMillis()
        try {
            val (_, hash) = resolvePlayerMeta()
            if (cachedSignatureTimestamp <= 0 && cachedPlayerUrl.isNotEmpty()) {
                val baseJs = fetchText(cachedPlayerUrl)
                SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull()?.let { sts ->
                    if (sts > 0) {
                        cachedSignatureTimestamp = sts
                        lastStsSource = "basejs"
                    }
                }
            }
            val pre = readPreprocessedFromDisk(hash)
            var seeded = false
            if (pre.isNotEmpty()) {
                val ready = try {
                    readyLatch.await(WEBVIEW_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    false
                }
                if (ready && webViewReady) {
                    seeded = seedResidentFromDisk(hash, pre)
                }
            }
            PlaybackDebugLog.add(
                "EJS",
                "warm_init hash=$hash sts=$cachedSignatureTimestamp src=$lastStsSource pre=${if (pre.isNotEmpty()) "disk" else "none"} seeded=$seeded ms=${System.currentTimeMillis() - t0}"
            )
        } catch (e: Exception) {
            PlaybackDebugLog.add("EJS", "warm_init_err=${e.javaClass.simpleName} ms=${System.currentTimeMillis() - t0}")
        }
    }

    /** 디스크 캐시 전처리 플레이어를 V8 메모리(window.__ejsPre)에 직접 주입합니다. */
    private fun seedResidentFromDisk(hash: String, pre: String): Boolean {
        val wv = webView ?: return false
        return try {
            val js = "window.__ejsSeedPre(" + JSONObject.quote(hash) + "," + JSONObject.quote(pre) + ");"
            mainHandler.post {
                try {
                    wv.evaluateJavascript(js, null)
                } catch (_: Exception) {
                }
            }
            residentHash = hash
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * v1.43: 캐시된 STS 가 신선(PLAYER_META_TTL_MS 이내)하면 즉시 돌려줍니다. 네트워크를 타지 않습니다.
     * resolveParallel() 출발 전 동기 블로킹을 없애기 위한 용도입니다.
     */
    fun cachedSignatureTimestampIfFresh(): Int? {
        val sts = cachedSignatureTimestamp
        if (sts <= 0) return null
        val age = System.currentTimeMillis() - cachedPlayerAtMs
        if (age in 0 until PLAYER_META_TTL_MS) return sts
        return null
    }

    /** v1.43: 캐시된 STS 가 없으면 백그라운드에서 1회만 메타/STS 를 미리 조회합니다(비동기, 논블로킹). */
    fun warmSignatureTimestampAsync() {
        if (cachedSignatureTimestampIfFresh() != null) return
        if (!warmStsStarted.compareAndSet(false, true)) return
        Thread({
            val t0 = System.currentTimeMillis()
            try {
                resolvePlayerMeta()
                if (cachedSignatureTimestamp <= 0 && cachedPlayerUrl.isNotEmpty()) {
                    val baseJs = fetchText(cachedPlayerUrl)
                    SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull()?.let { sts ->
                        if (sts > 0) {
                            cachedSignatureTimestamp = sts
                            lastStsSource = "basejs"
                        }
                    }
                }
                PlaybackDebugLog.add(
                    "EJS",
                    "sts_warm=$cachedSignatureTimestamp src=$lastStsSource ms=${System.currentTimeMillis() - t0}"
                )
            } catch (e: Exception) {
                PlaybackDebugLog.add("EJS", "sts_warm_err=${e.javaClass.simpleName} ms=${System.currentTimeMillis() - t0}")
            } finally {
                warmStsStarted.set(false)
            }
        }, "ejs-sts-warm").start()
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
                window.__ejsPre = "";
                window.__ejsPreHash = "";
                window.__ejsSeedPre = function(hash, pre) {
                  try {
                    if (hash && pre) {
                      window.__ejsPre = pre;
                      window.__ejsPreHash = hash;
                    }
                  } catch (e) {}
                };
                window.__ejsRun = function(reqId) {
                  try {
                    var raw = EjsBridge.getRequestJson(reqId);
                    var payload = JSON.parse(raw);
                    var reqHash = payload._hash || "";
                    delete payload._hash;
                    if (payload.type === "use_cached") {
                      if (!window.__ejsPre || (reqHash && window.__ejsPreHash !== reqHash)) {
                        EjsBridge.postError(reqId, "PRE_MISSING");
                        return;
                      }
                      payload = {
                        type: "preprocessed",
                        preprocessed_player: window.__ejsPre,
                        requests: payload.requests
                      };
                    } else if (payload.type === "seed_pre") {
                      window.__ejsPre = payload.preprocessed_player || "";
                      window.__ejsPreHash = reqHash;
                      payload = {
                        type: "preprocessed",
                        preprocessed_player: window.__ejsPre,
                        requests: payload.requests
                      };
                    }
                    var out = jsc.default(payload);
                    if (out && out.preprocessed_player) {
                      window.__ejsPre = out.preprocessed_player;
                      window.__ejsPreHash = reqHash;
                      EjsBridge.savePreprocessedAsync(reqHash, out.preprocessed_player);
                      delete out.preprocessed_player;
                    }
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
            readyLatch.countDown()
        }
    }

    private class EjsBridge {
        @JavascriptInterface
        fun onReady(ok: Boolean, err: String?) {
            webViewReady = ok
            if (!ok) webViewInitError = (err ?: "READY_FALSE").take(40)
            readyLatch.countDown()
        }

        @JavascriptInterface
        fun getRequestJson(reqId: Int): String = pendingRequests.remove(reqId) ?: "{}"

        @JavascriptInterface
        fun savePreprocessedAsync(hash: String?, content: String?) {
            val h = hash?.trim().orEmpty()
            val c = content.orEmpty()
            if (h.isEmpty() || c.isEmpty()) return
            residentHash = h
            Thread({ savePreprocessedToDisk(h, c) }, "ejs-cache-save").start()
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
        val t0 = System.currentTimeMillis()
        return try {
            val (playerUrl, hash) = resolvePlayerMeta()
            if (cachedSignatureTimestamp > 0) {
                PlaybackDebugLog.add("EJS", "sts=$cachedSignatureTimestamp src=$lastStsSource hash=$hash ms=${System.currentTimeMillis() - t0}")
                return cachedSignatureTimestamp
            }
            val baseJs = fetchText(playerUrl)
            val sts = SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (sts > 0) {
                cachedSignatureTimestamp = sts
                lastStsSource = "basejs"
                PlaybackDebugLog.add("EJS", "sts=$sts src=basejs hash=$hash ms=${System.currentTimeMillis() - t0}")
                sts
            } else {
                lastStsSource = "missing"
                PlaybackDebugLog.add("EJS", "sts=MISSING hash=$hash baseLen=${baseJs.length} ms=${System.currentTimeMillis() - t0}")
                null
            }
        } catch (e: Exception) {
            lastStsSource = "err"
            PlaybackDebugLog.add("EJS", "sts=ERR_${e.javaClass.simpleName} ms=${System.currentTimeMillis() - t0}")
            cachedSignatureTimestamp.takeIf { it > 0 }
        }
    }

    override fun deobfuscateSignature(videoId: String, obfuscatedSig: String): String {
        val sig = obfuscatedSig.trim()
        if (sig.isEmpty()) throw IllegalStateException("EJS_EMPTY_SIG")
        return solveBatch(listOf(sig), emptyList()).sigs[sig]
            ?: throw IllegalStateException("EJS_SOLVE_SIG")
    }

    override fun deobfuscateThrottling(videoId: String, url: String): String {
        val match = N_PARAM_REGEX.find(url) ?: return url
        val prefix = match.groupValues[1]
        val decodedN = decodeParam(match.groupValues[2])
        if (decodedN.isEmpty()) return url
        val solvedN = solveBatch(emptyList(), listOf(decodedN)).ns[decodedN]
            ?: throw IllegalStateException("EJS_SOLVE_N")
        val encodedN = URLEncoder.encode(solvedN, "UTF-8").replace("+", "%20")
        return url.replaceRange(match.range, "${prefix}n=$encodedN")
    }

    /** 비디오/오디오의 sig 와 n 을 중복 제거 후 단 1회 V8 호출로 일괄 해석합니다. */
    fun solveBatch(rawSigs: List<String>, rawNs: List<String>): BatchResult {
        val sigSet = rawSigs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val nSet = rawNs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (sigSet.isEmpty() && nSet.isEmpty()) return BatchResult(emptyMap(), emptyMap())

        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException("EJS_MAIN_THREAD")
        }

        synchronized(solveLock) {
            ensureWebViewReady()
            val (playerUrl, playerHash) = resolvePlayerMeta()
            if (residentHash.isNotEmpty() && residentHash != playerHash) {
                sigCache.clear()
                nCache.clear()
            }

            val solvedSigs = LinkedHashMap<String, String>()
            val solvedNs = LinkedHashMap<String, String>()
            val missingSigs = ArrayList<String>()
            val missingNs = ArrayList<String>()
            for (s in sigSet) {
                val hit = sigCache[s]
                if (hit != null) solvedSigs[s] = hit else missingSigs.add(s)
            }
            for (n in nSet) {
                val hit = nCache[n]
                if (hit != null) solvedNs[n] = hit else missingNs.add(n)
            }
            if (missingSigs.isEmpty() && missingNs.isEmpty()) {
                return BatchResult(solvedSigs, solvedNs)
            }

            val requestsArr = buildRequestsArray(missingSigs, missingNs)

            // 1) V8 메모리 상주 캐시(~200B 왕복!)
            if (residentHash == playerHash) {
                val fastReq = JSONObject()
                    .put("type", "use_cached")
                    .put("_hash", playerHash)
                    .put("requests", requestsArr)
                val fastOut = runInWebViewAllowMissing(fastReq.toString(), SOLVE_CACHED_TIMEOUT_MS)
                if (fastOut != null) {
                    val parsed = parseBatchResponses(fastOut, missingSigs, missingNs)
                    if (parsed != null) {
                        cacheAndMerge(parsed, solvedSigs, solvedNs)
                        return BatchResult(solvedSigs, solvedNs)
                    }
                }
                residentHash = ""
            }

            // 2) 디스크 캐시 -> V8 메모리에 1회 시드
            val diskPre = readPreprocessedFromDisk(playerHash)
            if (diskPre.isNotEmpty()) {
                val seedReq = JSONObject()
                    .put("type", "seed_pre")
                    .put("_hash", playerHash)
                    .put("preprocessed_player", diskPre)
                    .put("requests", requestsArr)
                val seedOut = runInWebViewAllowMissing(seedReq.toString(), SOLVE_FIRST_TIMEOUT_MS)
                if (seedOut != null) {
                    val parsed = parseBatchResponses(seedOut, missingSigs, missingNs)
                    if (parsed != null) {
                        residentHash = playerHash
                        cacheAndMerge(parsed, solvedSigs, solvedNs)
                        return BatchResult(solvedSigs, solvedNs)
                    }
                }
                deletePreprocessedFromDisk(playerHash)
            }

            // 3) 최초 1회: base.js 다운로드 -> 전처리 -> V8 메모리 상주 + 비동기 디스크 저장
            val baseJs = fetchText(playerUrl)
            if (cachedSignatureTimestamp <= 0) {
                SIG_TS_REGEX.find(baseJs)?.groupValues?.get(1)?.toIntOrNull()?.let { cachedSignatureTimestamp = it }
            }
            val fullReq = JSONObject()
                .put("type", "player")
                .put("_hash", playerHash)
                .put("player", baseJs)
                .put("output_preprocessed", true)
                .put("requests", requestsArr)
            val fullOut = runInWebView(fullReq.toString(), SOLVE_FIRST_TIMEOUT_MS)
            val parsed = parseBatchResponses(fullOut, missingSigs, missingNs)
                ?: throw IllegalStateException("EJS_SOLVE_BATCH")
            residentHash = playerHash
            cacheAndMerge(parsed, solvedSigs, solvedNs)
            return BatchResult(solvedSigs, solvedNs)
        }
    }

    private fun cacheAndMerge(
        batch: BatchResult,
        targetSigs: MutableMap<String, String>,
        targetNs: MutableMap<String, String>
    ) {
        if (sigCache.size > 256) sigCache.clear()
        if (nCache.size > 256) nCache.clear()
        for ((k, v) in batch.sigs) {
            sigCache[k] = v
            targetSigs[k] = v
        }
        for ((k, v) in batch.ns) {
            nCache[k] = v
            targetNs[k] = v
        }
    }

    private fun buildRequestsArray(sigs: List<String>, ns: List<String>): JSONArray {
        val arr = JSONArray()
        if (sigs.isNotEmpty()) {
            arr.put(JSONObject().put("type", "sig").put("challenges", JSONArray(sigs)))
        }
        if (ns.isNotEmpty()) {
            arr.put(JSONObject().put("type", "n").put("challenges", JSONArray(ns)))
        }
        return arr
    }

    private fun parseBatchResponses(
        out: JSONObject,
        sigs: List<String>,
        ns: List<String>
    ): BatchResult? {
        val responses = out.optJSONArray("responses")
        PlaybackDebugLog.add("EJS_S", "respLen=${responses?.length() ?: -1} hash=${cachedPlayerHash} sts=$cachedSignatureTimestamp")
        // v1.43: responses == null 이면 NPE 대신 null 을 돌려줍니다(기존 elvis 버그 수정).
        if (responses == null) return null
        val wantTypes = ArrayList<String>()
        if (sigs.isNotEmpty()) wantTypes.add("sig")
        if (ns.isNotEmpty()) wantTypes.add("n")
        if (responses.length() < wantTypes.size) return null

        val outSigs = LinkedHashMap<String, String>()
        val outNs = LinkedHashMap<String, String>()
        for (i in wantTypes.indices) {
            val r = responses.optJSONObject(i) ?: return null
            if (r.optString("type") != "result") return null
            val data = r.optJSONObject("data") ?: return null
            if (wantTypes[i] == "sig") {
                for (s in sigs) {
                    val v = data.optString(s, "")
                    if (v.isEmpty()) return null
                    outSigs[s] = v
                }
            } else {
                for (n in ns) {
                    val v = data.optString(n, "")
                    if (v.isEmpty()) return null
                    outNs[n] = v
                }
            }
        }
        return BatchResult(outSigs, outNs)
    }

    private fun decodeParam(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (_: Exception) {
        raw
    }

    private fun ensureWebViewReady() {
        val ctx = appContext ?: throw IllegalStateException("EJS_NOT_INIT")
        if (!initStarted.get()) init(ctx)
        if (!webViewReady) {
            val done = readyLatch.await(WEBVIEW_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!done) throw IllegalStateException("EJS_WV_TIMEOUT")
            if (!webViewReady) {
                throw IllegalStateException("EJS_WV_INIT_${webViewInitError.ifBlank { "FAIL" }}")
            }
        }
    }

    private fun runInWebViewAllowMissing(requestJson: String, timeoutMs: Long): JSONObject? = try {
        runInWebView(requestJson, timeoutMs)
    } catch (e: IllegalStateException) {
        if (e.message?.contains("PRE_MISSING") == true) null else throw e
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

    private fun resolvePlayerMeta(): Pair<String, String> = synchronized(metaLock) {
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
            lastStsSource = "watch"
        } else if (cachedPlayerHash != hash) {
            cachedSignatureTimestamp = 0
            lastStsSource = "none"
        }
        cachedPlayerUrl = fullUrl
        cachedPlayerHash = hash
        cachedPlayerAtMs = now
        return fullUrl to hash
    }

    private fun readPreprocessedFromDisk(hash: String): String {
        val ctx = appContext ?: return ""
        val file = File(ctx.cacheDir, "$CACHE_PREFIX$hash$CACHE_SUFFIX")
        return if (file.isFile && file.length() > 0L) {
            try { file.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
        } else ""
    }

    private fun savePreprocessedToDisk(hash: String, content: String) {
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
        }
    }

    private fun deletePreprocessedFromDisk(hash: String) {
        val ctx = appContext ?: return
        try { File(ctx.cacheDir, "$CACHE_PREFIX$hash$CACHE_SUFFIX").delete() } catch (_: Exception) {}
    }

    private fun readAsset(ctx: Context, path: String): String =
        ctx.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun fetchText(urlString: String): String {
        val pu = URL(urlString)
        val conn = (PhoneInnerTubeResolver.connectionOpener?.invoke(pu) ?: (pu.openConnection() as HttpURLConnection)).apply {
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
