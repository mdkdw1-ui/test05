package com.dsa.test05

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 앱 안에서 유튜브에 로그인해 내 비공개 영상을 보는 화면입니다.
 * 로그인 세션(쿠키)은 WebView에 저장돼 다음에도 유지됩니다.
 * 구글 로그인이 WebView에서 막히면 유튜브 앱으로 여는 버튼으로 우회할 수 있습니다.
 */
class YouTubeWebActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var titleText: TextView
    private var currentUrl: String = HOME_URL
    private var collectMode: Boolean = false
    private var collectStarted: Boolean = false
    private var collectAttempts: Int = 0
    private var collectFallback: Boolean = false
    // 스크롤하며 모은 영상을 videoId 기준으로 누적합니다 (첫 화면만 가져오던 문제 수정).
    private val collectedById = LinkedHashMap<String, JSONObject>()
    private var collectRounds: Int = 0
    private var noNewRounds: Int = 0
    private val handler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_youtube_web)

        val root = findViewById<View>(R.id.webRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        titleText = findViewById(R.id.webTitle)
        progress = findViewById(R.id.webProgress)
        webView = findViewById(R.id.webView)

        val startUrl = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: HOME_URL
        val startTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "유튜브"
        titleText.text = startTitle
        currentUrl = startUrl
        collectMode = intent.getBooleanExtra(EXTRA_COLLECT, false)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // 기본 WebView UA의 "; wv" 표시는 구글 로그인을 막는 원인이 됩니다.
            userAgentString = userAgentString.replace("; wv", "")
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                // 유튜브/구글 로그인 도메인은 안에서, 그 밖의 앱 링크는 밖으로 보냅니다.
                val host = request.url.host.orEmpty()
                val domains = listOf(
                    "youtube.com", "youtu.be", "google.com", "google.co.kr",
                    "gstatic.com", "googleapis.com", "ytimg.com"
                )
                val inside = domains.any { host == it || host.endsWith(".$it") }
                if (inside) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                currentUrl = url
                CookieManager.getInstance().flush()
                val pageTitle = view.title
                if (!pageTitle.isNullOrBlank() && !collectStarted) titleText.text = pageTitle
                if (collectMode) onCollectPageFinished(url)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }

        findViewById<Button>(R.id.btnWebBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnWebMyVideos).setOnClickListener {
            if (collectMode) {
                collectStarted = false
                collectAttempts = 0
                collectFallback = false
                collectedById.clear()
                collectRounds = 0
                noNewRounds = 0
                startCollect()
            } else {
                titleText.text = "내 동영상"
                webView.loadUrl(MY_VIDEOS_URL)
            }
        }
        findViewById<Button>(R.id.btnWebLogin).setOnClickListener {
            titleText.text = "유튜브 로그인"
            webView.loadUrl(LOGIN_URL)
        }
        findViewById<Button>(R.id.btnWebOpenApp).setOnClickListener { openInYouTubeApp() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState == null) {
            webView.loadUrl(startUrl)
        } else {
            webView.restoreState(savedInstanceState)
        }
    }


    /**
     * 로그인하면 추가할 동영상 목록이 자동으로 뜨게 합니다.
     * 로그인 완료(유튜브 도메인 도달)를 감지하면 유튜브 스튜디오의
     * 내 동영상 목록(비공개·일부공개 포함)으로 이동해 목록을 읽어
     * 메인 화면의 선택창으로 돌려줍니다.
     */
    private fun onCollectPageFinished(url: String) {
        if (!collectStarted) {
            // 아직 구글 로그인 화면이면 기다립니다. 유튜브에 닿으면 로그인 완료로 봅니다.
            if (url.contains("accounts.google.com")) return
            if (url.contains("youtube.com")) startCollect()
            return
        }
        when {
            url.contains("studio.youtube.com/channel/") && !url.contains("/videos") -> {
                val channelId = Regex("/channel/(UC[A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
                if (channelId != null) {
                    webView.loadUrl("https://studio.youtube.com/channel/$channelId/videos/upload")
                }
            }
            url.contains("studio.youtube.com") && url.contains("/videos") -> {
                handler.postDelayed({ scrapeStudio() }, 2500)
            }
            collectFallback && url.contains("youtube.com/feed/you") -> {
                handler.postDelayed({ scrapeFeedYou() }, 2000)
            }
        }
    }

    private fun startCollect() {
        if (collectStarted) return
        collectStarted = true
        collectAttempts = 0
        collectedById.clear()
        collectRounds = 0
        noNewRounds = 0
        titleText.text = "내 동영상 목록 가져오는 중…"
        Toast.makeText(this, "로그인 확인 · 내 동영상 목록을 가져옵니다", Toast.LENGTH_SHORT).show()
        webView.loadUrl(STUDIO_URL)
    }

    private fun scrapeStudio() {
        if (isFinishing || isDestroyed) return
        val js = """
            (function(){
              var out=[]; var seen={};
              var anchors=document.querySelectorAll('a[href*="/video/"]');
              anchors.forEach(function(a){
                var m=a.href.match(/\/video\/([A-Za-z0-9_-]{11})/);
                if(!m || seen[m[1]]) return;
                var row=a.closest('ytcp-video-row')||a.closest('tr')||a.closest('[role="row"]')||a.parentElement;
                var text=row?row.innerText:'';
                var titleEl=row?row.querySelector('#video-title,.video-title,ytcp-video-title'):null;
                var title=titleEl?titleEl.innerText.trim():'';
                if(!title){
                  var lines=text.split('\n').map(function(x){return x.trim();}).filter(function(x){return x.length>1;});
                  title=lines.length?lines[0]:'';
                }
                var visibility='';
                if(/비공개|Private/.test(text)) visibility='비공개';
                else if(/일부공개|Unlisted/.test(text)) visibility='일부공개';
                else if(/공개|Public/.test(text)) visibility='공개';
                seen[m[1]]=1;
                out.push({videoId:m[1],title:title,visibility:visibility,isPrivate:visibility==='비공개'});
              });
              return JSON.stringify(out);
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { raw -> handleScrapeResult(raw, studio = true) }
    }

    private fun scrapeFeedYou() {
        if (isFinishing || isDestroyed) return
        val js = """
            (function(){
              var out=[]; var seen={};
              var anchors=document.querySelectorAll('a[href*="/watch?v="],a[href*="/shorts/"]');
              anchors.forEach(function(a){
                var m=a.href.match(/(?:watch\?v=|shorts\/)([A-Za-z0-9_-]{11})/);
                if(!m || seen[m[1]]) return;
                var title=(a.getAttribute('aria-label')||a.innerText||'').trim().split('\n')[0];
                seen[m[1]]=1;
                out.push({videoId:m[1],title:title,visibility:'',isPrivate:false});
              });
              return JSON.stringify(out.slice(0,100));
            })()
        """.trimIndent()
        webView.evaluateJavascript(js) { raw -> handleScrapeResult(raw, studio = false) }
    }

    private fun handleScrapeResult(raw: String?, studio: Boolean) {
        var json = "[]"
        try {
            val value = JSONTokener(raw ?: "null").nextValue()
            if (value is String) json = value
        } catch (_: Exception) {
        }
        var added = 0
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val videoId = obj.optString("videoId")
                if (videoId.length != 11) continue
                val before = collectedById[videoId]
                // 스튜디오에서 읽은 공개 상태가 더 정확하므로 빈 값으로 덮지 않습니다.
                if (before == null) {
                    collectedById[videoId] = obj
                    added++
                } else if (before.optString("visibility").isBlank() &&
                    obj.optString("visibility").isNotBlank()
                ) {
                    collectedById[videoId] = obj
                }
            }
        } catch (_: Exception) {
        }
        collectRounds++
        if (collectedById.isNotEmpty()) {
            titleText.text = "내 동영상 ${collectedById.size}개 찾는 중…"
            if (added == 0) noNewRounds++ else noNewRounds = 0
            // 새 영상이 더 안 나오거나 충분히 모았으면 끝냅니다.
            if (noNewRounds >= 2 || collectRounds >= 12) {
                val out = JSONArray()
                collectedById.values.forEach { out.put(it) }
                setResult(RESULT_OK, Intent().putExtra(EXTRA_COLLECTED_JSON, out.toString()))
                Toast.makeText(this, "동영상 ${collectedById.size}개를 찾았습니다", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            webView.evaluateJavascript(
                "window.scrollTo(0, Math.max(document.body.scrollHeight, document.documentElement.scrollHeight))",
                null
            )
            handler.postDelayed({ if (studio) scrapeStudio() else scrapeFeedYou() }, 1600)
            return
        }
        collectAttempts++
        if (studio && collectAttempts < 4) {
            webView.evaluateJavascript("window.scrollTo(0, document.body.scrollHeight)", null)
            handler.postDelayed({ scrapeStudio() }, 2000)
        } else if (studio && !collectFallback) {
            // 스튜디오에서 못 읽으면 내 동영상 피드에서라도 목록을 가져옵니다.
            collectFallback = true
            collectAttempts = 0
            collectRounds = 0
            noNewRounds = 0
            webView.loadUrl(MY_VIDEOS_URL)
        } else if (!studio && collectAttempts < 3) {
            webView.evaluateJavascript("window.scrollTo(0, document.body.scrollHeight)", null)
            handler.postDelayed({ scrapeFeedYou() }, 2000)
        } else {
            collectStarted = false
            collectFallback = false
            titleText.text = "내 동영상"
            Toast.makeText(
                this,
                "동영상 목록을 찾지 못했습니다. 로그인 상태를 확인하고 '내 동영상' 버튼을 다시 눌러 주세요",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openInYouTubeApp() {
        val url = currentUrl.ifBlank { HOME_URL }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.google.android.youtube")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                Toast.makeText(this, "열 수 있는 앱이 없습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_COLLECT = "extra_collect"
        const val EXTRA_COLLECTED_JSON = "extra_collected_json"
        const val STUDIO_URL = "https://studio.youtube.com/"
        const val HOME_URL = "https://m.youtube.com/"
        const val MY_VIDEOS_URL = "https://m.youtube.com/feed/you"
        const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2Ffeed%2Fyou"
    }
}
