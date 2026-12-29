package com.dsa.test05

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/**
 * 앱 안에서 유튜브에 로그인해 내 비공개 영상을 보고, 내 동영상 목록을 수집하는 화면입니다.
 * - 로그인 세션(쿠키)은 WebView에 저장돼 다음에도 유지됩니다.
 * - 재생 화면에서는 이어보기 위치를 추적하고, 재생목록(이전/다음)으로 연속 재생할 수 있습니다.
 * - 수집 중에는 수집 개수·이미 등록된 개수와 중지 버튼을 표시합니다.
 */
class YouTubeWebActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var errorPanel: View
    private lateinit var errorText: TextView
    private lateinit var collectPanel: View
    private lateinit var collectStatusText: TextView
    private lateinit var collectSubText: TextView
    private lateinit var playlistBar: View
    private lateinit var playlistIndexText: TextView
    private lateinit var playlistTitleText: TextView
    private lateinit var btnPlaylistPrev: ImageButton
    private lateinit var btnPlaylistNext: ImageButton

    private var currentUrl: String = HOME_URL
    private var startUrl: String = HOME_URL
    private var collectMode: Boolean = false
    private var askOnLogin: Boolean = false
    private var collectStarted: Boolean = false
    private var collectSession: Int = 0
    private var collectAttempts: Int = 0
    private var collectFallback: Boolean = false
    private var askedCollect: Boolean = false
    private var scrapeScheduled: Boolean = false
    private var collectedById = LinkedHashMap<String, JSONObject>()
    private var collectRounds: Int = 0
    private var noNewRounds: Int = 0
    private val existingIds = HashSet<String>()
    private var destroyed: Boolean = false
    private var loginDialogShowing: Boolean = false
    private var errorVisible: Boolean = false
    /** 플레이어 폴백에서 전달받은 1줄 진단 로그(없으면 빈 값 → 진단 버튼 숨김). */
    private var diagnosticsLog: String = ""

    // 전체화면 비디오(WebChromeClient.onShowCustomView) 상태
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenContainer: FrameLayout? = null
    private var savedOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var qualityBoostAttempts: Int = 0

    private val playlistIds = ArrayList<String>()
    private val playlistTitles = ArrayList<String>()
    private var playlistIndex: Int = 0
    private var currentVideoId: String = ""
    private var trackingVideoId: String = ""
    /** v1.51: 숨김·삭제 표시 저장소와 같은 영상에 대한 중복 확인 창 방지. */
    private var deletedStore: DeletedVideoStore? = null
    private var deletedPromptedForId: String = ""
    private var progressPolling: Boolean = false

    private val handler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_youtube_web)
        applySystemBarAppearance()
        deletedStore = DeletedVideoStore(applicationContext)

        val root = findViewById<View>(R.id.webRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        titleText = findViewById(R.id.webTitle)
        subtitleText = findViewById(R.id.webSubtitle)
        progress = findViewById(R.id.webProgress)
        webView = findViewById(R.id.webView)
        errorPanel = findViewById(R.id.webErrorPanel)
        errorText = findViewById(R.id.webErrorText)
        collectPanel = findViewById(R.id.collectPanel)
        collectStatusText = findViewById(R.id.collectStatusText)
        collectSubText = findViewById(R.id.collectSubText)
        playlistBar = findViewById(R.id.playlistBar)
        playlistIndexText = findViewById(R.id.playlistIndexText)
        playlistTitleText = findViewById(R.id.playlistTitleText)
        btnPlaylistPrev = findViewById(R.id.btnPlaylistPrev)
        btnPlaylistNext = findViewById(R.id.btnPlaylistNext)

        diagnosticsLog = intent.getStringExtra(EXTRA_DIAGNOSTICS_LOG).orEmpty().trim()
        val btnWebDiagnostics = findViewById<View>(R.id.btnWebDiagnostics)
        if (diagnosticsLog.isNotBlank()) {
            btnWebDiagnostics.visibility = View.VISIBLE
            btnWebDiagnostics.setOnClickListener { showDiagnosticsDialog() }
        } else {
            btnWebDiagnostics.visibility = View.GONE
        }

        val rawUrl = intent.getStringExtra(EXTRA_URL).orEmpty().trim()
        startUrl = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) {
            rawUrl
        } else HOME_URL
        currentUrl = startUrl
        val startTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "유튜브"
        titleText.text = startTitle
        collectMode = intent.getBooleanExtra(EXTRA_COLLECT, false)
        askOnLogin = intent.getBooleanExtra(EXTRA_ASK_ON_LOGIN, false)

        intent.getStringArrayListExtra(EXTRA_EXISTING_IDS)?.forEach { id ->
            if (YouTubeParser.isValidVideoId(id)) existingIds.add(id)
        }

        val idsExtra = intent.getStringArrayListExtra(EXTRA_PLAYLIST_IDS).orEmpty()
        val titlesExtra = intent.getStringArrayListExtra(EXTRA_PLAYLIST_TITLES).orEmpty()
        for (i in idsExtra.indices) {
            val id = idsExtra[i].trim()
            if (!YouTubeParser.isValidVideoId(id)) continue
            playlistIds.add(id)
            playlistTitles.add(
                titlesExtra.getOrNull(i)?.trim()?.takeIf { it.isNotBlank() } ?: "여행 동영상 $id"
            )
        }
        playlistIndex = intent.getIntExtra(EXTRA_PLAYLIST_INDEX, 0)
            .coerceIn(0, (playlistIds.size - 1).coerceAtLeast(0))
        currentVideoId = YouTubeParser.extractVideoId(startUrl)
            .ifBlank { intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty().trim() }
        if (playlistIds.isNotEmpty()) {
            val idx = playlistIds.indexOf(currentVideoId)
            if (idx >= 0) playlistIndex = idx
        }
        trackingVideoId = if (!collectMode && YouTubeParser.isValidVideoId(currentVideoId)) currentVideoId else ""

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // 기본 WebView UA의 "; wv" 표시는 구글 로그인을 막는 원인이 됩니다.
            userAgentString = userAgentString.replace("; wv", "")
            if (collectMode) {
                // 유튜브 스튜디오는 모바일 UA에서 목록을 제대로 안 보여줍니다.
                userAgentString = DESKTOP_UA
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") {
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
                // 유튜브/구글 도메인은 안에서, 그 밖의 주소는 밖으로 보냅니다.
                val host = uri.host.orEmpty().lowercase(Locale.ROOT)
                val domains = listOf(
                    "youtube.com", "youtu.be", "google.com", "google.co.kr",
                    "gstatic.com", "googleapis.com", "ytimg.com", "googleusercontent.com",
                    "ggpht.com", "googlevideo.com", "youtube-nocookie.com"
                )
                val inside = domains.any { host == it || host.endsWith(".$it") }
                if (inside) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (destroyed) return
                currentUrl = url
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Exception) {
                }
                hideError()
                if (!collectMode) {
                    val pageVideoId = YouTubeParser.extractVideoId(url)
                    if (pageVideoId.isNotBlank()) {
                        currentVideoId = pageVideoId
                        trackingVideoId = pageVideoId
                        val idx = playlistIds.indexOf(pageVideoId)
                        if (idx >= 0) {
                            playlistIndex = idx
                            updatePlaylistUi()
                        }
                        startProgressPolling()
                    }
                    // 깨끗한 재생 화면: 추천·댓글·쇼츠·배너 숨김 + 최고 화질 자동 선택
                    if (isPlaybackPage(url)) {
                        injectCleanMode(0)
                        startQualityBoost()
                        checkDeletedPage(pageVideoId)
                    }
                }
                val pageTitle = view.title
                if (!collectStarted && !pageTitle.isNullOrBlank()) {
                    titleText.text = pageTitle
                }
                updateSubtitle()
                if (collectMode) onCollectPageFinished(url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (destroyed) return
                if (!request.isForMainFrame) return
                showError("인터넷 연결을 확인해 주세요.\n(${error.description})")
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                if (destroyed || collectMode || !request.isForMainFrame) return
                // v1.51: 유튜브 watch 페이지의 404 만 “영상 없음(삭제)” 신호로 봅니다. 403·5xx 는 무시합니다.
                if (DeletedVideoRules.isDeletedHttpStatus(errorResponse.statusCode, request.url?.toString())) {
                    val id = YouTubeParser.extractVideoId(request.url?.toString()).ifBlank { currentVideoId }
                    promptDeletedDialog(id)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (destroyed) return true
                Toast.makeText(
                    this@YouTubeWebActivity,
                    "유튜브 화면이 종료되었습니다. 다시 열어 주세요",
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (destroyed) {
                    callback.onCustomViewHidden()
                    return
                }
                enterFullscreen(view, callback)
            }

            override fun onHideCustomView() {
                if (destroyed) return
                exitFullscreen()
            }
        }

        findViewById<ImageButton>(R.id.btnWebBack).setOnClickListener { finish() }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnWebMyVideos).setOnClickListener {
            if (collectMode) {
                if (collectStarted) {
                    Toast.makeText(
                        this@YouTubeWebActivity,
                        "이미 수집 중입니다. 진행 패널의 '중지'를 눌러 주세요",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    askedCollect = true
                    collectAttempts = 0
                    collectFallback = false
                    collectedById.clear()
                    collectRounds = 0
                    noNewRounds = 0
                    startCollect()
                }
            } else {
                titleText.text = "내 동영상"
                hideError()
                webView.loadUrl(MY_VIDEOS_URL)
            }
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnWebLogin).setOnClickListener {
            titleText.text = "유튜브 로그인"
            hideError()
            webView.loadUrl(LOGIN_URL)
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnWebOpenApp).setOnClickListener {
            openInYouTubeApp()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStopCollect).setOnClickListener {
            stopCollectAndReturn()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnWebRetry).setOnClickListener {
            retryLoad()
        }
        btnPlaylistPrev.setOnClickListener { navigatePlaylist(-1) }
        btnPlaylistNext.setOnClickListener { navigatePlaylist(1) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 전체화면 비디오가 떠 있으면 먼저 전체화면을 해제합니다.
                if (fullscreenView != null) {
                    exitFullscreen()
                    return
                }
                if (collectStarted) {
                    AlertDialog.Builder(this@YouTubeWebActivity)
                        .setTitle("수집 중지")
                        .setMessage("내 동영상 수집을 중지하고 나갈까요?")
                        .setPositiveButton("중지하고 나가기") { _, _ ->
                            collectSession++
                            collectStarted = false
                            finish()
                        }
                        .setNegativeButton("계속 수집", null)
                        .show()
                    return
                }
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        updatePlaylistUi()
        updateSubtitle()

        if (savedInstanceState == null) {
            var initialUrl = startUrl
            var resumePos = 0L
            if (!collectMode && YouTubeParser.isValidVideoId(currentVideoId)) {
                val withResume = buildWatchUrlWithResume(startUrl, currentVideoId)
                initialUrl = withResume.first
                resumePos = withResume.second
            }
            webView.loadUrl(initialUrl)
            if (resumePos > 0L) {
                Toast.makeText(
                    this, "이어보기 ${formatDuration(resumePos)}부터 재생합니다", Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            currentUrl = savedInstanceState.getString("current_url", startUrl) ?: startUrl
            val restored = try {
                webView.restoreState(savedInstanceState)
            } catch (_: Exception) {
                null
            }
            if (restored == null) webView.loadUrl(startUrl)
        }
    }

    /** 플레이어 단계에서 넘어온 진단 로그를 1탭으로 확인·복사합니다(쿠키·토큰·URL 없음). */
    private fun showDiagnosticsDialog() {
        val log = diagnosticsLog.ifBlank { "진단 정보가 없습니다" }
        PlaybackDebugLogUi.showDialog(this, log)
    }

    private fun applySystemBarAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
    }

    // ---------------------------------------------------------------- 전체화면 비디오

    /** 유튜브 웹 플레이어의 전체화면 비디오 뷰를 화면 전체 컨테이너에 올리고 가로·몰입 모드로 전환합니다. */
    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) {
            callback.onCustomViewHidden()
            return
        }
        fullscreenView = view
        fullscreenCallback = callback
        savedOrientation = requestedOrientation
        val content = findViewById<ViewGroup>(android.R.id.content)
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        try {
            (view.parent as? ViewGroup)?.removeView(view)
            container.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            content.addView(container)
        } catch (_: Exception) {
        }
        fullscreenContainer = container
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /** 전체화면 비디오 뷰를 제거하고 원래 화면·방향·시스템 바로 돌립니다. */
    private fun exitFullscreen() {
        val container = fullscreenContainer
        val view = fullscreenView
        fullscreenView = null
        fullscreenContainer = null
        try {
            if (view != null && view.parent === container) container?.removeView(view)
            (container?.parent as? ViewGroup)?.removeView(container)
        } catch (_: Exception) {
        }
        val callback = fullscreenCallback
        fullscreenCallback = null
        try {
            callback?.onCustomViewHidden()
        } catch (_: Exception) {
        }
        requestedOrientation = savedOrientation
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
        applySystemBarAppearance()
    }

    // ---------------------------------------------------------------- 깨끗한 재생 모드

    private fun isPlaybackPage(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains("youtube.com/watch") ||
            lower.contains("youtube.com/shorts/") ||
            lower.contains("youtube.com/live/")
    }

    // ---------------------------------------------------------------- v1.51 삭제된 영상 감지

    /**
     * 웹 재생 페이지가 뜬 뒤 `ytInitialPlayerResponse.playabilityStatus` 를 읽어
     * 유튜브에서 삭제된 영상(ERROR + 삭제 사유)인지 확인합니다. 일시적 오류·비공개·지역 제한은 무시합니다.
     */
    private fun checkDeletedPage(videoId: String) {
        if (destroyed || collectMode) return
        val id = videoId.trim().ifBlank { currentVideoId }
        if (id.isBlank() || id == deletedPromptedForId) return
        handler.postDelayed({
            if (destroyed || collectMode) return@postDelayed
            try {
                webView.evaluateJavascript(PLAYER_STATUS_JS) { raw ->
                    if (destroyed || collectMode) return@evaluateJavascript
                    val json = parseEvaluatedJsonString(raw) ?: return@evaluateJavascript
                    if (!json.optBoolean("found", false)) return@evaluateJavascript
                    val status = json.optString("status", "")
                    val reason = json.optString("reason", "")
                    if (DeletedVideoRules.isDeletedPlayerStatus(status, reason)) {
                        promptDeletedDialog(id)
                    }
                }
            } catch (_: Exception) {
            }
        }, 1200L)
    }

    private fun parseEvaluatedJsonString(raw: String?): JSONObject? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return null
        return try {
            val first = JSONTokener(text).nextValue()
            val value = if (first is String) first else text
            JSONObject(value)
        } catch (_: Exception) {
            null
        }
    }

    /** v1.51: “유튜브에서 삭제된 영상입니다. 앱에서도 안 뜨게 할까요?” 확인 창(숨기기 / 유지). */
    private fun promptDeletedDialog(videoId: String) {
        if (destroyed || isFinishing) return
        val id = videoId.trim().ifBlank { currentVideoId }
        if (!YouTubeParser.isValidVideoId(id) || id == deletedPromptedForId) return
        deletedPromptedForId = id
        val store = deletedStore ?: DeletedVideoStore(applicationContext).also { deletedStore = it }
        store.markDeleted(id)
        AlertDialog.Builder(this)
            .setTitle("삭제된 영상")
            .setMessage("유튜브에서 삭제된 영상입니다. 앱에서도 안 뜨게 할까요?")
            .setPositiveButton("숨기기") { _, _ ->
                store.hide(id)
                toast("앱 목록에서 숨겼습니다")
                if (!isFinishing) finish()
            }
            .setNegativeButton("유지") { _, _ ->
                toast("앱 목록에 '삭제된 영상'으로 표시했습니다")
            }
            .show()
    }

    /**
     * 추천 동영상·관련 동영상·쇼츠·댓글·상단 바·하단 내비게이션·플레이어 추천 카드를 CSS 로 숨깁니다.
     * 페이지 전환이 늦게 반영될 수 있어 몇 회 반복 주입합니다.
     */
    private fun injectCleanMode(attempt: Int) {
        if (destroyed || collectMode) return
        if (!isPlaybackPage(currentUrl)) return
        try {
            webView.evaluateJavascript(CLEAN_MODE_JS, null)
        } catch (_: Exception) {
        }
        if (attempt < CLEAN_MODE_INJECTIONS - 1) {
            val session = collectSession
            handler.postDelayed({
                if (destroyed || collectMode || session != collectSession) return@postDelayed
                injectCleanMode(attempt + 1)
            }, 1400L)
        }
    }

    /** 재생이 시작되면 유튜브 플레이어에 최고 화질을 몇 차례 요청합니다(실패해도 조용히 무시). */
    private fun startQualityBoost() {
        if (destroyed || collectMode) return
        qualityBoostAttempts = 0
        handler.removeCallbacks(qualityBoostRunnable)
        handler.postDelayed(qualityBoostRunnable, 1200L)
    }

    private val qualityBoostRunnable = object : Runnable {
        override fun run() {
            if (destroyed || collectMode) return
            if (!isPlaybackPage(currentUrl)) return
            if (qualityBoostAttempts >= QUALITY_BOOST_MAX_ATTEMPTS) return
            qualityBoostAttempts++
            try {
                webView.evaluateJavascript(QUALITY_BOOST_JS, null)
            } catch (_: Exception) {
            }
            if (qualityBoostAttempts < QUALITY_BOOST_MAX_ATTEMPTS) {
                handler.postDelayed(this, 1500L)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        // 전체화면 비디오 중에는 방향이 바뀌어도 시스템 바를 다시 숨깁니다.
        if (fullscreenView != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60
        val s = totalSec % 60
        val h = m / 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m % 60, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun isLoggedIn(): Boolean = YouTubeUtils.isLoggedIn()

    private fun updateSubtitle() {
        val logged = isLoggedIn()
        subtitleText.text = when {
            collectStarted -> "내 동영상 수집 중 · ${if (logged) "로그인됨" else "로그인 필요"}"
            playlistIds.size > 1 && currentVideoId.isNotBlank() ->
                "재생목록 ${playlistIndex + 1}/${playlistIds.size} · ${if (logged) "로그인됨" else "로그인 전"}"
            else -> if (logged) "YouTube 로그인됨 · 비공개 재생 가능" else "YouTube 로그인 전"
        }
    }

    private fun updatePlaylistUi() {
        val show = playlistIds.size > 1
        playlistBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        playlistIndexText.text = "${playlistIndex + 1} / ${playlistIds.size}"
        playlistTitleText.text = playlistTitles.getOrElse(playlistIndex) { "" }
        val canPrev = playlistIndex > 0
        val canNext = playlistIndex < playlistIds.size - 1
        btnPlaylistPrev.isEnabled = canPrev
        btnPlaylistPrev.alpha = if (canPrev) 1f else 0.35f
        btnPlaylistNext.isEnabled = canNext
        btnPlaylistNext.alpha = if (canNext) 1f else 0.35f
    }

    private fun navigatePlaylist(delta: Int) {
        if (playlistIds.isEmpty()) return
        val newIndex = playlistIndex + delta
        if (newIndex !in playlistIds.indices) {
            toast(if (delta > 0) "마지막 영상입니다" else "첫 번째 영상입니다")
            return
        }
        playlistIndex = newIndex
        val id = playlistIds[newIndex]
        val title = playlistTitles.getOrElse(newIndex) { "여행 동영상 $id" }
        currentVideoId = id
        trackingVideoId = if (!collectMode) id else ""
        titleText.text = title
        updatePlaylistUi()
        updateSubtitle()
        hideError()
        val (url, resumePos) = buildWatchUrlWithResume(YouTubeParser.canonicalWatchUrl(id), id)
        if (resumePos > 0L) {
            toast("이어보기 ${formatDuration(resumePos)}부터 재생합니다")
        }
        webView.loadUrl(url)
        startProgressPolling()
    }

    /** 저장된 이어보기 위치가 있으면 watch URL에 t=초 를 붙여 돌려줍니다. */
    private fun buildWatchUrlWithResume(fallbackUrl: String, videoId: String): Pair<String, Long> {
        val base = YouTubeParser.watchUrl(videoId, fallbackUrl).ifBlank { HOME_URL }
        val p = PlaybackStore.get(this, videoId) ?: return base to 0L
        if (p.durationMs <= 0L) return base to 0L
        if (p.positionMs < 5_000L || p.positionMs >= (p.durationMs * 0.95).toLong()) return base to 0L
        val cleaned = Regex("([?&])t=[^&]*").replace(base, "\$1")
            .replace(Regex("[?&]$"), "")
        val sep = if (cleaned.contains('?')) "&" else "?"
        return "$cleaned${sep}t=${p.positionMs / 1000L}s" to p.positionMs
    }

    // ---------------------------------------------------------------- 오류/재시도

    private fun showError(message: String) {
        errorVisible = true
        errorText.text = message
        errorPanel.visibility = View.VISIBLE
        progress.visibility = View.GONE
    }

    private fun hideError() {
        if (errorVisible) {
            errorVisible = false
            errorPanel.visibility = View.GONE
        }
    }

    private fun retryLoad() {
        hideError()
        val target = if (currentUrl.startsWith("http://", true) || currentUrl.startsWith("https://", true)) {
            currentUrl
        } else startUrl
        webView.loadUrl(target)
    }

    // ---------------------------------------------------------------- 내 동영상 수집

    private fun onCollectPageFinished(url: String) {
        if (destroyed) return
        if (!collectStarted) {
            if (url.contains("accounts.google.com")) return
            if (!url.contains("youtube.com")) return
            if (!isLoggedIn()) {
                titleText.text = "유튜브 로그인"
                updateSubtitle()
                webView.loadUrl(LOGIN_URL)
                return
            }
            if (askOnLogin && !askedCollect) {
                askedCollect = true
                if (loginDialogShowing) return
                loginDialogShowing = true
                AlertDialog.Builder(this)
                    .setTitle("내 동영상 가져오기")
                    .setMessage("로그인된 유튜브 계정의 내 동영상 목록(비공개·일부공개 포함)을 가져올까요?")
                    .setPositiveButton("가져오기") { _, _ ->
                        loginDialogShowing = false
                        startCollect()
                    }
                    .setNegativeButton("아니요") { _, _ ->
                        loginDialogShowing = false
                        titleText.text = "내 동영상"
                        Toast.makeText(
                            this,
                            "상단 '내 동영상' 버튼으로 언제든 가져올 수 있습니다",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    .setOnCancelListener { loginDialogShowing = false }
                    .setCancelable(false)
                    .show()
                return
            }
            startCollect()
            return
        }
        if (url.contains("accounts.google.com")) {
            updateSubtitle()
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
                scheduleScrape(studio = true, delayMs = 3500)
            }
            collectFallback && url.contains("youtube.com/feed/you") -> {
                scheduleScrape(studio = false, delayMs = 3000)
            }
        }
    }

    private fun scheduleScrape(studio: Boolean, delayMs: Long) {
        if (scrapeScheduled || destroyed) return
        scrapeScheduled = true
        val session = collectSession
        handler.postDelayed({
            scrapeScheduled = false
            if (destroyed || session != collectSession || !collectStarted) return@postDelayed
            if (studio) scrapeStudio(session) else scrapeFeedYou(session)
        }, delayMs)
    }

    private fun startCollect() {
        if (destroyed) return
        if (collectStarted) {
            toast("이미 내 동영상을 수집하고 있습니다")
            return
        }
        if (!isLoggedIn()) {
            titleText.text = "유튜브 로그인"
            updateSubtitle()
            toast("먼저 유튜브에 로그인해 주세요")
            webView.loadUrl(LOGIN_URL)
            return
        }
        collectStarted = true
        collectSession++
        collectAttempts = 0
        collectRounds = 0
        noNewRounds = 0
        collectFallback = false
        scrapeScheduled = false
        collectedById.clear()
        titleText.text = "내 동영상 목록 가져오는 중…"
        collectPanel.visibility = View.VISIBLE
        updateCollectPanel()
        updateSubtitle()
        hideError()
        webView.loadUrl(STUDIO_URL)
        Toast.makeText(this, "로그인 확인 · 내 동영상 목록을 가져옵니다", Toast.LENGTH_SHORT).show()
    }

    private fun updateCollectPanel() {
        if (!collectStarted) {
            collectPanel.visibility = View.GONE
            return
        }
        collectPanel.visibility = View.VISIBLE
        val total = collectedById.size
        val existingCount = collectedById.keys.count { it in existingIds }
        val newCount = total - existingCount
        collectStatusText.text = if (total == 0) "내 동영상 목록 확인 중…" else "내 동영상 ${total}개 수집 중…"
        collectSubText.text = "새 영상 ${newCount}개 · 이미 등록 ${existingCount}개 제외"
    }

    private fun scrapeStudio(session: Int) {
        if (destroyed || isFinishing || isDestroyed || session != collectSession || !collectStarted) return
        val js = """
            (function(){
              var out=[]; var seen={};
              function imgUrl(im){
                if(!im) return '';
                var src=im.currentSrc||im.src||im.getAttribute('src')||im.getAttribute('data-src')||im.getAttribute('data-thumb')||'';
                if(!src && im.getAttribute('srcset')){
                  src=(im.getAttribute('srcset')||'').split(',')[0].trim().split(' ')[0];
                }
                src=(src||'').trim();
                if(src.indexOf('//')===0) src='https:'+src;
                if(!/^https?:\/\//i.test(src)) return '';
                if(!/\/vi(?:_webp)?\//.test(src)) return '';
                return src;
              }
              function pickImg(el){
                if(!el) return '';
                if(el.tagName==='IMG'){ var own=imgUrl(el); if(own) return own; }
                var imgs=el.querySelectorAll('img');
                for(var i=0;i<imgs.length;i++){
                  var u=imgUrl(imgs[i]);
                  if(u) return u;
                }
                return '';
              }
              var imgMap={};
              document.querySelectorAll('img').forEach(function(im){
                var u=imgUrl(im);
                if(!u) return;
                var mm=u.match(/\/vi(?:_webp)?\/([A-Za-z0-9_-]{11})\//);
                if(mm && !imgMap[mm[1]]) imgMap[mm[1]]=u;
              });
              var anchors=document.querySelectorAll('a[href*="/video/"]');
              anchors.forEach(function(a){
                var m=a.href.match(/\/video\/([A-Za-z0-9_-]{11})/);
                if(!m || seen[m[1]]) return;
                var row=a.closest('ytcp-video-row')||a.closest('tr')||a.closest('[role="row"]')||a.parentElement;
                var thumbnailUrl=pickImg(row)||pickImg(a)||imgMap[m[1]]||'';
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
                out.push({videoId:m[1],title:title,visibility:visibility,isPrivate:visibility==='비공개',thumbnailUrl:thumbnailUrl});
              });
              if(out.length===0){
                var html=document.documentElement.innerHTML;
                var re=/"videoId":"([A-Za-z0-9_-]{11})"/g; var mm;
                while((mm=re.exec(html))!==null){
                  if(seen[mm[1]]) continue; seen[mm[1]]=1;
                  out.push({videoId:mm[1],title:'',visibility:'',isPrivate:false,thumbnailUrl:imgMap[mm[1]]||''});
                }
              }
              out.forEach(function(o){ if(!o.thumbnailUrl && imgMap[o.videoId]) o.thumbnailUrl=imgMap[o.videoId]; });
              return JSON.stringify(out);
            })()
        """.trimIndent()
        try {
            webView.evaluateJavascript(js) { raw ->
                if (!destroyed && session == collectSession && collectStarted) {
                    handleScrapeResult(raw, studio = true, session = session)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun scrapeFeedYou(session: Int) {
        if (destroyed || isFinishing || isDestroyed || session != collectSession || !collectStarted) return
        val js = """
            (function(){
              var out=[]; var seen={};
              function imgUrl(im){
                if(!im) return '';
                var src=im.currentSrc||im.src||im.getAttribute('src')||im.getAttribute('data-src')||im.getAttribute('data-thumb')||'';
                if(!src && im.getAttribute('srcset')){
                  src=(im.getAttribute('srcset')||'').split(',')[0].trim().split(' ')[0];
                }
                src=(src||'').trim();
                if(src.indexOf('//')===0) src='https:'+src;
                if(!/^https?:\/\//i.test(src)) return '';
                if(!/\/vi(?:_webp)?\//.test(src)) return '';
                return src;
              }
              function pickImg(el){
                if(!el) return '';
                if(el.tagName==='IMG'){ var own=imgUrl(el); if(own) return own; }
                var imgs=el.querySelectorAll('img');
                for(var i=0;i<imgs.length;i++){
                  var u=imgUrl(imgs[i]);
                  if(u) return u;
                }
                return '';
              }
              var imgMap={};
              document.querySelectorAll('img').forEach(function(im){
                var u=imgUrl(im);
                if(!u) return;
                var mm=u.match(/\/vi(?:_webp)?\/([A-Za-z0-9_-]{11})\//);
                if(mm && !imgMap[mm[1]]) imgMap[mm[1]]=u;
              });
              var anchors=document.querySelectorAll('a[href*="/watch?v="],a[href*="/shorts/"]');
              anchors.forEach(function(a){
                var m=a.href.match(/(?:watch\?v=|shorts\/)([A-Za-z0-9_-]{11})/);
                if(!m || seen[m[1]]) return;
                var row=a.closest('ytd-rich-item-renderer')||a.closest('ytm-rich-item-renderer')||a.closest('ytm-video-with-context-renderer')||a.closest('ytd-video-renderer')||a.parentElement;
                var thumbnailUrl=pickImg(a)||pickImg(row)||imgMap[m[1]]||'';
                var title=(a.getAttribute('aria-label')||a.innerText||'').trim().split('\n')[0];
                seen[m[1]]=1;
                out.push({videoId:m[1],title:title,visibility:'',isPrivate:false,thumbnailUrl:thumbnailUrl});
              });
              out.forEach(function(o){ if(!o.thumbnailUrl && imgMap[o.videoId]) o.thumbnailUrl=imgMap[o.videoId]; });
              return JSON.stringify(out.slice(0,100));
            })()
        """.trimIndent()
        try {
            webView.evaluateJavascript(js) { raw ->
                if (!destroyed && session == collectSession && collectStarted) {
                    handleScrapeResult(raw, studio = false, session = session)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun handleScrapeResult(raw: String?, studio: Boolean, session: Int) {
        if (destroyed || session != collectSession || !collectStarted) return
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
                val videoId = obj.optString("videoId").trim()
                if (!YouTubeParser.isValidVideoId(videoId)) continue
                val before = collectedById[videoId]
                if (before == null) {
                    collectedById[videoId] = obj
                    added++
                } else {
                    // 새로 얻은 제목·공개범위·썸네일(서명 URL은 회차마다 갱신될 수 있음)을 합칩니다.
                    val merged = JSONObject(before.toString())
                    var changed = false
                    val newTitle = obj.optString("title").trim()
                    if (merged.optString("title").isBlank() && newTitle.isNotBlank()) {
                        merged.put("title", newTitle)
                        changed = true
                    }
                    val newVisibility = obj.optString("visibility").trim()
                    if (merged.optString("visibility").isBlank() && newVisibility.isNotBlank()) {
                        merged.put("visibility", newVisibility)
                        merged.put("isPrivate", obj.optBoolean("isPrivate", newVisibility == "비공개"))
                        changed = true
                    }
                    val newThumb = obj.optString("thumbnailUrl").trim()
                    if (newThumb.isNotBlank() && newThumb != merged.optString("thumbnailUrl").trim()) {
                        merged.put("thumbnailUrl", newThumb)
                        changed = true
                    }
                    if (changed) collectedById[videoId] = merged
                }
            }
        } catch (_: Exception) {
        }
        collectRounds++
        updateCollectPanel()

        if (collectedById.isNotEmpty()) {
            if (added == 0) noNewRounds++ else noNewRounds = 0
            if (noNewRounds >= 2 || collectRounds >= 12) {
                deliverCollected()
                return
            }
            scrollDown()
            handler.postDelayed({
                if (destroyed || session != collectSession || !collectStarted) return@postDelayed
                if (studio) scrapeStudio(session) else scrapeFeedYou(session)
            }, 1600)
            return
        }

        collectAttempts++
        when {
            studio && collectAttempts < 6 -> {
                scrollDown()
                handler.postDelayed({
                    if (destroyed || session != collectSession || !collectStarted) return@postDelayed
                    scrapeStudio(session)
                }, 2500)
            }
            studio && !collectFallback -> {
                // 스튜디오에서 못 읽으면 내 동영상 피드에서라도 목록을 가져옵니다.
                collectFallback = true
                collectAttempts = 0
                collectRounds = 0
                noNewRounds = 0
                webView.loadUrl(MY_VIDEOS_URL)
            }
            !studio && collectAttempts < 3 -> {
                scrollDown()
                scheduleScrape(studio = false, delayMs = 3000)
            }
            else -> collectFailed()
        }
    }

    private fun scrollDown() {
        if (destroyed) return
        try {
            webView.evaluateJavascript(
                "(function(){window.scrollTo(0,999999);document.querySelectorAll('*').forEach(function(e){if(e.scrollHeight>e.clientHeight+50)e.scrollTop=e.scrollHeight;});})()",
                null
            )
        } catch (_: Exception) {
        }
    }

    private fun buildCollectedJson(): JSONArray {
        val out = JSONArray()
        collectedById.values.forEach { out.put(it) }
        return out
    }

    private fun deliverCollected() {
        if (!collectStarted) return
        val out = buildCollectedJson()
        collectSession++
        collectStarted = false
        collectFallback = false
        scrapeScheduled = false
        collectPanel.visibility = View.GONE
        updateSubtitle()
        if (out.length() == 0) {
            collectFailed()
            return
        }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COLLECTED_JSON, out.toString()))
        Toast.makeText(this, "동영상 ${out.length()}개를 찾았습니다", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun stopCollectAndReturn() {
        if (!collectStarted) return
        val out = buildCollectedJson()
        collectSession++
        collectStarted = false
        collectFallback = false
        scrapeScheduled = false
        collectPanel.visibility = View.GONE
        titleText.text = "내 동영상"
        updateSubtitle()
        if (out.length() > 0) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_COLLECTED_JSON, out.toString()))
            Toast.makeText(this, "동영상 ${out.length()}개를 가져왔습니다", Toast.LENGTH_SHORT).show()
            finish()
        } else {
            Toast.makeText(this, "수집을 중지했습니다", Toast.LENGTH_SHORT).show()
        }
    }

    private fun collectFailed() {
        collectSession++
        collectStarted = false
        collectFallback = false
        scrapeScheduled = false
        collectPanel.visibility = View.GONE
        titleText.text = "내 동영상"
        updateSubtitle()
        if (destroyed || isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("동영상을 가져오지 못했습니다")
            .setMessage("로그인 상태와 인터넷 연결을 확인한 뒤 다시 시도해 주세요.")
            .setPositiveButton("다시 시도") { _, _ ->
                askedCollect = true
                startCollect()
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    // ---------------------------------------------------------------- 재생 위치 추적

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (destroyed || !progressPolling) return
            captureProgress()
            handler.postDelayed(this, 2500L)
        }
    }

    private fun startProgressPolling() {
        if (collectMode || progressPolling || destroyed) return
        progressPolling = true
        handler.removeCallbacks(progressRunnable)
        handler.postDelayed(progressRunnable, 2500L)
    }

    private fun stopProgressPolling() {
        progressPolling = false
        handler.removeCallbacks(progressRunnable)
    }

    private fun captureProgress() {
        if (destroyed || collectMode) return
        val videoId = trackingVideoId
        if (!YouTubeParser.isValidVideoId(videoId)) return
        try {
            webView.evaluateJavascript(
                "(function(){var v=document.querySelector('video');if(!v||!isFinite(v.currentTime))return '';return JSON.stringify({t:Math.round(v.currentTime*1000),d:Math.round((v.duration||0)*1000),e:!!v.ended});})()"
            ) { raw ->
                if (destroyed || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                try {
                    val unwrapped = JSONTokener(raw).nextValue()
                    val jsonStr = when (unwrapped) {
                        is String -> unwrapped
                        is JSONObject -> unwrapped.toString()
                        else -> return@evaluateJavascript
                    }
                    if (jsonStr.isBlank()) return@evaluateJavascript
                    val obj = JSONObject(jsonStr)
                    val t = obj.optLong("t", -1L)
                    val d = obj.optLong("d", 0L)
                    val ended = obj.optBoolean("e", false)
                    if (t >= 0L && d > 0L) {
                        val urlId = YouTubeParser.extractVideoId(currentUrl)
                        if (urlId.isBlank() || urlId == videoId) {
                            PlaybackStore.record(this@YouTubeWebActivity, videoId, t, d, ended)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun openInYouTubeApp() {
        val raw = currentUrl
        val uri = try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
        val scheme = uri?.scheme.orEmpty().lowercase(Locale.ROOT)
        val safeUri = if ((scheme == "http" || scheme == "https") && uri != null) uri else Uri.parse(HOME_URL)
        try {
            val intent = Intent(Intent.ACTION_VIEW, safeUri).apply {
                setPackage("com.google.android.youtube")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, safeUri))
            } catch (_: Exception) {
                toast("열 수 있는 앱이 없습니다")
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("current_url", currentUrl)
        try {
            webView.saveState(outState)
        } catch (_: Exception) {
        }
    }

    override fun onPause() {
        super.onPause()
        captureProgress()
        stopProgressPolling()
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        if (!collectMode && YouTubeParser.isValidVideoId(trackingVideoId)) {
            startProgressPolling()
        }
        updateSubtitle()
    }

    override fun onDestroy() {
        destroyed = true
        if (fullscreenView != null) {
            try {
                exitFullscreen()
            } catch (_: Exception) {
            }
        }
        handler.removeCallbacksAndMessages(null)
        stopProgressPolling()
        try {
            webView.stopLoading()
            webView.webViewClient = WebViewClient()
            webView.webChromeClient = null
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_COLLECT = "extra_collect"
        const val EXTRA_ASK_ON_LOGIN = "extra_ask_on_login"
        const val EXTRA_EXISTING_IDS = "extra_existing_ids"
        const val EXTRA_COLLECTED_JSON = "extra_collected_json"
        const val EXTRA_VIDEO_ID = "extra_video_id"
        const val EXTRA_PLAYLIST_IDS = "extra_playlist_ids"
        const val EXTRA_PLAYLIST_TITLES = "extra_playlist_titles"
        const val EXTRA_PLAYLIST_INDEX = "extra_playlist_index"
        /** VideoPlayerActivity 가 웹 폴백으로 전환할 때 넘기는 1줄 진단 로그(extra). */
        const val EXTRA_DIAGNOSTICS_LOG = "extra_diagnostics_log"
        const val STUDIO_URL = "https://studio.youtube.com/"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        const val HOME_URL = "https://m.youtube.com/"
        const val MY_VIDEOS_URL = "https://m.youtube.com/feed/you"
        const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2Ffeed%2Fyou"

        private const val CLEAN_MODE_INJECTIONS = 4
        private const val QUALITY_BOOST_MAX_ATTEMPTS = 8

        /** v1.51: watch 페이지의 플레이어 응답에서 상태·사유만 읽어옵니다(URL·쿠키 없음). */
        private val PLAYER_STATUS_JS = """
            (function(){
              try {
                var pr = null;
                try { if (typeof ytInitialPlayerResponse !== 'undefined') pr = ytInitialPlayerResponse; } catch (e0) {}
                if (!pr) { try { pr = window.ytInitialPlayerResponse; } catch (e1) {} }
                if (!pr) return JSON.stringify({found:false});
                var ps = pr.playabilityStatus || {};
                return JSON.stringify({found:true, status: ps.status || '', reason: ps.reason || ''});
              } catch (e) { return JSON.stringify({found:false}); }
            })()
        """.trimIndent()

        /** 재생 모드에서 추천/관련 영상/쇼츠/댓글/배너/하단 내비게이션을 숨기는 CSS 주입. */
        private val CLEAN_MODE_JS = """
            (function(){
              try {
                var id='test05-clean-style';
                if(!document.getElementById(id)){
                  var st=document.createElement('style');
                  st.id=id;
                  st.type='text/css';
                  st.textContent=[
                    'ytd-watch-next-secondary-results-renderer,#secondary,#related,ytd-compact-video-renderer,',
                    'ytd-item-section-renderer,ytd-reel-shelf-renderer,ytd-rich-shelf-renderer,ytd-rich-grid-renderer,',
                    'ytd-watch-flexy #secondary,ytd-watch-flexy ytd-watch-metadata,ytd-watch-flexy #below,',
                    'ytm-item-section-renderer,ytm-compact-video-renderer,ytm-video-with-context-renderer,ytm-reel-shelf-renderer,',
                    'ytm-rich-item-renderer,ytm-rich-section-renderer,ytm-shorts-lockup-view-model,ytm-shorts-lockup-view-model-v2,',
                    'ytd-comments,ytd-comment-thread-renderer,#comments,ytm-comments-entry-point-header-renderer,ytm-comment-thread-renderer,',
                    'ytm-watch-metadata-renderer,ytm-comment-section-renderer,',
                    'ytd-merch-shelf-renderer,ytd-donation-shelf-renderer,ytd-info-panel-content-renderer,',
                    '#masthead-container,ytd-masthead,ytm-mobile-topbar-renderer,ytd-mini-guide-renderer,ytd-guide-renderer,#guide,',
                    'ytm-pivot-bar-renderer,ytm-bottom-navigation-bar,tp-yt-app-header,ytd-app #frosted-glass,',
                    '.ytp-ce-element,.ytp-endscreen-content,.ytp-pause-overlay,.ytp-suggested-action,.ytp-cards-teaser,.ytp-watermark,',
                    '.ytp-autonav-endscreen-upnext-container,.ytp-autonav-endscreen-upnext-header,.ytp-scroll-min,',
                    '#chips-wrapper,ytd-watch-info-text,ytd-video-primary-info-renderer',
                    '{display:none !important;}',
                    'ytd-watch-flexy #columns,ytd-watch-flexy #primary,ytd-watch-flexy #primary-inner{max-width:100% !important;width:100% !important;padding:0 !important;}'
                  ].join('');
                  (document.head||document.documentElement).appendChild(st);
                }
              } catch(e) {}
            })()
        """.trimIndent()

        /** 유튜브 플레이어에 가용 최고 화질(highres > hd2160 > hd1440 > hd1080 > hd720 > ...)을 반복 요청. */
        private val QUALITY_BOOST_JS = """
            (function(){
              try {
                var mp=document.getElementById('movie_player')||document.querySelector('.html5-video-player');
                if(!mp||typeof mp.getAvailableQualityLevels!=='function') return 'no';
                var v=document.querySelector('video');
                if(!v) return 'no';
                var levels=mp.getAvailableQualityLevels();
                if(!levels||!levels.length) return 'no';
                var order=['highres','hd2160','hd1440','hd1080','hd720','large','medium','small','tiny'];
                var best='';
                for(var qi=0;qi<order.length;qi++){ if(levels.indexOf(order[qi])>=0){ best=order[qi]; break; } }
                if(!best) best=levels[0];
                try { if(typeof mp.setPlaybackQualityRange==='function') mp.setPlaybackQualityRange(best,best); } catch(e1){}
                try { if(typeof mp.setPlaybackQuality==='function') mp.setPlaybackQuality(best); } catch(e2){}
                var cur='';
                try { if(typeof mp.getPlaybackQuality==='function') cur=mp.getPlaybackQuality(); } catch(e3){}
                return JSON.stringify({best:cur===best,current:cur});
              } catch(e) { return 'no'; }
            })()
        """.trimIndent()
    }
}
