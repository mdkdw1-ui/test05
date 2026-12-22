package com.dsa.test05

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/**
 * 앱 안에서 내 유튜브 영상(비공개 포함)을 Media3 ExoPlayer 로 깨끗하게 재생합니다.
 *
 * - 숨김 WebView(로그인 쿠키 공유)로 watch 페이지를 열어 `ytInitialPlayerResponse.streamingData` 를 읽고,
 *   [StreamSelector] 가 고른 평문 스트림(adaptive 1080p 비디오 + 오디오 / progressive MP4)을 재생합니다.
 * - 추천·댓글·다른 영상 UI 는 전혀 없고, 오직 내 영상만 검은 전체 화면에 표시됩니다.
 * - 재생이 막히면(로그인 필요·암호화 스트림·403/디코더 오류) 짧게 안내 후 [YouTubeWebActivity] 깨끗한
 *   웹 재생으로 자동 1회 전환합니다([PlayerFallbackPolicy]).
 */
class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var playerRoot: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var controlsRoot: View
    private lateinit var titleText: TextView
    private lateinit var playlistIndexText: TextView
    private lateinit var playlistTitleText: TextView
    private lateinit var btnPlaylistPrev: ImageButton
    private lateinit var btnPlaylistNext: ImageButton
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnCenterPlay: ImageButton
    private lateinit var btnRotate: ImageButton
    private lateinit var btnWebMode: TextView
    private lateinit var btnRewind: TextView
    private lateinit var btnForward: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var btnQuality: TextView
    private lateinit var seekFlashText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var loadingOverlay: View
    private lateinit var loadingText: TextView
    private lateinit var noticeOverlay: View
    private lateinit var noticeText: TextView

    private var player: ExoPlayer? = null
    private var extractWebView: WebView? = null

    private val playlistIds = ArrayList<String>()
    private val playlistTitles = ArrayList<String>()
    private var playlistIndex = 0
    private var currentVideoId = ""
    private var currentTitle = ""

    private var parsedJson: String? = null
    private var currentSelection: StreamSelection? = null
    private var preferHeight: Int? = null

    private val policy = PlayerFallbackPolicy()
    private var fallbackInProgress = false
    private var destroyed = false
    private var userSeeking = false

    // 스트림 추출 상태
    private var extractionAttempt = 0
    private var extractToken = 0
    private var extractPollCount = 0
    private var awaitingExtraction = false
    private var pendingStartMs = 0L

    private var currentSpeed = 1.0f
    private var controlsVisible = true
    private var firstReadyForLoad = false

    private val handler = Handler(Looper.getMainLooper())

    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        setContentView(R.layout.activity_video_player)
        hideSystemBars()

        playerRoot = findViewById(R.id.playerRoot)
        playerView = findViewById(R.id.playerView)
        controlsRoot = findViewById(R.id.controlsRoot)
        titleText = findViewById(R.id.playerTitle)
        playlistIndexText = findViewById(R.id.playlistIndexText)
        playlistTitleText = findViewById(R.id.playlistTitleText)
        btnPlaylistPrev = findViewById(R.id.btnPlaylistPrev)
        btnPlaylistNext = findViewById(R.id.btnPlaylistNext)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnCenterPlay = findViewById(R.id.btnCenterPlay)
        btnRotate = findViewById(R.id.btnRotate)
        btnWebMode = findViewById(R.id.btnWebMode)
        btnRewind = findViewById(R.id.btnRewind)
        btnForward = findViewById(R.id.btnForward)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnQuality = findViewById(R.id.btnQuality)
        seekFlashText = findViewById(R.id.seekFlashText)
        seekBar = findViewById(R.id.playerSeek)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeTotal = findViewById(R.id.timeTotal)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        loadingText = findViewById(R.id.loadingText)
        noticeOverlay = findViewById(R.id.noticeOverlay)
        noticeText = findViewById(R.id.noticeText)

        readIntent()
        setupPlayer()
        setupExtractorWebView()

        btnCenterPlay.visibility = View.GONE
        btnQuality.text = "자동"
        btnSpeed.text = "1.0x"

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val w = playerRoot.width.coerceAtLeast(1)
                when {
                    e.x < w * 0.35f -> seekRelative(-SEEK_STEP_MS)
                    e.x > w * 0.65f -> seekRelative(SEEK_STEP_MS)
                    else -> togglePlayPause()
                }
                return true
            }
        })
        val touchListener = View.OnTouchListener { _, ev ->
            gestureDetector.onTouchEvent(ev)
            true
        }
        playerView.setOnTouchListener(touchListener)
        playerRoot.setOnTouchListener { v, ev ->
            if (v === playerRoot) {
                gestureDetector.onTouchEvent(ev)
                true
            } else {
                false
            }
        }

        findViewById<ImageButton>(R.id.btnPlayerBack).setOnClickListener { finish() }
        btnPlaylistPrev.setOnClickListener { navigatePlaylist(-1) }
        btnPlaylistNext.setOnClickListener { navigatePlaylist(1) }
        btnPlayPause.setOnClickListener { togglePlayPause() }
        btnCenterPlay.setOnClickListener { togglePlayPause() }
        btnRewind.setOnClickListener { seekRelative(-SEEK_STEP_MS) }
        btnForward.setOnClickListener { seekRelative(SEEK_STEP_MS) }
        btnSpeed.setOnClickListener { cycleSpeed() }
        btnQuality.setOnClickListener { showQualityMenu() }
        btnRotate.setOnClickListener { toggleOrientation() }
        btnWebMode.setOnClickListener {
            policy.onManualWebOpened()
            openWebInternal()
        }

        seekBar.max = 1000
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0L) {
                        timeCurrent.text = formatDuration(dur * progress / 1000L)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
                showControls(autoHide = false)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val dur = player?.duration ?: 0L
                if (dur > 0L) {
                    player?.seekTo(dur * (seekBar?.progress ?: 0).toLong() / 1000L)
                }
                scheduleAutoHide()
            }
        })

        if (savedInstanceState == null) {
            loadCurrentVideo()
        } else {
            playlistIndex = savedInstanceState.getInt(STATE_INDEX, playlistIndex)
                .coerceIn(0, (playlistIds.size - 1).coerceAtLeast(0))
            loadCurrentVideo()
        }
    }

    private fun readIntent() {
        val idsExtra = intent.getStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_IDS).orEmpty()
        val titlesExtra = intent.getStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_TITLES).orEmpty()
        for (i in idsExtra.indices) {
            val id = idsExtra[i].trim()
            if (!YouTubeParser.isValidVideoId(id)) continue
            playlistIds.add(id)
            playlistTitles.add(
                titlesExtra.getOrNull(i)?.trim()?.takeIf { it.isNotBlank() } ?: "여행 동영상 $id"
            )
        }
        val url = intent.getStringExtra(YouTubeWebActivity.EXTRA_URL).orEmpty().trim()
        currentVideoId = YouTubeParser.extractVideoId(url)
            .ifBlank { intent.getStringExtra(YouTubeWebActivity.EXTRA_VIDEO_ID).orEmpty().trim() }
        val startTitle = intent.getStringExtra(YouTubeWebActivity.EXTRA_TITLE).orEmpty().trim()
        if (playlistIds.isEmpty() && YouTubeParser.isValidVideoId(currentVideoId)) {
            playlistIds.add(currentVideoId)
            playlistTitles.add(startTitle.ifBlank { "여행 동영상 $currentVideoId" })
        }
        playlistIndex = intent.getIntExtra(YouTubeWebActivity.EXTRA_PLAYLIST_INDEX, 0)
            .coerceIn(0, (playlistIds.size - 1).coerceAtLeast(0))
        if (playlistIds.isNotEmpty()) {
            val idx = playlistIds.indexOf(currentVideoId)
            if (idx >= 0) playlistIndex = idx
            currentVideoId = playlistIds.getOrElse(playlistIndex) { currentVideoId }
            currentTitle = playlistTitles.getOrElse(playlistIndex) {
                startTitle.ifBlank { "여행 동영상 $currentVideoId" }
            }
        } else {
            currentTitle = startTitle.ifBlank { "여행 동영상" }
        }
    }

    // ---------------------------------------------------------------- ExoPlayer

    private fun setupPlayer() {
        val exo = ExoPlayer.Builder(this).build().apply {
            playWhenReady = true
            repeatMode = Player.REPEAT_MODE_OFF
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
        }
        player = exo
        playerView.player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (destroyed) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        loadingOverlay.visibility = View.GONE
                        firstReadyForLoad = true
                        updatePlayUi()
                    }
                    Player.STATE_ENDED -> {
                        loadingOverlay.visibility = View.GONE
                        onVideoEnded()
                    }
                    Player.STATE_BUFFERING -> {
                        if (currentSelection == null) {
                            loadingOverlay.visibility = View.VISIBLE
                        }
                        updatePlayUi()
                    }
                    else -> updatePlayUi()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (destroyed) return
                updatePlayUi()
                if (isPlaying) {
                    scheduleAutoHide()
                } else if (player?.playbackState != Player.STATE_ENDED) {
                    showControls(autoHide = false)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (destroyed) return
                triggerFallback(FallbackTrigger.PLAYER_ERROR)
            }
        })

        handler.postDelayed(uiTicker, UI_TICK_MS)
        handler.postDelayed(progressSaver, PROGRESS_SAVE_MS)
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            if (destroyed) return
            updateSeekUi()
            handler.postDelayed(this, UI_TICK_MS)
        }
    }

    private val progressSaver = object : Runnable {
        override fun run() {
            if (destroyed) return
            saveProgressNow()
            handler.postDelayed(this, PROGRESS_SAVE_MS)
        }
    }

    private fun updateSeekUi() {
        val p = player ?: return
        val dur = try {
            p.duration
        } catch (_: Exception) {
            0L
        }
        val pos = try {
            p.currentPosition
        } catch (_: Exception) {
            0L
        }
        if (dur > 0L) {
            timeTotal.text = formatDuration(dur)
            if (!userSeeking) {
                val frac = ((pos.toDouble() / dur.toDouble()) * 1000.0).toInt().coerceIn(0, 1000)
                seekBar.progress = frac
                timeCurrent.text = formatDuration(pos)
            }
        } else {
            timeTotal.text = "--:--"
            if (!userSeeking) timeCurrent.text = formatDuration(pos)
        }
    }

    private fun updatePlayUi() {
        val p = player ?: return
        val playing = p.isPlaying
        val ended = p.playbackState == Player.STATE_ENDED
        val iconRes = if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow
        btnPlayPause.setImageResource(iconRes)
        btnCenterPlay.setImageResource(if (ended) R.drawable.ic_play_arrow else iconRes)
        btnCenterPlay.visibility = if (controlsVisible && !playing) View.VISIBLE else View.GONE
    }

    private fun saveProgressNow(forceEnded: Boolean = false) {
        val p = player ?: return
        val vid = currentVideoId
        if (!YouTubeParser.isValidVideoId(vid)) return
        val dur = try {
            p.duration
        } catch (_: Exception) {
            0L
        }
        val pos = try {
            p.currentPosition
        } catch (_: Exception) {
            0L
        }
        if (dur <= 0L || pos < 0L) return
        // 90% 이상 보면 자동으로 시청 완료 처리(ended=true → 저장 위치가 duration).
        val reachedNinety = pos >= (dur * 0.9).toLong()
        PlaybackStore.record(this, vid, pos, dur, ended = forceEnded || reachedNinety)
    }

    private fun resumePositionFor(videoId: String): Long {
        val p = PlaybackStore.get(this, videoId) ?: return 0L
        if (p.durationMs <= 0L) return 0L
        if (p.positionMs < 5_000L || p.positionMs >= (p.durationMs * 0.95).toLong()) return 0L
        return p.positionMs
    }

    // ---------------------------------------------------------------- 스트림 추출

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupExtractorWebView() {
        val wv = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString = PLAYER_UA
            visibility = View.INVISIBLE
            setBackgroundColor(Color.BLACK)
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host.orEmpty().lowercase(Locale.ROOT)
                val allowed = listOf("youtube.com", "googlevideo.com", "google.com", "gstatic.com", "googleapis.com", "ytimg.com")
                return allowed.none { host == it || host.endsWith(".$it") }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (destroyed || !awaitingExtraction) return
                val token = extractToken
                handler.postDelayed({
                    if (!destroyed && token == extractToken && awaitingExtraction) pollExtraction(token)
                }, 450L)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (destroyed || !awaitingExtraction || !request.isForMainFrame) return
                onExtractionAttemptFailed()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (!destroyed && awaitingExtraction) onExtractionAttemptFailed()
                return true
            }
        }
        val lp = FrameLayout.LayoutParams(2, 2)
        playerRoot.addView(wv, lp)
        extractWebView = wv
    }

    private fun loadCurrentVideo() {
        if (destroyed) return
        cancelExtraction()
        currentVideoId = playlistIds.getOrElse(playlistIndex) { currentVideoId }
        currentTitle = playlistTitles.getOrElse(playlistIndex) { currentTitle }
        titleText.text = currentTitle
        updatePlaylistUi()

        parsedJson = null
        currentSelection = null
        firstReadyForLoad = false
        pendingStartMs = resumePositionFor(currentVideoId)
        if (pendingStartMs > 0L) {
            toast("이어보기 ${formatDuration(pendingStartMs)}부터 재생합니다")
        }
        try {
            player?.stop()
            player?.clearMediaItems()
        } catch (_: Exception) {
        }
        btnCenterPlay.visibility = View.GONE
        loadingText.text = "고화질 재생 준비 중…"
        loadingOverlay.visibility = View.VISIBLE
        noticeOverlay.visibility = View.GONE
        showControls(autoHide = false)

        if (!YouTubeParser.isValidVideoId(currentVideoId)) {
            triggerFallback(FallbackTrigger.NO_STREAM)
            return
        }
        startExtraction(0)
    }

    private fun startExtraction(attempt: Int) {
        val wv = extractWebView ?: return
        if (destroyed) return
        extractionAttempt = attempt
        extractToken++
        extractPollCount = 0
        awaitingExtraction = true
        val token = extractToken
        val url = if (attempt == 0) {
            "https://www.youtube.com/watch?v=$currentVideoId"
        } else {
            "https://m.youtube.com/watch?v=$currentVideoId"
        }
        try {
            wv.stopLoading()
            wv.loadUrl(url)
        } catch (_: Exception) {
            onExtractionAttemptFailed()
            return
        }
        handler.postDelayed({
            if (!destroyed && token == extractToken && awaitingExtraction) {
                onExtractionAttemptFailed()
            }
        }, EXTRACTION_TIMEOUT_MS)
    }

    private fun cancelExtraction() {
        awaitingExtraction = false
        extractToken++
        try {
            extractWebView?.stopLoading()
        } catch (_: Exception) {
        }
    }

    private fun pollExtraction(token: Int) {
        val wv = extractWebView ?: return
        if (destroyed || token != extractToken || !awaitingExtraction) return
        try {
            wv.evaluateJavascript(EXTRACT_JS) { raw ->
                if (destroyed || token != extractToken || !awaitingExtraction) return@evaluateJavascript
                val json = unwrapJsString(raw)
                if (json == null) {
                    scheduleNextPoll(token)
                    return@evaluateJavascript
                }
                val parsed = StreamSelector.parse(json)
                if (!parsed.found) {
                    scheduleNextPoll(token)
                    return@evaluateJavascript
                }
                awaitingExtraction = false
                handleExtractedJson(json)
            }
        } catch (_: Exception) {
            scheduleNextPoll(token)
        }
    }

    private fun scheduleNextPoll(token: Int) {
        if (extractPollCount >= MAX_EXTRACT_POLLS) {
            awaitingExtraction = false
            onExtractionAttemptFailed()
            return
        }
        extractPollCount++
        handler.postDelayed({
            if (!destroyed && token == extractToken && awaitingExtraction) pollExtraction(token)
        }, POLL_INTERVAL_MS)
    }

    private fun onExtractionAttemptFailed() {
        if (destroyed) return
        awaitingExtraction = false
        if (PlayerFallbackPolicy.hasMoreExtractionAttempts(extractionAttempt)) {
            startExtraction(extractionAttempt + 1)
        } else {
            triggerFallback(FallbackTrigger.TIMEOUT)
        }
    }

    private fun handleExtractedJson(json: String) {
        if (destroyed) return
        parsedJson = json
        val selection = StreamSelector.select(json, preferHeight)
        when (selection) {
            is StreamSelection.WebFallback -> {
                val retryable = selection.reason == StreamSelector.REASON_NO_PLAIN_URL ||
                    selection.reason == StreamSelector.REASON_NO_STREAMING_DATA
                if (retryable && PlayerFallbackPolicy.hasMoreExtractionAttempts(extractionAttempt)) {
                    startExtraction(extractionAttempt + 1)
                } else {
                    triggerFallback(PlayerFallbackPolicy.triggerForReason(selection.reason))
                }
            }
            else -> applySelection(selection, pendingStartMs, announceResume = true)
        }
    }

    private fun applySelection(selection: StreamSelection, startAtMs: Long, announceResume: Boolean) {
        val exo = player ?: return
        if (destroyed) return
        currentSelection = selection
        loadingText.text = "고화질 재생 준비 중…"
        loadingOverlay.visibility = View.VISIBLE

        val cookie = try {
            CookieManager.getInstance().getCookie("https://www.youtube.com").orEmpty()
        } catch (_: Exception) {
            ""
        }
        val headers = LinkedHashMap<String, String>()
        headers["Referer"] = "https://www.youtube.com/"
        headers["Origin"] = "https://www.youtube.com"
        if (cookie.isNotBlank()) headers["Cookie"] = cookie

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(PLAYER_UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(headers)
        val sourceFactory = DefaultMediaSourceFactory(httpFactory)

        try {
            val source = when (selection) {
                is StreamSelection.Merged -> {
                    val videoItem = MediaItem.Builder()
                        .setUri(selection.videoUrl)
                        .setMediaId(currentVideoId)
                        .build()
                    val audioItem = MediaItem.Builder()
                        .setUri(selection.audioUrl)
                        .setMediaId("${currentVideoId}-audio")
                        .build()
                    MergingMediaSource(
                        sourceFactory.createMediaSource(videoItem),
                        sourceFactory.createMediaSource(audioItem)
                    )
                }
                is StreamSelection.Progressive -> {
                    val item = MediaItem.Builder()
                        .setUri(selection.url)
                        .setMediaId(currentVideoId)
                        .build()
                    sourceFactory.createMediaSource(item)
                }
                is StreamSelection.WebFallback -> return
            }
            exo.setMediaSource(source)
            exo.playbackParameters = PlaybackParameters(currentSpeed)
            exo.prepare()
            if (startAtMs > 0L) {
                exo.seekTo(startAtMs)
                if (announceResume) toast("이어보기 ${formatDuration(startAtMs)}부터 재생합니다")
            }
            exo.playWhenReady = true
            updateQualityChip(selection)
            updatePlayUi()
            stopExtractorPage()
        } catch (_: Exception) {
            triggerFallback(FallbackTrigger.PLAYER_ERROR)
        }
    }

    private fun stopExtractorPage() {
        // 추출이 끝나면 숨김 WebView 의 watch 페이지가 자체 미디어를 더 받지 않게 비웁니다.
        try {
            extractWebView?.stopLoading()
            extractWebView?.loadUrl("about:blank")
        } catch (_: Exception) {
        }
    }

    private fun unwrapJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            when (val value = JSONTokener(raw).nextValue()) {
                is String -> value.takeIf { it.isNotBlank() }
                is JSONObject -> value.toString()
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- 재생 제어

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0L)
            p.play()
            return
        }
        if (p.isPlaying) p.pause() else p.play()
        showControls(autoHide = p.isPlaying)
    }

    private fun seekRelative(deltaMs: Long) {
        val p = player ?: return
        val dur = try {
            p.duration
        } catch (_: Exception) {
            C.TIME_UNSET
        }
        var target = p.currentPosition + deltaMs
        if (target < 0L) target = 0L
        if (dur > 0L && target > dur) target = dur
        try {
            p.seekTo(target)
        } catch (_: Exception) {
        }
        flashSeek(if (deltaMs < 0) "−10초" else "+10초")
        showControls(autoHide = p.isPlaying)
    }

    private fun flashSeek(label: String) {
        seekFlashText.text = label
        seekFlashText.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlashRunnable)
        handler.postDelayed(hideFlashRunnable, 700L)
    }

    private val hideFlashRunnable = Runnable { seekFlashText.visibility = View.GONE }

    private fun cycleSpeed() {
        val idx = speeds.indexOfFirst { kotlin.math.abs(it - currentSpeed) < 0.001f }
        currentSpeed = speeds[(idx + 1).coerceAtLeast(0) % speeds.size]
        if (idx < 0) currentSpeed = speeds[0]
        try {
            player?.playbackParameters = PlaybackParameters(currentSpeed)
        } catch (_: Exception) {
        }
        btnSpeed.text = formatSpeed(currentSpeed)
        showControls(autoHide = player?.isPlaying == true)
    }

    private fun showQualityMenu() {
        val selection = currentSelection
        val options = selection?.qualities.orEmpty()
        val menu = PopupMenu(this, btnQuality)
        menu.menu.add(0, QUALITY_AUTO_ID, 0, "자동 (최고 ${selection?.autoLabel.orEmpty().ifBlank { "화질" }})")
        options.forEachIndexed { index, option ->
            menu.menu.add(0, QUALITY_OPTION_BASE + index, index + 1, option.label)
        }
        menu.setOnMenuItemClickListener { item ->
            val selectionNow = currentSelection
            if (selectionNow == null) return@setOnMenuItemClickListener true
            val json = parsedJson ?: return@setOnMenuItemClickListener true
            val chosenHeight: Int? = if (item.itemId == QUALITY_AUTO_ID) {
                null
            } else {
                options.getOrNull(item.itemId - QUALITY_OPTION_BASE)?.height
            }
            preferHeight = chosenHeight
            val keepPos = try {
                player?.currentPosition ?: 0L
            } catch (_: Exception) {
                0L
            }
            val wasPlaying = player?.playWhenReady ?: true
            val next = StreamSelector.select(json, chosenHeight)
            if (next is StreamSelection.WebFallback) {
                triggerFallback(PlayerFallbackPolicy.triggerForReason(next.reason))
            } else {
                applySelection(next, keepPos, announceResume = false)
                player?.playWhenReady = wasPlaying
            }
            showControls(autoHide = wasPlaying)
            true
        }
        menu.show()
    }

    private fun updateQualityChip(selection: StreamSelection) {
        val text = if (preferHeight == null) "자동" else selection.qualityLabel
        btnQuality.text = text.ifBlank { "자동" }
    }

    private fun navigatePlaylist(delta: Int) {
        if (playlistIds.size <= 1) {
            toast("재생목록에 다른 영상이 없습니다")
            return
        }
        val newIndex = playlistIndex + delta
        if (newIndex !in playlistIds.indices) {
            toast(if (delta > 0) "마지막 영상입니다" else "첫 번째 영상입니다")
            return
        }
        saveProgressNow()
        playlistIndex = newIndex
        loadCurrentVideo()
    }

    private fun onVideoEnded() {
        saveProgressNow(forceEnded = true)
        updatePlayUi()
        if (playlistIndex < playlistIds.size - 1) {
            playlistIndex++
            loadCurrentVideo()
        } else {
            toast("마지막 영상입니다")
            showControls(autoHide = false)
        }
    }

    private fun updatePlaylistUi() {
        val total = playlistIds.size
        playlistIndexText.text = "${playlistIndex + 1} / ${total.coerceAtLeast(1)}"
        playlistTitleText.text = playlistTitles.getOrElse(playlistIndex) { "" }
        val canPrev = playlistIndex > 0
        val canNext = playlistIndex < total - 1
        btnPlaylistPrev.isEnabled = canPrev
        btnPlaylistPrev.alpha = if (canPrev) 1f else 0.3f
        btnPlaylistNext.isEnabled = canNext
        btnPlaylistNext.alpha = if (canNext) 1f else 0.3f
    }

    // ---------------------------------------------------------------- 전체화면/UI

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
    }

    private fun toggleOrientation() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun toggleControls() {
        if (controlsVisible) {
            hideControls()
        } else {
            showControls(autoHide = player?.isPlaying == true)
        }
    }

    private fun showControls(autoHide: Boolean) {
        controlsVisible = true
        controlsRoot.visibility = View.VISIBLE
        updatePlayUi()
        handler.removeCallbacks(autoHideRunnable)
        if (autoHide) handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
    }

    private fun hideControls() {
        controlsVisible = false
        controlsRoot.visibility = View.GONE
        btnCenterPlay.visibility = View.GONE
        handler.removeCallbacks(autoHideRunnable)
    }

    private fun scheduleAutoHide() {
        if (!controlsVisible) return
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
    }

    private val autoHideRunnable = Runnable {
        if (!destroyed && player?.isPlaying == true) hideControls()
    }

    // ---------------------------------------------------------------- 웹 폴백

    private fun triggerFallback(trigger: FallbackTrigger) {
        if (destroyed || fallbackInProgress) return
        if (!policy.onTrigger(trigger)) {
            // 자동 폴백을 이미 쓴 경우: 막힌 화면 대신 안내만 남기고 수동 전환을 유도합니다.
            loadingOverlay.visibility = View.GONE
            noticeText.text = "재생할 수 없습니다. 위의 '웹으로 보기'를 눌러 주세요"
            noticeOverlay.visibility = View.VISIBLE
            return
        }
        fallbackInProgress = true
        cancelExtraction()
        saveProgressNow()
        try {
            player?.pause()
        } catch (_: Exception) {
        }
        loadingOverlay.visibility = View.GONE
        hideControls()
        noticeText.text = policy.messageFor(trigger)
        noticeOverlay.visibility = View.VISIBLE
        handler.postDelayed({
            if (!destroyed) openWebInternal()
        }, FALLBACK_DELAY_MS)
    }

    private fun openWebInternal() {
        if (destroyed || isFinishing) return
        cancelExtraction()
        saveProgressNow()
        val url = YouTubeParser.canonicalWatchUrl(currentVideoId).ifBlank {
            YouTubeWebActivity.HOME_URL
        }
        val intent = Intent(this, YouTubeWebActivity::class.java)
            .putExtra(YouTubeWebActivity.EXTRA_URL, url)
            .putExtra(YouTubeWebActivity.EXTRA_TITLE, currentTitle)
            .putExtra(YouTubeWebActivity.EXTRA_VIDEO_ID, currentVideoId)
            .putExtra(YouTubeWebActivity.EXTRA_PLAYLIST_INDEX, playlistIndex)
            .putExtra(EXTRA_FROM_PLAYER, true)
        if (playlistIds.isNotEmpty()) {
            intent.putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_IDS, ArrayList(playlistIds))
            intent.putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_TITLES, ArrayList(playlistTitles))
        }
        startActivity(intent)
        finish()
    }

    // ---------------------------------------------------------------- 생명주기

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

    private fun formatSpeed(speed: Float): String {
        return if (kotlin.math.abs(speed - speed.toInt()) < 0.001f) {
            String.format(Locale.US, "%.1fx", speed)
        } else {
            String.format(Locale.US, "%sx", speed.toString().trimEnd('0').trimEnd('.'))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_INDEX, playlistIndex)
    }

    override fun onPause() {
        super.onPause()
        saveProgressNow()
    }

    override fun onStop() {
        super.onStop()
        saveProgressNow()
        try {
            player?.pause()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        cancelExtraction()
        saveProgressNow()
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        playerView.player = null
        try {
            extractWebView?.apply {
                stopLoading()
                webViewClient = WebViewClient()
                (parent as? ViewGroup)?.removeView(this)
                removeAllViews()
                destroy()
            }
        } catch (_: Exception) {
        }
        extractWebView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_FROM_PLAYER = "extra_from_player"

        const val PLAYER_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private const val UI_TICK_MS = 500L
        private const val PROGRESS_SAVE_MS = 2500L
        private const val AUTO_HIDE_MS = 3500L
        private const val SEEK_STEP_MS = 10_000L
        private const val EXTRACTION_TIMEOUT_MS = 12_000L
        private const val POLL_INTERVAL_MS = 400L
        private const val MAX_EXTRACT_POLLS = 12
        private const val FALLBACK_DELAY_MS = 800L
        private const val QUALITY_AUTO_ID = 1
        private const val QUALITY_OPTION_BASE = 100
        private const val STATE_INDEX = "state_playlist_index"

        /**
         * watch 페이지에서 ytInitialPlayerResponse 를 읽어 필요한 필드만 압축해 돌려줍니다.
         * window.ytInitialPlayerResponse 가 없으면 페이지 HTML 에서 중괄호를 맞춰가며 추출합니다.
         */
        private val EXTRACT_JS = """
            (function(){
              try {
                var pr = null;
                try { if (typeof ytInitialPlayerResponse !== 'undefined') pr = ytInitialPlayerResponse; } catch (e0) {}
                if (!pr) { try { pr = window.ytInitialPlayerResponse; } catch (e1) {} }
                if (!pr) {
                  var html = document.documentElement ? document.documentElement.innerHTML : '';
                  var idx = html.indexOf('ytInitialPlayerResponse');
                  if (idx >= 0) {
                    var start = html.indexOf('{', idx + 21);
                    if (start >= 0) {
                      var depth = 0, inStr = false, esc = false, end = -1;
                      for (var i = start; i < html.length; i++) {
                        var ch = html.charAt(i);
                        if (inStr) {
                          if (esc) esc = false;
                          else if (ch === '\\') esc = true;
                          else if (ch === '"') inStr = false;
                        } else {
                          if (ch === '"') inStr = true;
                          else if (ch === '{') depth++;
                          else if (ch === '}') { depth--; if (depth === 0) { end = i; break; } }
                        }
                      }
                      if (end > start) {
                        try { pr = JSON.parse(html.substring(start, end + 1)); } catch (e2) { pr = null; }
                      }
                    }
                  }
                }
                if (!pr) return JSON.stringify({found:false});
                var ps = pr.playabilityStatus || {};
                var sd = pr.streamingData || null;
                function compact(f){
                  return {
                    itag: f.itag || 0,
                    url: f.url || '',
                    signatureCipher: f.signatureCipher || '',
                    cipher: f.cipher || '',
                    mimeType: f.mimeType || '',
                    bitrate: f.bitrate || 0,
                    width: f.width || 0,
                    height: f.height || 0,
                    fps: f.fps || 0,
                    qualityLabel: f.qualityLabel || '',
                    audioQuality: f.audioQuality || '',
                    audioSampleRate: f.audioSampleRate || '',
                    contentLength: f.contentLength || '',
                    approxDurationMs: f.approxDurationMs || ''
                  };
                }
                var out = {
                  found: true,
                  status: ps.status || '',
                  reason: ps.reason || '',
                  videoId: (pr.videoDetails || {}).videoId || '',
                  streamingData: sd ? {
                    formats: (sd.formats || []).map(compact),
                    adaptiveFormats: (sd.adaptiveFormats || []).map(compact)
                  } : null
                };
                return JSON.stringify(out);
              } catch (e) {
                return JSON.stringify({found:false, error:String(e)});
              }
            })()
        """.trimIndent()
    }
}
