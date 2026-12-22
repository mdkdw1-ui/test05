package com.dsa.test05

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
                if (!pageTitle.isNullOrBlank()) titleText.text = pageTitle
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
            titleText.text = "내 동영상"
            webView.loadUrl(MY_VIDEOS_URL)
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
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val HOME_URL = "https://m.youtube.com/"
        const val MY_VIDEOS_URL = "https://m.youtube.com/feed/you"
        const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2Ffeed%2Fyou"
    }
}
