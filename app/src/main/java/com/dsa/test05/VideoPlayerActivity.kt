package com.dsa.test05

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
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
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import java.net.URL
import java.net.HttpURLConnection
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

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
    private lateinit var loadingSubText: TextView
    private lateinit var noticeOverlay: View
    private lateinit var noticeTitle: TextView
    private lateinit var noticeText: TextView
    private lateinit var noticeHint: TextView
    private lateinit var btnNoticeRetry: TextView
    private lateinit var btnNoticeWeb: TextView
    private lateinit var btnNoticeDiag: TextView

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
    /** v1.47: 현재 PHONE 선택을 해석한 InnerTube 클라이언트(로그 `c=`·재해석 제외용). */
    private var currentPhoneClient: String = ""
    /** v1.48: 영상 로드 세대 — 늦게 도착한 360p→720p 업그레이드를 무시하기 위한 값(loadCurrentVideo 마다 +1). */
    private var loadGeneration = 0
    /** v1.48: 360p fast-start 재생 중 720p 업그레이드 대기 여부(화질 배지 `360p → 720p 준비 중…` 표시용). */
    private var fastStartUpgradePending = false
    /** v1.48: fast-start 재생 시작 시각(업그레이드 ms 계측용). */
    private var fastStartStartedAtMs = 0L

    // Stage 2(HD 스트림 가로채기) 상태
    private val captureLock = Any()
    private var stage2Armed = false
    private var stage2Active = false
    private var stage2Token = 0
    private var stage2Buffer: CapturedStreamBuffer? = null
    private var stage2Stage1: StreamSelection? = null
    private val preCaptured = ArrayList<Pair<String, Map<String, String>>>()
    private val capturedHeaders = LinkedHashMap<String, String>()
    private var diagnostics = PlaybackDiagnostics()
    private val captureCounter = AtomicInteger(0)
    private val webCaptureCounter = AtomicInteger(0)
    private val swCaptureCounter = AtomicInteger(0)
    private val perfCaptureCounter = AtomicInteger(0)
    /** performance resource 경로로 이미 등록한 정규화 URL(중복 집계 방지, 메모리 내부만). */
    private val perfSeenUrls = HashSet<String>()
    private var resourceEntryCount = 0
    private var playerHostToken = "none"
    private var swSupported = false
    private var swClientRegistered = false
    private var lastSourceText = ""
    private var playerErrorRetried = false
    private var stage0PlaybackFailed = false
    private var serverProxyTried = false
    // v1.43: 재생 경로 캐시(netKey|videoId) 상태 — 현재 영상의 네트워크 키와 /private-proxy 사용 여부
    private var routeNetKey = PlaybackRouteRules.NET_OTHER
    private var currentIsProxy = false

    private val policy = PlayerFallbackPolicy()
    private var fallbackInProgress = false
    private var destroyed = false
    /** v1.51: 숨김·삭제 표시 영구 저장소와 “삭제된 영상” 확인 다이얼로그 1회 처리 플래그. */
    private var deletedStore: DeletedVideoStore? = null
    private var deletedHandled = false
    private var userSeeking = false

    // 스트림 추출 상태
    private var extractionAttempt = 0
    private var extractToken = 0
    private var extractPollCount = 0
    private var awaitingExtraction = false
    private var pendingStartMs = 0L

    // Stage 0(서버 yt-dlp /private-resolve) 상태
    private var awaitingStage0 = false
    private var stage0Token = 0

    // Stage -1(폰 직접 인증 InnerTube, 서버 부하 0) 상태
    private var awaitingPhoneIt = false
    private var phoneItToken = 0
    private var phonePlaybackFailed = false
    // v1.43: 초기값을 loadCurrentVideo() 리셋과 같은 false 로 정리(첫 요청은 쿠키 포함으로 일관)
    private var phoneForceNoCookie = false
    private var phoneTriedCookieToggle = false
    private var phoneTriedFreshSts = false
    private var lastPhoneErrorDetail = ""
    private var bgUpgradeToken = 0
    private var bgUpgradeVideoId = ""
    @Volatile private var bgSrvVideoId = ""
    @Volatile private var bgSrvOutcome: ServerResolveOutcome.Success? = null
    @Volatile private var bgSrvInFlightId = ""
    @Volatile private var bgSrvWaiting = false
    /** v1.48: warm 요청을 시작한 로드 세대 — 다른 세대의 늦은 warm 결과를 현재 재생에 적용하지 않습니다. */
    @Volatile private var bgSrvGen = -1

    // 다음 영상 프리페치 상태(백그라운드에서 다음 영상 1개를 미리 해석해 인메모리 캐시에 저장)
    private val prefetchLock = Any()
    private var prefetchInFlightId = ""

    private var currentSpeed = 1.0f
    private var controlsVisible = true
    private var firstReadyForLoad = false
    private var loadStartedAtMs = 0L
    private var startupMeasured = false

    // v1.46: PHONE phoneStable 판정 모니터(선택 1건을 video/audio 가 공유)와 READY 후 3초 재판정 러너블
    @Volatile private var phoneStabilityMonitor: PhoneStabilityMonitor? = null
    private val phoneStableCheckRunnable = Runnable { phoneStabilityMonitor?.check() }
    // v1.46: 영상당 URL 재해석 예산(최대 2회) — loadCurrentVideo 마다 새로 만듭니다.
    @Volatile private var phoneRecoveryBudget: PhoneResolveBudget? = null

    private val handler = Handler(Looper.getMainLooper())

    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EjsWebViewCipherDecipher.init(applicationContext)
        TvHotspotProxyServer.init(applicationContext)
        deletedStore = DeletedVideoStore(applicationContext)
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
        loadingSubText = findViewById(R.id.loadingSubText)
        noticeOverlay = findViewById(R.id.noticeOverlay)
        noticeTitle = findViewById(R.id.noticeTitle)
        noticeText = findViewById(R.id.noticeText)
        noticeHint = findViewById(R.id.noticeHint)
        btnNoticeRetry = findViewById(R.id.btnNoticeRetry)
        btnNoticeWeb = findViewById(R.id.btnNoticeWeb)
        btnNoticeDiag = findViewById(R.id.btnNoticeDiag)

        readIntent()
        setupPlayer()
        // 빠른 첫 프레임: WebView/ServiceWorker 는 Stage 1 진입 시 지연 생성합니다.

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
        btnQuality.setOnLongClickListener {
            showDiagnosticsDialog()
            true
        }
        btnRotate.setOnClickListener { toggleOrientation() }
        btnWebMode.setOnClickListener {
            policy.onManualWebOpened()
            openWebInternal()
        }
        btnWebMode.setOnLongClickListener {
            showDiagnosticsDialog()
            true
        }
        // v1.42: 실패 안내 오버레이에서 바로 다시 시도 / 웹으로 보기 / 진단
        btnNoticeRetry.setOnClickListener { retryCurrentVideo() }
        btnNoticeWeb.setOnClickListener {
            policy.onManualWebOpened()
            openWebInternal()
        }
        btnNoticeDiag.setOnClickListener { showDiagnosticsDialog() }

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
        // v1.20: 스트림 URL 을 받자마자 첫 프레임이 뜨도록 초기 재생 버퍼를 가볍게 조정(myplay 스타일)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                FastStartupRules.MIN_BUFFER_MS,
                FastStartupRules.MAX_BUFFER_MS,
                FastStartupRules.BUFFER_FOR_PLAYBACK_MS,
                FastStartupRules.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
            .apply {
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
            override fun onRenderedFirstFrame() {
                if (destroyed) return
                val ms = if (loadStartedAtMs > 0L) (SystemClock.elapsedRealtime() - loadStartedAtMs).coerceAtLeast(0L) else 0L
                PlaybackDebugLog.add("FRAME", "id=$currentVideoId src=${currentSelection?.source?.name ?: "none"} ms=$ms")
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (destroyed) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        loadingOverlay.visibility = View.GONE
                        if (!startupMeasured && loadStartedAtMs > 0L) {
                            startupMeasured = true
                            val ms = (SystemClock.elapsedRealtime() - loadStartedAtMs).coerceAtLeast(0L)
                            diagnostics = diagnostics.copy(startupMs = ms)
                            PlaybackDebugLog.add("READY", "id=$currentVideoId src=${currentSelection?.source} h=${currentSelection?.height} startupMs=$ms noCookie=$phoneForceNoCookie")
                        }
                        firstReadyForLoad = true
                        // v1.46: phoneStable 은 READY 후 3초 무사고까지 확인한 뒤에만 판정합니다.
                        if (currentSelection?.source == StreamSource.PHONE) {
                            phoneStabilityMonitor?.onReady()
                            handler.removeCallbacks(phoneStableCheckRunnable)
                            handler.postDelayed(
                                phoneStableCheckRunnable,
                                PhoneStableRules.HOLD_AFTER_READY_MS + 50L
                            )
                        }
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
                val code = CapturedStreamRules.sanitizeToken(
                    error.errorCodeName.orEmpty(),
                    CapturedStreamRules.MAX_ERROR_TOKEN_LEN
                ).ifBlank { "PLAYER_ERROR" }
                val sel = currentSelection
                var httpCode = 0
                var failTrack = "unknown"
                var failUrlSummary = ""
                var respCT = ""
                var c: Throwable? = error.cause
                var hops = 0
                while (c != null && hops < 6) {
                    if (c is HttpDataSource.InvalidResponseCodeException) {
                        httpCode = c.responseCode
                        val uriStr = c.dataSpec.uri.toString()
                        failUrlSummary = PlaybackDebugLog.summarizeUrl(uriStr)
                        respCT = c.headerFields["Content-Type"]?.firstOrNull().orEmpty().take(24)
                        failTrack = when (sel) {
                            is StreamSelection.Merged -> when {
                                uriStr == sel.videoUrl -> "video"
                                uriStr == sel.audioUrl -> "audio"
                                else -> "merged_other"
                            }
                            is StreamSelection.Progressive -> "progressive"
                            else -> "other"
                        }
                        break
                    }
                    c = c.cause
                    hops++
                }
                val errTag = if (httpCode > 0) "${code}_$httpCode" else code
                diagnostics = diagnostics.copy(status = "PLAYER_ERROR", error = errTag)
                val metaPart = if (sel?.source == StreamSource.PHONE || sel?.source == StreamSource.PHONE_FAST) EjsWebViewCipherDecipher.lastMetaSummary() else ""
                PlaybackDebugLog.add(
                    "EXO_ERR",
                    "src=${sel?.source} code=$code http=$httpCode track=$failTrack noCookie=$phoneForceNoCookie " +
                        "ct=$respCT $metaPart $failUrlSummary"
                )
                if (httpCode == 403 && sel?.source == StreamSource.PHONE && !phoneTriedCookieToggle) {
                    val probeUri = when (failTrack) {
                        "video" -> (sel as? StreamSelection.Merged)?.videoUrl
                        "audio" -> (sel as? StreamSelection.Merged)?.audioUrl
                        "progressive" -> (sel as? StreamSelection.Progressive)?.url
                        else -> (sel as? StreamSelection.Merged)?.videoUrl ?: (sel as? StreamSelection.Progressive)?.url
                    }
                    if (!probeUri.isNullOrBlank()) {
                        run403ProbeAsync(probeUri, failTrack, readYouTubeCookieHeader(), sel.httpHeaders)
                    }
                }
                if (sel != null && (sel.source == StreamSource.PHONE || sel.source == StreamSource.PHONE_FAST) && !phonePlaybackFailed) {
                    val isFastStart = sel.source == StreamSource.PHONE_FAST
                    // v1.43: 탐색(seek)·후반부 PHONE 403 → phoneStable 즉시 해제 후 SERVER 전환(쿠키 토글/새 STS 재시도 생략)
                    val routeCache = PlaybackRouteCacheProvider.get(this@VideoPlayerActivity)
                    val posBeyond = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                    val hasServerFb = ServerResolverRules.isActive(ServerResolverStore(this@VideoPlayerActivity).load())
                    if (!isFastStart) {
                        val beyondIntro = startupMeasured || firstReadyForLoad || pendingStartMs > 0L || posBeyond > 15_000L
                        if (httpCode == 403 && beyondIntro && routeCache.isPhoneStable(routeNetKey, currentVideoId)) {
                            routeCache.releasePhoneStable(routeNetKey, currentVideoId)
                            PlaybackDebugLog.add("ROUTE", "phone_stable_release id=$currentVideoId reason=phone403 pos=$posBeyond")
                            phoneTriedCookieToggle = true
                            phoneTriedFreshSts = true
                        }
                        if (httpCode == 403 && !phoneTriedCookieToggle && !hasServerFb) {
                            phoneTriedCookieToggle = true
                            phoneForceNoCookie = !phoneForceNoCookie
                            val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                            PlaybackDebugLog.add("RETRY", "phone_cookie_toggle noCookie=$phoneForceNoCookie")
                            applySelection(sel, pos.coerceAtLeast(0L), announceResume = false, showLoading = true)
                            return
                        }
                        if (httpCode == 403 && !phoneTriedFreshSts && !hasServerFb) {
                            phoneTriedFreshSts = true
                            StreamPrefetchCache.invalidate(currentVideoId)
                            EjsWebViewCipherDecipher.forceRefreshMeta()
                            val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                            if (pos > pendingStartMs) pendingStartMs = pos
                            currentSelection = null
                            PlaybackDebugLog.add("RETRY", "phone_fresh_sts")
                            val retryCfg = ServerResolverStore(this@VideoPlayerActivity).load()
                            startPhoneInnerTube(
                                serverConfig = retryCfg,
                                videoId = currentVideoId,
                                preferHeight = null,
                                keepPos = pendingStartMs,
                                restorePlay = true,
                                qualitySwitch = false
                            )
                            return
                        }
                    }
                    // 폰에서 직접 인증해 받은 스트림이 403/오류로 막히면 캐시를 지우고
                    // 기존 서버 Stage 0 → Stage 1 → Stage 2 → 웹 폴백 순서로 한 번 내려갑니다.
                    phonePlaybackFailed = true
                    if (isFastStart) {
                        // v1.48: 360p fast-start 403 폴백 — 내부 복구(재시도·축소·MWEB 회전 재해석)가 모두 끝난 뒤의 최종 폴백입니다.
                        fastStartUpgradePending = false
                        PlaybackDebugLog.add(
                            "PHONE_FAST",
                            FastStartUpgradeRules.fastStartFailLogMessage(
                                currentVideoId, currentPhoneClient, sel.height, httpCode,
                                if (hasServerFb) "server" else "web", posBeyond
                            )
                        )
                    }
                    StreamPrefetchCache.invalidate(currentVideoId)
                    val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                    if (pos > pendingStartMs) pendingStartMs = pos
                    currentSelection = null
                    loadingOverlay.visibility = View.VISIBLE
                    val fallbackCfg = ServerResolverStore(this@VideoPlayerActivity).load()
                    if (ServerResolverRules.isActive(fallbackCfg)) {
                        loadingText.text = "서버 고화질 준비 중…"
                        toast("폰 직접 스트림이 막혀 서버로 다시 준비합니다")
                        startStage0(
                            config = fallbackCfg,
                            videoId = currentVideoId,
                            maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT,
                            keepPos = pendingStartMs,
                            restorePlay = true,
                            qualitySwitch = false
                        )
                    } else {
                        loadingText.text = "웹 세션으로 다시 준비 중…"
                        toast("폰 직접 스트림이 막혀 웹 세션으로 다시 준비합니다")
                        startExtraction(0)
                    }
                    return
                }
                if (sel != null && sel.source == StreamSource.SERVER && !stage0PlaybackFailed) {
                    val routeCache = PlaybackRouteCacheProvider.get(this@VideoPlayerActivity)
                    if (currentIsProxy || serverProxyTried) {
                        // v1.43: /private-proxy 실패 → 해당 netKey|videoId 키 즉시 삭제 + 메모리 10분 차단 → Stage 1
                        routeCache.noteProxyFailed(routeNetKey, currentVideoId)
                        PlaybackDebugLog.add("SRV", "proxy_failed id=$currentVideoId code=$httpCode")
                    } else if (httpCode == 403) {
                        val pCfg = ServerResolverStore(this@VideoPlayerActivity).load()
                        val pBase = ServerResolverRules.normalizeBaseUrl(pCfg.baseUrl)
                        if (pBase != null && pCfg.apiToken.isNotBlank() && ServerResolverRules.isActive(pCfg)) {
                            serverProxyTried = true
                            val proxied = buildProxySelection(sel, pBase, pCfg.apiToken, currentVideoId)
                            if (proxied !== sel) {
                                routeCache.markProxyOnly(routeNetKey, currentVideoId)
                                val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                                PlaybackDebugLog.add("SRV", "proxy_fb id=$currentVideoId")
                                applySelection(proxied, pos.coerceAtLeast(0L), announceResume = false, showLoading = true)
                                return
                            }
                        }
                    }
                    if (httpCode == 403) {
                        markSrv403Skipped(currentVideoId)
                        if (bgSrvVideoId == currentVideoId) bgSrvOutcome = null
                        PlaybackDebugLog.add("SRV", "skip_10m id=$currentVideoId")
                    }
                    stage0PlaybackFailed = true
                    // 실패한 스트림 URL 이 프리페치 캐시에 남아 다음 재생에서 또 쓰이지 않게 지웁니다.
                    StreamPrefetchCache.invalidate(currentVideoId)
                    val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                    if (pos > pendingStartMs) pendingStartMs = pos
                    currentSelection = null
                    loadingText.text = "웹 세션으로 다시 준비 중…"
                    loadingOverlay.visibility = View.VISIBLE
                    toast("서버 스트림이 막혀 웹 세션으로 다시 준비합니다")
                    startExtraction(0)
                    return
                }
                if (code != "ERROR_CODE_IO_BAD_HTTP_STATUS" && !playerErrorRetried && sel != null && sel !is StreamSelection.WebFallback) {
                    // 1회 재시도 전에 진단 정보(status/error)는 이미 보존했습니다.
                    playerErrorRetried = true
                    val pos = try {
                        player?.currentPosition ?: 0L
                    } catch (_: Exception) {
                        0L
                    }
                    applySelection(sel, pos.coerceAtLeast(0L), announceResume = false)
                    return
                }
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
            updateLoadingElapsed()
            handler.postDelayed(this, UI_TICK_MS)
        }
    }

    /** 로딩 오버레이가 오래 떠 있으면 경과 시간을 보여 줍니다(멈춘 것처럼 보이지 않게). */
    private fun updateLoadingElapsed() {
        if (loadingOverlay.visibility != View.VISIBLE) return
        if (loadStartedAtMs <= 0L) return
        val sec = ((SystemClock.elapsedRealtime() - loadStartedAtMs) / 1000L).coerceAtLeast(0L)
        loadingSubText.text = if (sec >= 3L) {
            "… ${sec}초 경과 · 폰 직접 인증 → 서버 → 웹 순서로 시도 중"
        } else {
            "폰 직접 인증 → 서버 → 웹 순서로 시도 중"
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
            // Stage 2에서 유튜브 자체 플레이어가 무음 자동 재생되도록 허용합니다.
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.userAgentString = PLAYER_UA
            // 사용자는 불투명한 loadingOverlay 뒤의 검은 화면만 봅니다. 실제 뷰포트는 전체 화면
            // 크기(match_parent)이고 alpha 0.01f 로 살아 있어 YouTube 플레이어가 720p/1080p
            // HD 요청을 바로 보냅니다(2×2 숨김 WebView 의 자동재생 스로틀링 방지).
            setLayerType(View.LAYER_TYPE_NONE, null)
            alpha = 0.01f
            visibility = View.GONE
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

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                try {
                    val url = request.url?.toString()
                    if (!url.isNullOrBlank() && CapturedStreamRules.isVideoplaybackUrl(url)) {
                        onMediaRequest(url, request.requestHeaders, CaptureOrigin.WEB)
                    }
                } catch (_: Exception) {
                }
                // WebView 자체 재생은 계속 진행시켜 YouTube 플레이어가 더 높은 화질도 요청하게 둡니다.
                return null
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                // 무음 처리: 페이지가 뜨는 순간부터 모든 <video>를 음소거합니다.
                try {
                    view.evaluateJavascript(MUTE_JS, null)
                } catch (_: Exception) {
                }
                updatePageHost(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                try {
                    view.evaluateJavascript(MUTE_JS, null)
                } catch (_: Exception) {
                }
                updatePageHost(url)
                if (destroyed || !awaitingExtraction) return
                val token = extractToken
                handler.postDelayed({
                    if (!destroyed && token == extractToken && awaitingExtraction) pollExtraction(token)
                }, 150L)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (destroyed || !awaitingExtraction || !request.isForMainFrame) return
                onExtractionAttemptFailed()
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                if (destroyed || !awaitingExtraction || !request.isForMainFrame) return
                // v1.51: 유튜브 watch 페이지의 404 만 “영상 없음(삭제)” 신호로 봅니다. 403·5xx 는 기존 대로 재시도합니다.
                if (DeletedVideoRules.isDeletedHttpStatus(errorResponse.statusCode, request.url?.toString())) {
                    awaitingExtraction = false
                    PlaybackDebugLog.add("EXTRACT", "http404 id=$currentVideoId")
                    handleVideoDeleted("web_404")
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (!destroyed && awaitingExtraction) onExtractionAttemptFailed()
                return true
            }
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // playerRoot 의 맨 아래(index 0)에 넣어 playerView·controlsRoot·loadingOverlay 뒤쪽
        // z-order 에 둡니다. loadingOverlay 가 앞을 덮어 사용자는 검은 로딩 화면만 봅니다.
        playerRoot.addView(wv, 0, lp)
        extractWebView = wv
        registerServiceWorkerCapture()
    }

    /** watch 페이지 호스트 토큰(www / m / other)만 진단에 기록합니다(URL·쿼리 없음). */
    private fun updatePageHost(url: String) {
        val token = CapturedStreamRules.pageHostToken(url)
        if (token.isNotEmpty()) {
            diagnostics = diagnostics.copy(pageUrlHost = token)
        }
    }

    /** 숨김 WebView 를 전체 화면 크기·alpha 0.01f 로 살려 YouTube 플레이어가 HD 요청을 보내게 합니다. */
    private fun showExtractorWebView() {
        val wv = extractWebView ?: return
        try {
            wv.setLayerType(View.LAYER_TYPE_NONE, null)
            wv.alpha = 0.01f
            wv.visibility = View.VISIBLE
            wv.onResume()
        } catch (_: Exception) {
        }
    }

    /** 추출이 끝나면 about:blank + onPause() + GONE 으로 내려 백그라운드 부하를 없앱니다. */
    private fun hideExtractorWebView() {
        val wv = extractWebView ?: return
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.onPause()
            wv.visibility = View.GONE
        } catch (_: Exception) {
        }
    }

    /** 숨김 WebView 의 <video> 재생 상태를 진단 필드(videoPlayState)에 반영합니다. */
    private fun refreshVideoPlayState() {
        if (destroyed) return
        val wv = extractWebView ?: return
        try {
            wv.evaluateJavascript(PLAYSTATE_JS) { raw ->
                if (destroyed) return@evaluateJavascript
                // 추출이 끝나 about:blank 로 내린 뒤 늦게 도착한 콜백은 버립니다.
                if (!awaitingExtraction && !stage2Active) return@evaluateJavascript
                val state = CapturedStreamRules.normalizePlayState(unwrapJsString(raw))
                diagnostics = diagnostics.copy(videoPlayState = state)
            }
        } catch (_: Exception) {
        }
    }

    private fun loadCurrentVideo() {
        if (destroyed) return
        cancelExtraction()
        currentVideoId = playlistIds.getOrElse(playlistIndex) { currentVideoId }
        currentTitle = playlistTitles.getOrElse(playlistIndex) { currentTitle }
        titleText.text = currentTitle
        updatePlaylistUi()
        // v1.51: 영상이 바뀌거나 다시 시도하면 “삭제된 영상” 처리 상태를 새로 엽니다.
        deletedHandled = false

        parsedJson = null
        currentSelection = null
        currentPhoneClient = ""
        firstReadyForLoad = false
        loadStartedAtMs = SystemClock.elapsedRealtime()
        startupMeasured = false
        playerErrorRetried = false
        stage0PlaybackFailed = false
        serverProxyTried = false
        currentIsProxy = false
        routeNetKey = AndroidNetKey.current(this)
        phonePlaybackFailed = false
        phoneForceNoCookie = false
        phoneTriedCookieToggle = false
        phoneTriedFreshSts = false
        // v1.46: 영상(또는 수동 다시 시도)마다 URL 재해석 예산을 새로 엽니다.
        phoneRecoveryBudget = null
        // v1.48: 영상이 바뀌거나 다시 로드되면 이전에 떠 있던 360p→720p 업그레이드를 무시합니다.
        loadGeneration += 1
        fastStartUpgradePending = false
        fastStartStartedAtMs = 0L
        PlaybackDebugLog.add("LOAD", "id=$currentVideoId")
        lastPhoneErrorDetail = ""
        cancelBgUpgrade()
        lastSourceText = ""
        resetStage2State()
        captureCounter.set(0)
        webCaptureCounter.set(0)
        swCaptureCounter.set(0)
        perfCaptureCounter.set(0)
        perfSeenUrls.clear()
        resourceEntryCount = 0
        playerHostToken = "none"
        diagnostics = PlaybackDiagnostics(id = currentVideoId, swSupported = swSupported)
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
        val serverConfig = ServerResolverStore(this).load()
        val nowMs = System.currentTimeMillis()
        val routeCache = PlaybackRouteCacheProvider.get(this)
        val proxyFailedNow = routeCache.isSrvProxyFailed(routeNetKey, currentVideoId)
        val cached = StreamPrefetchCache.get(
            currentVideoId,
            ServerResolverRules.DEFAULT_MAX_HEIGHT,
            nowMs
        )
        if (cached != null && !(cached.selection.source == StreamSource.SERVER && (isSrv403Skipped(currentVideoId) || proxyFailedNow))) {
            if (cached.selection.source == StreamSource.PHONE) {
                // v1.22: 폰 직접 인증 InnerTube 성공 결과를 인메모리 캐시에서 즉시 재생(서버 호출 0).
                diagnostics = diagnostics.copy(
                    stage = "-1",
                    status = PhoneInnerTubeResolver.STATUS_OK,
                    error = "",
                    prefetch = "HIT",
                    maxAvailHeight = cached.qualities.maxOfOrNull { it.height } ?: cached.height,
                    phoneIT = PhoneInnerTubeResolver.okDiagToken(cached.height)
                )
                loadingText.text = "즉시 재생 준비 중…"
                applySelection(cached.selection, pendingStartMs, announceResume = true, phoneClient = cached.client)
                if (cached.height < PhoneInnerTubeResolver.MIN_HD_HEIGHT && ServerResolverRules.isActive(serverConfig)) {
                    startBgHdUpgrade(serverConfig, currentVideoId)
                }
                return
            }
            // v1.20: 프리페치 캐시 히트 → 서버 대기 없이 0.01초 즉시 ExoPlayer 재생!
            diagnostics = diagnostics.copy(
                stage = "0",
                status = PrivateResolveClient.STATUS_OK,
                error = "",
                prefetch = "HIT",
                maxAvailHeight = cached.qualities.maxOfOrNull { it.height } ?: cached.height
            )
            loadingText.text = "즉시 재생 준비 중…"
            onStage0Result(
                outcome = cached,
                qualitySwitch = false,
                keepPos = pendingStartMs,
                restorePlay = true,
                requestedMaxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT,
                fromCache = true
            )
            return
        }
        // v1.22 Stage -1: 인메모리 캐시에 없으면 폰에 저장된 로그인 쿠키 + SAPISIDHASH 로 InnerTube 를
        // 직접 호출해 HD 평문 URL 을 즉시 받습니다(서버 oravm1 요청 0회, 예산 4.5초).
        // 실패/암호화/저화질이면 지체 없이 기존 서버 Stage 0 → Stage 1 → Stage 2 → 웹 폴백으로 내려갑니다.
        diagnostics = diagnostics.copy(prefetch = "MISS")
        // v1.43: srvProxyFailed(메모리 10분) → Stage 1 직행, isSrv403Skipped → Stage 1 직행
        if (isSrv403Skipped(currentVideoId) || proxyFailedNow) {
            if (isSrv403Skipped(currentVideoId)) PlaybackDebugLog.add("SRV", "direct_stage1 id=$currentVideoId")
            if (proxyFailedNow) PlaybackDebugLog.add("SRV", "proxy_failed_stage1 id=$currentVideoId")
            loadingText.text = "웹 세션으로 준비 중…"
            startExtraction(0)
            return
        }
        loadingText.text = "즉시 재생 준비 중…"
        val phoneStableNow = routeCache.isPhoneStable(routeNetKey, currentVideoId)
        if (ServerResolverRules.isActive(serverConfig)) {
            if (phoneStableNow) {
                // v1.43: phoneStable 이면 서버 워밍을 생략합니다.
                PlaybackDebugLog.add("SRV", "warm_skip_phone_stable id=$currentVideoId")
            } else {
                warmServerForCurrentVideo(serverConfig, currentVideoId)
            }
        }
        startPhoneInnerTube(
            videoId = currentVideoId,
            serverConfig = serverConfig,
            preferHeight = null,
            keepPos = pendingStartMs,
            restorePlay = true,
            qualitySwitch = false
        )
    }

    // ---------------------------------------------------------------- Stage -1 (폰 직접 인증 InnerTube)

    /**
     * 폰 직접 인증 InnerTube(Stage -1)를 백그라운드에서 호출합니다.
     * - 쿠키는 메인 스레드에서 CookieManager 로 읽어 요청에만 쓰고 로그·진단·토스트에 남기지 않습니다.
     * - 성공(HD 평문 URL) 시 서버 요청 0회로 바로 ExoPlayer 재생, 실패 시 기존 Stage 0 → Stage 1 로 이어갑니다.
     */
    private fun startPhoneInnerTube(
        videoId: String,
        serverConfig: ServerResolverConfig,
        preferHeight: Int?,
        keepPos: Long,
        restorePlay: Boolean,
        qualitySwitch: Boolean
    ) {
        if (destroyed) return
        phoneItToken++
        val token = phoneItToken
        awaitingPhoneIt = true
        if (!qualitySwitch) diagnostics = diagnostics.copy(stage = "-1", status = "", error = "")
        val cookie = readYouTubeCookieHeader()
        if (cookie.isBlank()) {
            awaitingPhoneIt = false
            onPhoneInnerTubeResult(
                outcome = PhoneInnerTubeOutcome.Failure(PhoneInnerTubeResolver.STATUS_NO_COOKIE, 0L),
                serverConfig = serverConfig,
                keepPos = keepPos,
                restorePlay = restorePlay,
                qualitySwitch = qualitySwitch,
                preferHeight = preferHeight
            )
            return
        }
        Thread({
            // v1.48: 재생 시작(preferHeight=null)과 360 화질 선택에서는 TVHTML5/MWEB 360p(itag=18)를
            // HD 미달로 버리지 않고 즉시 재생(fast-start) 후보로 허용합니다. 720p 이상 화질 선택은 기존 HD 경로만 씁니다.
            val allowFastStart = preferHeight == null || preferHeight <= FastStartUpgradeRules.FAST_START_MAX_HEIGHT
            val outcome = try {
                PhoneInnerTubeResolver.resolve(
                    videoId, cookie, preferHeight = preferHeight,
                    decipher = EjsWebViewCipherDecipher,
                    fastStart360 = allowFastStart
                )
            } catch (_: Exception) {
                PhoneInnerTubeOutcome.Failure(PhoneInnerTubeResolver.STATUS_ERROR, 0L)
            }
            handler.post {
                if (destroyed || token != phoneItToken || !awaitingPhoneIt) return@post
                awaitingPhoneIt = false
                onPhoneInnerTubeResult(
                    outcome = outcome,
                    serverConfig = serverConfig,
                    keepPos = keepPos,
                    restorePlay = restorePlay,
                    qualitySwitch = qualitySwitch,
                    preferHeight = preferHeight
                )
            }
        }, "phone-itube").start()
    }

    private fun onPhoneInnerTubeResult(
        outcome: PhoneInnerTubeOutcome,
        serverConfig: ServerResolverConfig,
        keepPos: Long,
        restorePlay: Boolean,
        qualitySwitch: Boolean,
        preferHeight: Int?
    ) {
        if (destroyed) return
        val diag = PhoneInnerTubeResolver.diagToken(outcome)
        when (outcome) {
            is PhoneInnerTubeOutcome.Success -> {
                val selection = outcome.selection
                val isFastStart = outcome.fastStart
                diagnostics = diagnostics.copy(
                    stage = "-1",
                    status = PhoneInnerTubeResolver.STATUS_OK,
                    error = "",
                    maxAvailHeight = outcome.qualities.maxOfOrNull { it.height } ?: outcome.height,
                    phoneIT = diag
                )
                if (isFastStart) {
                    // v1.48: 360p itag=18 즉시 재생 채택 로그(핵심 로그 태그).
                    PlaybackDebugLog.add(
                        "PHONE_FAST",
                        FastStartUpgradeRules.fastStartLogMessage(currentVideoId, outcome.client, outcome.height, outcome.elapsedMs)
                    )
                } else {
                    PlaybackDebugLog.add("PHONE_OK", "id=$currentVideoId diag=$diag client=${outcome.client} ${EjsWebViewCipherDecipher.lastMetaSummary()}")
                }
                if (!isFastStart && !qualitySwitch && preferHeight == null && outcome.height >= PhoneInnerTubeResolver.MIN_HD_HEIGHT) {
                    // HD 성공 결과만 인메모리 캐시에 저장해 뒤로 가기·재시청을 즉시 HD 재생으로 만듭니다.
                    // (360p fast-start 는 캐시하지 않습니다 — 다음 로드에서도 720p 업그레이드를 시도합니다.)
                    StreamPrefetchCache.put(
                        currentVideoId,
                        ServerResolverRules.DEFAULT_MAX_HEIGHT,
                        outcome.toServerSuccess(),
                        System.currentTimeMillis()
                    )
                }
                if (qualitySwitch) {
                    applySelection(selection, keepPos, announceResume = false, phoneClient = outcome.client)
                    player?.playWhenReady = restorePlay
                    if (isFastStart) {
                        fastStartStartedAtMs = SystemClock.elapsedRealtime()
                        fastStartUpgradePending = ServerResolverRules.isActive(serverConfig) &&
                            !isSrv403Skipped(currentVideoId) &&
                            !PlaybackRouteCacheProvider.get(this@VideoPlayerActivity).isSrvProxyFailed(routeNetKey, currentVideoId)
                        ensureFastStartUpgrade(serverConfig, currentVideoId)
                        currentSelection?.let { updateQualityChip(it) }
                    }
                    toast("화질 변경 · ${selection.qualityLabel} (폰 직접 인증)")
                } else if (isFastStart) {
                    // v1.48: TVHTML5/MWEB 360p 로 즉시 재생 시작 → 뒤에서 서버 HD(720p+) 도착 시 자동 업그레이드.
                    fastStartStartedAtMs = SystemClock.elapsedRealtime()
                    fastStartUpgradePending = ServerResolverRules.isActive(serverConfig) &&
                        !isSrv403Skipped(currentVideoId) &&
                        !PlaybackRouteCacheProvider.get(this@VideoPlayerActivity).isSrvProxyFailed(routeNetKey, currentVideoId)
                    applySelection(selection, keepPos, announceResume = true, phoneClient = outcome.client)
                    ensureFastStartUpgrade(serverConfig, currentVideoId)
                    currentSelection?.let { updateQualityChip(it) }
                } else {
                    applySelection(selection, keepPos, announceResume = true, phoneClient = outcome.client)
                    if (outcome.height < PhoneInnerTubeResolver.MIN_HD_HEIGHT && ServerResolverRules.isActive(serverConfig)) {
                        // 360p 로 즉시 재생을 시작하고, 뒤에서 조용히 서버 HD(720p/1080p)로 업그레이드합니다.
                        startBgHdUpgrade(serverConfig, currentVideoId)
                    }
                }
            }
            is PhoneInnerTubeOutcome.Failure -> {
                val safeDetail = CapturedStreamRules.sanitizeToken(
                    if (outcome.client.isNotBlank() && outcome.detail.isNotBlank()) "${outcome.client}:${outcome.detail}"
                    else outcome.detail.ifBlank { outcome.client },
                    CapturedStreamRules.MAX_ERROR_TOKEN_LEN
                )
                lastPhoneErrorDetail = safeDetail
                PlaybackDebugLog.add("PHONE_FAIL", "id=$currentVideoId diag=$diag detail=$safeDetail ${EjsWebViewCipherDecipher.lastMetaSummary()}")
                diagnostics = diagnostics.copy(phoneIT = diag, error = safeDetail)
                // v1.51: 유튜브에서 삭제된 영상이면 더 내려가지 않고 “삭제된 영상” 확인 창을 띄웁니다.
                if (outcome.status == PhoneInnerTubeResolver.STATUS_VIDEO_DELETED) {
                    handleVideoDeleted("phone_itube")
                    return
                }
                if (qualitySwitch) {
                    // 재생 중이던 화면은 그대로 두고 안내만 합니다.
                    toast("선택한 화질은 바로 재생할 수 없습니다")
                    return
                }
                val srvActive = ServerResolverRules.isActive(serverConfig)
                val proxyFailed = srvActive && PlaybackRouteCacheProvider.get(this@VideoPlayerActivity).isSrvProxyFailed(routeNetKey, currentVideoId)
                if (srvActive && !proxyFailed) {
                    // 실패 시 지체 없이 기존 서버 Stage 0(/private-resolve)으로 내려갑니다.
                    loadingText.text = "서버 고화질 준비 중…"
                    diagnostics = diagnostics.copy(stage = "0", status = "", error = "")
                    startStage0(
                        config = serverConfig,
                        videoId = currentVideoId,
                        maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT,
                        keepPos = keepPos,
                        restorePlay = restorePlay,
                        qualitySwitch = false
                    )
                } else {
                    if (proxyFailed) {
                        // v1.43: srvProxyFailed(메모리 10분) → 서버를 건너뛰고 Stage 1 직행
                        PlaybackDebugLog.add("SRV", "proxy_failed_stage1 id=$currentVideoId")
                    } else {
                        // 서버 미설정도 안전 코드만 남기고 기존 Stage 1(WebView 추출)로 이어갑니다.
                        diagnostics = diagnostics.copy(stage = "0", status = PrivateResolveClient.STATUS_DISABLED)
                    }
                    startExtraction(0)
                }
            }
        }
    }

    private fun cancelPhoneInnerTube() {
        awaitingPhoneIt = false
        phoneItToken++
    }

    private fun startBgHdUpgrade(config: ServerResolverConfig, videoId: String) {
        if (destroyed || !ServerResolverRules.isActive(config)) return
        if (isSrv403Skipped(videoId)) {
            PlaybackDebugLog.add("SRV", "warm_skip id=$videoId")
            return
        }
        bgUpgradeToken++
        val token = bgUpgradeToken
        val gen = loadGeneration
        bgUpgradeVideoId = videoId
        val maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT
        Thread({
            val outcome = try {
                PrivateResolveClient.resolve(config, videoId, maxHeight)
            } catch (_: Exception) {
                return@Thread
            }
            if (outcome !is ServerResolveOutcome.Success) return@Thread
            StreamPrefetchCache.put(videoId, maxHeight, outcome, System.currentTimeMillis())
            handler.post {
                if (destroyed || token != bgUpgradeToken || bgUpgradeVideoId != currentVideoId || gen != loadGeneration) return@post
                val cur = currentSelection ?: return@post
                if (cur.source == StreamSource.PHONE_FAST) {
                    // v1.48: 360p fast-start → 도착한 서버 HD 로 위치·재생 상태 유지 업그레이드.
                    tryUpgradeToServer(outcome, videoId, gen, maxHeight, upgradeElapsedMs())
                    return@post
                }
                if (cur.source != StreamSource.PHONE || outcome.height <= cur.height) return@post
                val keepPos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                val wasPlaying = try { player?.playWhenReady ?: true } catch (_: Exception) { true }
                diagnostics = diagnostics.copy(
                    maxAvailHeight = maxOf(diagnostics.maxAvailHeight, outcome.qualities.maxOfOrNull { it.height } ?: outcome.height)
                )
                applySelection(outcome.selection, keepPos, announceResume = false, showLoading = false)
                player?.playWhenReady = wasPlaying
                toast("고화질(${outcome.qualityLabel})로 전환했습니다")
            }
        }, "bg-hd-upgrade").start()
    }

    /** v1.48: fast-start 360p 재생 시작 이후 경과 ms(업그레이드 `[UPGRADE] ... ms=`). */
    private fun upgradeElapsedMs(): Long =
        if (fastStartStartedAtMs > 0L) (SystemClock.elapsedRealtime() - fastStartStartedAtMs).coerceAtLeast(0L) else 0L

    /**
     * v1.48: fast-start 360p 재생이 시작된 직후, 서버 HD 업그레이드가 예약돼 있는지 확인합니다.
     * - warm 이 이미 진행 중이면 warm_done 핸들러가 tryUpgradeToServer 로 이어받습니다.
     * - warm 이 phoneStable 등으로 건너뛰어졌으면 지금 백그라운드 업그레이드를 시작합니다.
     * - 서버 미설정·403 스킵·proxy 실패면 업그레이드 대기를 해제합니다.
     */
    private fun ensureFastStartUpgrade(config: ServerResolverConfig, videoId: String) {
        if (destroyed || !ServerResolverRules.isActive(config)) {
            fastStartUpgradePending = false
            return
        }
        if (isSrv403Skipped(videoId) || PlaybackRouteCacheProvider.get(this).isSrvProxyFailed(routeNetKey, videoId)) {
            fastStartUpgradePending = false
            return
        }
        if (bgSrvInFlightId == videoId && bgSrvGen == loadGeneration) {
            fastStartUpgradePending = true
            return
        }
        if (bgSrvVideoId == videoId && bgSrvGen == loadGeneration) {
            val ready = bgSrvOutcome
            if (ready != null) {
                fastStartUpgradePending = true
                tryUpgradeToServer(ready, videoId, loadGeneration, ServerResolverRules.DEFAULT_MAX_HEIGHT, upgradeElapsedMs())
            } else {
                // 이미 warm 을 시도했고 실패한 경우 — 같은 영상에 서버 요청을 중복으로 다시 보내지 않습니다.
                fastStartUpgradePending = false
            }
            return
        }
        // warm 이 phoneStable 등으로 건너뛰어졌거나 이전 세대 것이라면 지금 백그라운드 업그레이드를 시작합니다.
        fastStartUpgradePending = true
        startBgHdUpgrade(config, videoId)
    }

    /**
     * v1.48: 360p fast-start 재생 중 서버 HD(warm_done 등)가 도착했을 때의 업그레이드 판단·적용.
     * - 영상/세대가 바뀌었거나, 이미 HD 이거나, 사용자가 일시정지·종료했으면 무시합니다.
     * - 적용 시 현재 재생 위치(posMs)와 재생 의사(keepPlaying)를 그대로 보존하고
     *   `[UPGRADE] 360->720 posMs=.. ms=..` 로그를 남깁니다(핵심 로그 태그).
     */
    private fun tryUpgradeToServer(
        outcome: ServerResolveOutcome.Success,
        videoId: String,
        generation: Int,
        maxHeight: Int,
        elapsedMs: Long
    ) {
        if (destroyed || currentVideoId != videoId) return
        val sel = currentSelection ?: return
        val p = player ?: return
        val ended = try { p.playbackState == Player.STATE_ENDED } catch (_: Exception) { false }
        val playWhenReady = try { p.playWhenReady } catch (_: Exception) { false }
        val pos = try { p.currentPosition } catch (_: Exception) { 0L }
        val ctx = FastStartUpgradeRules.Context(
            videoId = currentVideoId,
            generation = loadGeneration,
            source = sel.source,
            height = sel.height,
            playWhenReady = playWhenReady,
            ended = ended
        )
        val offer = FastStartUpgradeRules.UpgradeOffer(
            videoId = videoId,
            generation = generation,
            targetSource = outcome.selection.source,
            targetHeight = outcome.height
        )
        when (val decision = FastStartUpgradeRules.decideUpgrade(ctx, offer, pos, elapsedMs)) {
            is FastStartUpgradeRules.Decision.Apply -> {
                fastStartUpgradePending = false
                diagnostics = diagnostics.copy(
                    maxAvailHeight = maxOf(diagnostics.maxAvailHeight, outcome.qualities.maxOfOrNull { it.height } ?: outcome.height)
                )
                applySelection(outcome.selection, decision.posMs, announceResume = false, showLoading = false)
                player?.playWhenReady = decision.keepPlaying
                PlaybackDebugLog.add(
                    "UPGRADE",
                    FastStartUpgradeRules.upgradeLogMessage(
                        decision.fromHeight, decision.toHeight, decision.posMs, decision.elapsedMs
                    )
                )
                toast("고화질(${outcome.qualityLabel})로 전환했습니다")
            }
            is FastStartUpgradeRules.Decision.Ignore -> {
                if (decision.reason != FastStartUpgradeRules.REASON_VIDEO_CHANGED &&
                    decision.reason != FastStartUpgradeRules.REASON_STALE_GENERATION
                ) {
                    PlaybackDebugLog.add("UPGRADE", "ignored id=$videoId reason=${decision.reason} h=${sel.height}")
                }
                if (decision.reason == FastStartUpgradeRules.REASON_PAUSED ||
                    decision.reason == FastStartUpgradeRules.REASON_ENDED ||
                    decision.reason == FastStartUpgradeRules.REASON_NO_GAIN ||
                    decision.reason == FastStartUpgradeRules.REASON_BELOW_HD
                ) {
                    fastStartUpgradePending = false
                    updateQualityChip(sel)
                }
            }
        }
    }

    private fun cancelBgUpgrade() {
        bgUpgradeToken++
        bgUpgradeVideoId = ""
    }

    // ---------------------------------------------------------------- Stage 0 (서버 yt-dlp)

    /**
     * 서버 yt-dlp(/private-resolve) Stage 0 — Stage 1(WebView)보다 먼저 호출합니다.
     * 성공하면 ExoPlayer 로 즉시 재생, 실패하면 기존 Stage 1 → Stage 2 → 웹 폴백으로 이어갑니다.
     * 서버 주소·토큰·스트림 URL 은 진단/토스트/로그에 절대 남기지 않습니다.
     */
    private fun warmServerForCurrentVideo(config: ServerResolverConfig, videoId: String) {
        if (destroyed || !ServerResolverRules.isActive(config)) return
        val routeCache = PlaybackRouteCacheProvider.get(this)
        if (routeCache.isSrvProxyFailed(routeNetKey, videoId)) {
            PlaybackDebugLog.add("SRV", "warm_skip_proxy_failed id=$videoId")
            return
        }
        if ((bgSrvInFlightId == videoId && bgSrvGen == loadGeneration) ||
            (bgSrvVideoId == videoId && bgSrvOutcome != null && bgSrvGen == loadGeneration)
        ) return
        val gen = loadGeneration
        bgSrvGen = gen
        bgSrvVideoId = videoId
        bgSrvOutcome = null
        bgSrvWaiting = false
        bgSrvInFlightId = videoId
        val maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT
        val t0 = System.currentTimeMillis()
        PlaybackDebugLog.add("SRV", "warm_start id=$videoId")
        Thread({
            val outcome = try {
                PrivateResolveClient.resolve(config, videoId, maxHeight)
            } catch (_: Exception) {
                ServerResolveOutcome.Failure(PrivateResolveClient.STATUS_ERROR)
            }
            val ms = System.currentTimeMillis() - t0
            PlaybackDebugLog.add("SRV", "warm_done id=$videoId st=${if (outcome is ServerResolveOutcome.Success) "OK" else "FAIL"} ms=$ms")
            if (bgSrvInFlightId == videoId && bgSrvGen == gen) bgSrvInFlightId = ""
            if (outcome is ServerResolveOutcome.Success && bgSrvVideoId == videoId) {
                // v1.43: 웜 결과는 늦게 끝나더라도 항상 인메모리 캐시에 저장해 다음 재생에서 바로 씁니다.
                StreamPrefetchCache.put(videoId, maxHeight, outcome, System.currentTimeMillis())
                if (bgSrvGen != gen) return@Thread
                bgSrvOutcome = outcome
                handler.post {
                    if (destroyed || currentVideoId != videoId || gen != loadGeneration) return@post
                    val cur = currentSelection
                    if (!awaitingPhoneIt && cur?.source == StreamSource.PHONE) {
                        // v1.43: 이미 PHONE HD 재생 중 → 끊지 않고 캐시에만 저장합니다.
                        PlaybackDebugLog.add("SRV", "warm_late_cached id=$videoId")
                        return@post
                    }
                    if (!awaitingPhoneIt && cur?.source == StreamSource.PHONE_FAST) {
                        // v1.48: 360p 즉시 재생 중 → 도착한 서버 HD 로 현재 위치·재생 상태를 유지한 채 업그레이드합니다.
                        tryUpgradeToServer(outcome, videoId, gen, maxHeight, upgradeElapsedMs())
                        return@post
                    }
                    if (bgSrvWaiting || awaitingPhoneIt) {
                        PlaybackDebugLog.add("SRV", "warm_beat_phone id=$videoId")
                        if (awaitingPhoneIt) cancelPhoneInnerTube()
                        bgSrvWaiting = false
                        awaitingStage0 = false
                        // v1.43: warm_beat_phone 결과가 캐시에 저장되지 않던 버그 수정(fromCache = false)
                        onStage0Result(outcome, qualitySwitch = false, keepPos = pendingStartMs, restorePlay = true, requestedMaxHeight = maxHeight, fromCache = false)
                    }
                }
            } else {
                if (bgSrvGen != gen) return@Thread
                handler.post {
                    if (destroyed || currentVideoId != videoId || gen != loadGeneration || !bgSrvWaiting) return@post
                    bgSrvWaiting = false
                    startStage0(config, videoId, maxHeight, pendingStartMs, restorePlay = true, qualitySwitch = false)
                }
            }
        }, "srv-warm-one").start()
    }

    private fun startStage0(
        config: ServerResolverConfig,
        videoId: String,
        maxHeight: Int,
        keepPos: Long,
        restorePlay: Boolean,
        qualitySwitch: Boolean
    ) {
        if (destroyed) return
        // v1.43: /private-proxy 실패가 10분 메모리에 남아 있으면 서버를 건너뛰고 Stage 1 로 갑니다.
        if (PlaybackRouteCacheProvider.get(this).isSrvProxyFailed(routeNetKey, videoId)) {
            PlaybackDebugLog.add("SRV", "proxy_failed_skip id=$videoId")
            if (!qualitySwitch) startExtraction(0)
            return
        }
        if (!qualitySwitch && bgSrvVideoId == videoId) {
            bgSrvOutcome?.let { ready ->
                PlaybackDebugLog.add("SRV", "warm_hit id=$videoId")
                onStage0Result(ready, qualitySwitch = false, keepPos = keepPos, restorePlay = restorePlay, requestedMaxHeight = maxHeight, fromCache = true)
                return
            }
            if (bgSrvInFlightId == videoId) {
                PlaybackDebugLog.add("SRV", "warm_wait id=$videoId")
                pendingStartMs = keepPos
                bgSrvWaiting = true
                awaitingStage0 = true
                return
            }
        }
        stage0Token++
        val token = stage0Token
        awaitingStage0 = true
        diagnostics = diagnostics.copy(stage = "0", status = "", error = "")
        val t0 = System.currentTimeMillis()
        PlaybackDebugLog.add("SRV", "start id=$videoId")
        Thread({
            val outcome = PrivateResolveClient.resolve(config, videoId, maxHeight)
            PlaybackDebugLog.add("SRV", "done id=$videoId st=${if (outcome is ServerResolveOutcome.Success) "OK" else "FAIL"} ms=${System.currentTimeMillis() - t0}")
            handler.post {
                if (destroyed || token != stage0Token || !awaitingStage0) return@post
                awaitingStage0 = false
                onStage0Result(
                    outcome = outcome,
                    qualitySwitch = qualitySwitch,
                    keepPos = keepPos,
                    restorePlay = restorePlay,
                    requestedMaxHeight = maxHeight,
                    fromCache = false
                )
            }
        }, "stage0-resolve").start()
    }

    private fun onStage0Result(
        outcome: ServerResolveOutcome,
        qualitySwitch: Boolean,
        keepPos: Long,
        restorePlay: Boolean,
        requestedMaxHeight: Int,
        fromCache: Boolean = false
    ) {
        if (destroyed) return
        when (outcome) {
            is ServerResolveOutcome.Success -> {
                val selection = outcome.selection
                diagnostics = diagnostics.copy(
                    stage = "0",
                    status = PrivateResolveClient.STATUS_OK,
                    error = lastPhoneErrorDetail,
                    prefetch = if (fromCache) "HIT" else diagnostics.prefetch,
                    maxAvailHeight = outcome.qualities.maxOfOrNull { it.height } ?: outcome.height
                )
                if (!fromCache) {
                    // 방금 받은 결과도 인메모리 캐시에 넣어 뒤로 가기·재시청을 0.01초로 만듭니다.
                    StreamPrefetchCache.put(
                        currentVideoId,
                        requestedMaxHeight,
                        outcome,
                        System.currentTimeMillis()
                    )
                }
                if (qualitySwitch) {
                    applySelection(selection, keepPos, announceResume = false, phoneClient = outcome.client)
                    player?.playWhenReady = restorePlay
                    toast("화질 변경 · ${selection.qualityLabel} (서버 yt-dlp)")
                } else {
                    applySelection(selection, keepPos, announceResume = true, phoneClient = outcome.client)
                }
            }
            is ServerResolveOutcome.Failure -> {
                diagnostics = diagnostics.copy(
                    stage = "0",
                    status = outcome.status,
                    error = CapturedStreamRules.sanitizeToken(outcome.serverError, CapturedStreamRules.MAX_ERROR_TOKEN_LEN)
                )
                // v1.51: 서버(yt-dlp)가 삭제를 확인해 주면 “삭제된 영상” 확인 창을 띄웁니다.
                if (outcome.status == PrivateResolveClient.STATUS_VIDEO_DELETED) {
                    handleVideoDeleted("server_ytdlp")
                    return
                }
                if (qualitySwitch) {
                    // 재생 중이던 화면은 그대로 두고 안내만 합니다.
                    toast("선택한 화질은 서버에서 받을 수 없습니다")
                } else {
                    // 절대 멈추지 않고 기존 Stage 1(WebView 추출)로 이어갑니다.
                    startExtraction(0)
                }
            }
        }
    }

    private fun cancelStage0() {
        awaitingStage0 = false
        stage0Token++
    }

    private fun ensureExtractorWebView(): WebView? {
        extractWebView?.let { return it }
        if (destroyed) return null
        return try {
            setupExtractorWebView()
            extractWebView
        } catch (_: Exception) {
            null
        }
    }

    /**
     * v1.46: PHONE 403 복구 3단계 — URL 재해석.
     * 같은 영상의 InnerTube player 를 폰에서 다시 호출(PhoneInnerTubeResolver + EjsWebViewCipherDecipher)해
     * 같은 itag(없으면 같은 트랙)의 새 URL 을 돌려줍니다. URL·서명 원문은 로그에 남기지 않습니다.
     *
     * v1.47: 초기 선택으로 스트림 403을 낸 클라이언트는 [PhoneRecoveryHooks.usedClientSet] 에 남아
     * 재해석에서 제외되고, 우선순위의 다음 클라이언트로 회전합니다(TVHTML5 → MWEB → WEB → WEB_CREATOR).
     * audio/video 가 동시에 403을 내도 한 번에 하나만 재해석해 서로 다른 다음 후보로 회전하도록
     * hooks 객체를 잠금으로 직렬화합니다.
     */
    private fun resolvePhoneUrlForRecovery(
        videoId: String,
        cookie: String,
        preferHeight: Int?,
        request: RangeRetryRules.ResolveRequest,
        hooks: PhoneRecoveryHooks?,
        fastStart: Boolean = false
    ): RangeRetryRules.ResolveResult {
        if (cookie.isBlank()) {
            return RangeRetryRules.ResolveResult(
                false, ms = 0L, matchedBy = "none", status = PhoneInnerTubeResolver.STATUS_NO_COOKIE
            )
        }
        fun once(): RangeRetryRules.ResolveResult {
            val excluded = hooks?.usedClientSet().orEmpty()
            val t0 = SystemClock.elapsedRealtime()
            val outcome = try {
                PhoneInnerTubeResolver.resolve(
                    videoId = videoId,
                    cookieHeader = cookie,
                    preferHeight = preferHeight,
                    decipher = EjsWebViewCipherDecipher,
                    excludeClients = excluded,
                    fastStart360 = fastStart
                )
            } catch (_: Exception) {
                PhoneInnerTubeOutcome.Failure(PhoneInnerTubeResolver.STATUS_ERROR, 0L)
            }
            val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            if (outcome !is PhoneInnerTubeOutcome.Success) {
                val status = (outcome as? PhoneInnerTubeOutcome.Failure)?.status ?: PhoneInnerTubeResolver.STATUS_ERROR
                return RangeRetryRules.ResolveResult(
                    false, ms = ms, matchedBy = "none",
                    status = CapturedStreamRules.sanitizeToken(status, 18).ifBlank { "FAIL" }
                )
            }
            // 성공한 클라이언트도 이제 써 본 것으로 표시 → 다음 재해석은 그 다음 후보로 회전합니다.
            hooks?.markClientUsed(outcome.client)
            val clientTag = PhoneInnerTubeResolver.clientTagOf(outcome.client)
            val pick = RangeRetryRules.pickResolvedUrl(outcome.selection, request.track, request.itag)
                ?: return RangeRetryRules.ResolveResult(
                    false, ms = ms, matchedBy = "none", status = "NO_MATCH", client = clientTag
                )
            return RangeRetryRules.ResolveResult(
                ok = true,
                url = pick.url,
                ms = ms,
                matchedBy = pick.matchedBy,
                status = PhoneInnerTubeResolver.STATUS_OK,
                client = clientTag
            )
        }
        return if (hooks != null) synchronized(hooks) { once() } else once()
    }

    private fun readYouTubeCookieHeader(): String {
        val cm = try {
            CookieManager.getInstance()
        } catch (_: Exception) {
            return ""
        }
        val raw = linkedMapOf<String, String?>()
        for (u in listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com")) {
            raw[u] = try { cm.getCookie(u) } catch (_: Exception) { null }
        }
        return NetscapeCookieFormatter.merge(raw)
            .filter { it.domain == NetscapeCookieFormatter.DOMAIN_YOUTUBE && it.value.isNotEmpty() }
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun startExtraction(attempt: Int) {
        val wv = ensureExtractorWebView() ?: return
        if (destroyed) return
        extractionAttempt = attempt
        extractToken++
        extractPollCount = 0
        awaitingExtraction = true
        val token = extractToken
        synchronized(captureLock) {
            preCaptured.clear()
            capturedHeaders.clear()
            stage2Armed = true
        }
        diagnostics = diagnostics.copy(
            extractAttempt = attempt + 1,
            pageUrlHost = if (attempt == 0) "www" else "m",
            extractFound = false,
            videoPlayState = "missing"
        )
        val url = if (attempt == 0) {
            "https://www.youtube.com/watch?v=$currentVideoId"
        } else {
            "https://m.youtube.com/watch?v=$currentVideoId"
        }
        try {
            showExtractorWebView()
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
        cancelPhoneInnerTube()
        cancelStage0()
        cancelBgUpgrade()
        synchronized(captureLock) {
            stage2Armed = false
            stage2Active = false
            preCaptured.clear()
        }
        stage2Token++
        hideExtractorWebView()
    }

    private fun resetStage2State() {
        synchronized(captureLock) {
            stage2Armed = false
            stage2Active = false
            stage2Buffer = null
            stage2Stage1 = null
            preCaptured.clear()
            capturedHeaders.clear()
        }
        stage2Token++
    }

    private fun pollExtraction(token: Int) {
        val wv = extractWebView ?: return
        if (destroyed || token != extractToken || !awaitingExtraction) return
        try {
            wv.evaluateJavascript(MUTE_JS, null)
            refreshVideoPlayState()
            collectPerfResources()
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
        // ytInitialPlayerResponse 를 아직 못 읽었어도 videoplayback 요청이 이미 들어왔다면
        // 타임아웃을 기다리지 않고 즉시 Stage 2(가로채기)로 승격합니다.
        if (maybePromotePreCaptureToStage2()) return
        extractPollCount++
        handler.postDelayed({
            if (!destroyed && token == extractToken && awaitingExtraction) pollExtraction(token)
        }, POLL_INTERVAL_MS)
    }

    /** Stage 1 JSON 추출이 실패한 상황에서 가로챈 videoplayback 요청이 있으면 Stage 2 로 승격합니다. */
    private fun maybePromotePreCaptureToStage2(): Boolean {
        val preCount = synchronized(captureLock) { preCaptured.size }
        if (!CapturedStreamRules.shouldPromotePreCaptureToStage2(diagnostics.extractFound, preCount)) {
            return false
        }
        awaitingExtraction = false
        promotePreCaptureToStage2()
        return true
    }

    /** streamingData 메타 없이(pre-capture 요청만으로) Stage 2 를 시작합니다. */
    private fun promotePreCaptureToStage2() {
        if (destroyed) return
        val emptyInventory = StreamInventory(0, 0, 0, 0, 0, emptyMap())
        startStage2(json = "", stage1 = null, inv = emptyInventory)
    }

    private fun onExtractionAttemptFailed() {
        if (destroyed) return
        awaitingExtraction = false
        // 타임아웃으로 끝내기 전에 가로챈 videoplayback 요청이 있으면 즉시 Stage 2 로 승격합니다.
        if (maybePromotePreCaptureToStage2()) return
        if (PlayerFallbackPolicy.hasMoreExtractionAttempts(extractionAttempt)) {
            startExtraction(extractionAttempt + 1)
        } else {
            triggerFallback(FallbackTrigger.TIMEOUT)
        }
    }

    private fun handleExtractedJson(json: String) {
        if (destroyed) return
        parsedJson = json
        val parsed = StreamSelector.parse(json)
        val inv = StreamSelector.inventory(json)
        // v1.51: 웹 페이지 플레이어 응답이 “삭제된 영상”(playabilityStatus ERROR + 삭제 사유)이면 확인 창을 띄웁니다.
        if (parsed.found && !parsed.status.trim().equals("OK", ignoreCase = true) &&
            DeletedVideoRules.isDeletedPlayerStatus(parsed.status, parsed.reason)
        ) {
            diagnostics = diagnostics.copy(
                stage = "1",
                status = DeletedVideoRules.STATUS_VIDEO_DELETED,
                error = "DELETED",
                extractFound = true
            )
            PlaybackDebugLog.add("EXTRACT", "deleted id=$currentVideoId st=${CapturedStreamRules.sanitizeToken(parsed.status)}")
            handleVideoDeleted("web_stage1")
            return
        }
        diagnostics = diagnostics.copy(
            stage = "1",
            status = CapturedStreamRules.sanitizeToken(parsed.status).ifBlank { StreamSelector.REASON_NO_STREAMING_DATA },
            cipherCount = inv.cipherCount,
            maxAvailHeight = inv.maxAvailableHeight,
            extractFound = true
        )
        val selection = StreamSelector.select(json, preferHeight)
        // Stage 1 이 고화질(>=720p) 평문 URL 을 찾으면 바로 재생, 아니면 Stage 2 가로채기로 넘어갑니다.
        if (StreamSelector.shouldTryStage2(json, selection)) {
            val stage1 = selection.takeIf { it !is StreamSelection.WebFallback }
            startStage2(json, stage1, inv)
            return
        }
        when (selection) {
            is StreamSelection.WebFallback -> {
                val retryable = selection.reason == StreamSelector.REASON_NO_PLAIN_URL ||
                    selection.reason == StreamSelector.REASON_NO_STREAMING_DATA
                if (retryable && PlayerFallbackPolicy.hasMoreExtractionAttempts(extractionAttempt)) {
                    startExtraction(extractionAttempt + 1)
                } else {
                    diagnostics = diagnostics.copy(status = selection.reason)
                    triggerFallback(PlayerFallbackPolicy.triggerForReason(selection.reason))
                }
            }
            else -> applySelection(selection, pendingStartMs, announceResume = true)
        }
    }

    // ---------------------------------------------------------------- Stage 2 (HD 가로채기)

    private data class Stage2Snapshot(
        val captured: StreamSelection?,
        val stage1: StreamSelection?,
        val itags: List<Int>,
        val sabrSeen: Boolean
    )

    /** videoplayback 요청을 잡은 경로. */
    private enum class CaptureOrigin { WEB, SW, PERF }

    /**
     * Service Worker 요청(googlevideo videoplayback)도 가로채 기록합니다(API 24+).
     * 원래 요청은 null 로 통과시켜 YouTube 재생을 유지합니다.
     */
    private fun registerServiceWorkerCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            swSupported = false
            return
        }
        try {
            val controller = ServiceWorkerController.getInstance()
            controller.setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    try {
                        val url = request.url?.toString()
                        if (!url.isNullOrBlank() && CapturedStreamRules.isVideoplaybackUrl(url)) {
                            onMediaRequest(url, request.requestHeaders, CaptureOrigin.SW)
                        }
                    } catch (_: Exception) {
                    }
                    return null
                }
            })
            swClientRegistered = true
            swSupported = true
        } catch (_: Exception) {
            swClientRegistered = false
            swSupported = false
        }
    }

    /** onDestroy 에서 ServiceWorkerClient 를 해제해 Activity 메모리 누수를 막습니다. */
    private fun unregisterServiceWorkerCapture() {
        if (!swClientRegistered) return
        swClientRegistered = false
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(null)
        } catch (_: Exception) {
        }
    }

    /** 페이지의 performance resource 항목에서 googlevideo videoplayback URL 을 수집합니다(내부 전달 전용). */
    private fun collectPerfResources() {
        if (destroyed) return
        val wv = extractWebView ?: return
        try {
            wv.evaluateJavascript(PERF_CAPTURE_JS) { raw ->
                if (destroyed) return@evaluateJavascript
                if (!awaitingExtraction && !stage2Active) return@evaluateJavascript
                val parsed = CapturedStreamRules.parsePerformanceResources(unwrapJsString(raw))
                onPerfResources(parsed)
            }
        } catch (_: Exception) {
        }
    }

    /** performance 경로 결과를 진단 카운터에 반영하고 새 URL 만 버퍼로 넘깁니다(메인 스레드). */
    private fun onPerfResources(result: PerfResourceParseResult) {
        if (destroyed) return
        resourceEntryCount = result.resourceEntryCount
        playerHostToken = CapturedStreamRules.normalizePlayerHost(result.playerHost)
        for (url in result.videoplaybackUrls) {
            if (!perfSeenUrls.add(url)) continue
            onMediaRequest(url, null, CaptureOrigin.PERF)
        }
        syncCaptureDiagnostics()
    }

    /** 진단 스냅샷에 3중 캡처 카운터와 상태를 반영합니다(메인 스레드에서만 호출). */
    private fun syncCaptureDiagnostics() {
        diagnostics = diagnostics.copy(
            captureCount = captureCounter.get(),
            webCaptureCount = webCaptureCounter.get(),
            swCaptureCount = swCaptureCounter.get(),
            perfCaptureCount = perfCaptureCounter.get(),
            swSupported = swSupported,
            resEntryCount = resourceEntryCount,
            playerHost = playerHostToken
        )
    }

    /** WebView 네트워크 스레드에서 호출됩니다. videoplayback 요청 URL·헤더를 기록만 합니다. */
    private fun onMediaRequest(url: String, requestHeaders: Map<String, String>?, origin: CaptureOrigin) {
        if (destroyed) return
        captureCounter.incrementAndGet()
        when (origin) {
            CaptureOrigin.WEB -> webCaptureCounter.incrementAndGet()
            CaptureOrigin.SW -> swCaptureCounter.incrementAndGet()
            CaptureOrigin.PERF -> perfCaptureCounter.incrementAndGet()
        }
        val filtered = CapturedStreamRules.filterPlaybackHeaders(requestHeaders)
        synchronized(captureLock) {
            if (stage2Active) {
                val buffer = stage2Buffer ?: return
                val now = SystemClock.elapsedRealtime()
                val result = buffer.record(url, now)
                if (result == CapturedStreamRules.RecordResult.ACCEPTED ||
                    result == CapturedStreamRules.RecordResult.SABR_SKIPPED
                ) {
                    mergeHeadersLocked(filtered)
                }
            } else if (stage2Armed) {
                if (preCaptured.size < PRE_CAPTURE_LIMIT) preCaptured.add(url to filtered)
            }
        }
    }

    private fun mergeHeadersLocked(headers: Map<String, String>) {
        for ((k, v) in headers) {
            if (v.isNotBlank()) capturedHeaders[k] = v
        }
    }

    private fun startStage2(json: String, stage1: StreamSelection?, inv: StreamInventory) {
        if (destroyed) return
        val target = CapturedStreamRules.targetHeightFor(inv.maxAvailableHeight)
        val now = SystemClock.elapsedRealtime()
        val buffer = CapturedStreamBuffer(
            metas = inv.metaByItag,
            targetHeight = target,
            startMs = now,
            hardTimeoutMs = STAGE2_HARD_TIMEOUT_MS,
            upgradeWaitMs = STAGE2_UPGRADE_WAIT_MS,
            settleMs = STAGE2_SETTLE_MS
        )
        stage2Token++
        val token = stage2Token
        synchronized(captureLock) {
            stage2Buffer = buffer
            stage2Stage1 = stage1
            stage2Active = true
            stage2Armed = false
            for ((u, h) in preCaptured) {
                val r = buffer.record(u, now)
                if (r == CapturedStreamRules.RecordResult.ACCEPTED ||
                    r == CapturedStreamRules.RecordResult.SABR_SKIPPED
                ) {
                    mergeHeadersLocked(h)
                }
            }
            preCaptured.clear()
        }
        diagnostics = diagnostics.copy(stage = "2", status = CapturedStreamRules.STATUS_CAPTURING)
        loadingText.text = "고화질 스트림 가로채는 중…"
        btnQuality.text = "HD…"
        // Stage 2 진입 즉시 play()/setPlaybackQualityRange 트리거(www·m 공통, 무음 유지).
        showExtractorWebView()
        try {
            extractWebView?.evaluateJavascript(MUTE_JS, null)
            extractWebView?.evaluateJavascript(STAGE2_JS, null)
        } catch (_: Exception) {
        }
        refreshVideoPlayState()
        scheduleStage2Tick(token, 20L)
    }

    private fun scheduleStage2Tick(token: Int, delayMs: Long = STAGE2_TICK_MS) {
        handler.postDelayed({
            if (destroyed || token != stage2Token || !stage2Active) return@postDelayed
            try {
                extractWebView?.evaluateJavascript(STAGE2_JS, null)
            } catch (_: Exception) {
            }
            refreshVideoPlayState()
            collectPerfResources()
            val now = SystemClock.elapsedRealtime()
            val tick: CaptureTick? = synchronized(captureLock) { stage2Buffer?.tick(now) }
            if (tick == null) return@postDelayed
            if (tick.shouldFinalize) {
                finalizeStage2(token, tick.status)
            } else {
                scheduleStage2Tick(token, STAGE2_TICK_MS)
            }
        }, delayMs)
    }

    private fun finalizeStage2(token: Int, status: String) {
        if (destroyed || token != stage2Token) return
        val snap = synchronized(captureLock) {
            val buffer = stage2Buffer
            Stage2Snapshot(
                captured = buffer?.buildSelection(preferHeight),
                stage1 = stage2Stage1,
                itags = buffer?.seenItags() ?: emptyList(),
                sabrSeen = buffer?.sabrSeen == true
            )
        }
        val chosen = CapturedStreamRules.chooseBetter(snap.captured, snap.stage1)
        var finalStatus = status
        if (chosen == null) {
            finalStatus = when {
                snap.sabrSeen -> CapturedStreamRules.STATUS_SABR_ONLY
                status == CapturedStreamRules.STATUS_CAPTURING -> CapturedStreamRules.STATUS_NO_CAPTURE
                else -> status
            }
        }
        diagnostics = diagnostics.copy(
            stage = "2",
            status = finalStatus,
            capturedItags = snap.itags,
            sabrSeen = snap.sabrSeen
        )
        syncCaptureDiagnostics()
        if (chosen == null) {
            stopExtractorPage()
            triggerFallback(
                if (finalStatus == CapturedStreamRules.STATUS_SABR_ONLY) FallbackTrigger.NO_PLAIN_URL
                else FallbackTrigger.TIMEOUT
            )
            return
        }
        // 확정 즉시 숨김 WebView 를 about:blank 로 내리는 것은 applySelection 끝에서 합니다.
        applySelection(chosen, pendingStartMs, announceResume = true)
    }

    private fun run403ProbeAsync(
        url: String,
        track: String,
        cookie: String,
        baseHeaders: Map<String, String>
    ) {
        val ua = baseHeaders["User-Agent"].orEmpty().ifBlank { PLAYER_UA }
        val origin = baseHeaders["Origin"].orEmpty().ifBlank { "https://www.youtube.com" }
        val referer = baseHeaders["Referer"].orEmpty().ifBlank { "https://www.youtube.com/" }
        Thread({
            fun probe(mode: String, useHdr: Boolean, useCookie: Boolean): String {
                var conn: HttpURLConnection? = null
                return try {
                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = 2_500
                        readTimeout = 2_500
                        setRequestProperty("Range", "bytes=0-1")
                        if (useHdr) {
                            setRequestProperty("User-Agent", ua)
                            setRequestProperty("Origin", origin)
                            setRequestProperty("Referer", referer)
                        }
                        if (useCookie && cookie.isNotBlank()) {
                            setRequestProperty("Cookie", cookie)
                        }
                    }
                    val code = conn.responseCode
                    val redir = conn.getHeaderField("Location")
                    val redirTag = if (!redir.isNullOrBlank()) " redir=${PlaybackDebugLog.hostTagOf(redir)}" else ""
                    val ct = conn.getHeaderField("Content-Type").orEmpty().take(16)
                    val len = try {
                        val s = if (code in 200..299) conn.inputStream else conn.errorStream
                        s?.use { it.readBytes().size } ?: -1
                    } catch (_: Exception) { -1 }
                    "$mode=$code($ct,b=$len$redirTag)"
                } catch (e: Exception) {
                    "$mode=ERR_${e.javaClass.simpleName.take(10)}"
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
            fun probeCustom(mode: String, rangeHdr: String?, aeHdr: String?): String {
                var conn: HttpURLConnection? = null
                return try {
                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = 2_500
                        readTimeout = 2_500
                        if (rangeHdr != null) setRequestProperty("Range", rangeHdr)
                        if (aeHdr != null) setRequestProperty("Accept-Encoding", aeHdr)
                        setRequestProperty("User-Agent", ua)
                        setRequestProperty("Origin", origin)
                        setRequestProperty("Referer", referer)
                    }
                    val code = conn.responseCode
                    val ct = conn.getHeaderField("Content-Type").orEmpty().take(12)
                    "$mode=$code($ct)"
                } catch (e: Exception) {
                    "$mode=ERR_${e.javaClass.simpleName.take(8)}"
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
            val r1 = probeCustom("r1b", "bytes=0-1", null)
            val r2 = probeCustom("r2m", "bytes=0-2097151", null)
            val r3 = probeCustom("noR", null, null)
            val r4 = probeCustom("aeId", "bytes=0-1", "identity")
            PlaybackDebugLog.add("PROBE", "track=$track $r1 $r2 $r3 $r4")
        }, "probe-403").start()
    }

    private fun showDiagnosticsDialog() {
        syncCaptureDiagnostics()
        val guide = PlaybackFailureGuide.explainDiagnostics(diagnostics, policy.autoFallbackCount > 0)
        val log = diagnostics.toShortLog().ifBlank { "진단 정보가 없습니다" }
        PlaybackDebugLogUi.showDialog(
            this,
            log,
            hint = if (guide.isHealthy) "" else guide.hintLine(),
            onRetry = { retryCurrentVideo() }
        )
    }

    /**
     * v1.42: 사용자가 실패 안내에서 "다시 시도"를 누른 경우.
     * 실패 직후의 캐시·상태를 초기화하고 폴백 정책을 첫 시도와 같은 조건으로 되돌려 현재 영상을 다시 준비합니다.
     */
    private fun retryCurrentVideo() {
        if (destroyed || isFinishing) return
        fallbackInProgress = false
        deletedHandled = false
        noticeOverlay.visibility = View.GONE
        policy.onManualRetry()
        StreamPrefetchCache.invalidate(currentVideoId)
        // v1.43: 다시 시도 시 해당 (netKey, videoId) 경로 캐시·실패 플래그·1MB 프로브 제한을 초기화합니다.
        val liveNetKey = AndroidNetKey.current(this)
        PlaybackRouteCacheProvider.get(this).clearKey(liveNetKey, currentVideoId)
        if (liveNetKey != routeNetKey) PlaybackRouteCacheProvider.get(this).clearKey(routeNetKey, currentVideoId)
        clearSrv403Skipped(currentVideoId)
        PhoneRangeDataSource.resetProbe1M(currentVideoId)
        PlaybackDebugLog.add("RETRY", "manual id=$currentVideoId route_cleared=1")
        toast("다시 시도합니다")
        loadCurrentVideo()
    }

    /**
     * v1.51: 유튜브에서 삭제된 영상으로 확인되면 더 진행하지 않고
     * “유튜브에서 삭제된 영상입니다. 앱에서도 안 뜨게 할까요?” 확인 창을 띄웁니다.
     * - 숨기기: videoId 를 영구 숨김 목록에 추가하고 재생 화면을 닫습니다(목록에서 즉시 사라짐).
     * - 유지: 영상은 남기고 목록에 “삭제된 영상” 표시만 남깁니다.
     */
    private fun handleVideoDeleted(source: String) {
        if (destroyed || isFinishing || deletedHandled) return
        deletedHandled = true
        val id = currentVideoId
        PlaybackDebugLog.add("DELETED", "id=$id src=$source")
        val store = deletedStore ?: DeletedVideoStore(applicationContext).also { deletedStore = it }
        if (YouTubeParser.isValidVideoId(id)) store.markDeleted(id)
        fallbackInProgress = true
        cancelExtraction()
        cancelPhoneInnerTube()
        cancelStage0()
        cancelBgUpgrade()
        loadingOverlay.visibility = View.GONE
        try {
            player?.pause()
        } catch (_: Exception) {
        }
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("삭제된 영상")
            .setMessage("유튜브에서 삭제된 영상입니다. 앱에서도 안 뜨게 할까요?")
            .setPositiveButton("숨기기") { _, _ ->
                if (YouTubeParser.isValidVideoId(id)) store.hide(id)
                toast("앱 목록에서 숨겼습니다")
                if (!isFinishing) finish()
            }
            .setNegativeButton("유지") { _, _ ->
                toast("앱 목록에 '삭제된 영상'으로 표시했습니다")
                if (!isFinishing) finish()
            }
            .setOnCancelListener {
                if (!isFinishing) finish()
            }
            .show()
    }

    private fun showNotice(title: String, message: String, hint: String, showButtons: Boolean) {
        noticeTitle.text = title
        noticeText.text = message
        noticeHint.text = hint
        noticeHint.visibility = if (hint.isBlank()) View.GONE else View.VISIBLE
        val btnVisibility = if (showButtons) View.VISIBLE else View.GONE
        btnNoticeRetry.visibility = btnVisibility
        btnNoticeWeb.visibility = btnVisibility
        btnNoticeDiag.visibility = btnVisibility
        noticeOverlay.visibility = View.VISIBLE
    }

    /** /private-proxy 직행·폴백 폴딩용 선택 복제본(영상/오디오 URL 만 프록시 경로로 바꿉니다). */
    private fun buildProxySelection(
        selection: StreamSelection,
        baseUrl: String,
        apiToken: String,
        videoId: String,
        maxHeight: Int = ServerResolverRules.DEFAULT_MAX_HEIGHT
    ): StreamSelection {
        val vProxy = "$baseUrl/private-proxy?video_id=$videoId&track=video&max_height=$maxHeight"
        val aProxy = "$baseUrl/private-proxy?video_id=$videoId&track=audio&max_height=$maxHeight"
        val pHdrs = mapOf(ServerResolverRules.HEADER_API_KEY to apiToken)
        return when (selection) {
            is StreamSelection.Merged -> selection.copy(videoUrl = vProxy, audioUrl = aProxy, httpHeaders = pHdrs)
            is StreamSelection.Progressive -> selection.copy(url = vProxy, httpHeaders = pHdrs)
            else -> selection
        }
    }

    private fun isProxySelection(selection: StreamSelection): Boolean {
        val u = when (selection) {
            is StreamSelection.Merged -> selection.videoUrl
            is StreamSelection.Progressive -> selection.url
            else -> ""
        }
        return u.contains("/private-proxy?")
    }

    private fun applySelection(
        selection: StreamSelection,
        startAtMs: Long,
        announceResume: Boolean,
        showLoading: Boolean = true,
        phoneClient: String = ""
    ) {
        val exo = player ?: return
        if (destroyed) return
        // v1.43: proxyOnly 경로 캐시면 /private-proxy 로 직행합니다([SRV] proxy_only_direct).
        val routeCache = PlaybackRouteCacheProvider.get(this)
        var sel = selection
        var proxyDirect = sel.source == StreamSource.SERVER && isProxySelection(sel)
        if (sel.source == StreamSource.SERVER && !proxyDirect && routeCache.isProxyOnly(routeNetKey, currentVideoId)) {
            val cfg = ServerResolverStore(this).load()
            val base = ServerResolverRules.normalizeBaseUrl(cfg.baseUrl)
            if (base != null && cfg.apiToken.isNotBlank() && ServerResolverRules.isActive(cfg)) {
                val proxied = buildProxySelection(sel, base, cfg.apiToken, currentVideoId)
                if (proxied !== sel) {
                    sel = proxied
                    proxyDirect = true
                    PlaybackDebugLog.add("SRV", "proxy_only_direct id=$currentVideoId")
                }
            }
        }
        currentIsProxy = proxyDirect
        currentSelection = sel
        // v1.48: fast-start 360p 가 아닌 선택(서버 HD·폰 HD·캡처·웹 등)으로 바뀌면 업그레이드 대기를 해제합니다.
        if (sel.source != StreamSource.PHONE_FAST) fastStartUpgradePending = false
        val isPhoneSource = sel.source == StreamSource.PHONE || sel.source == StreamSource.PHONE_FAST
        val phoneClientTag = if (isPhoneSource) {
            phoneClient.trim().ifBlank { currentPhoneClient }.ifBlank { "none" }
        } else ""
        currentPhoneClient = if (isPhoneSource) phoneClientTag else ""
        if (isPhoneSource || sel.source == StreamSource.SERVER) TvHotspotProxyServer.setCurrentStream(currentVideoId, currentTitle, sel)
        if (showLoading) {
            loadingText.text = "고화질 재생 준비 중…"
            loadingOverlay.visibility = View.VISIBLE
        }

        val cookieStartMs = SystemClock.elapsedRealtime()
        val cookie = readYouTubeCookieHeader()
        val cookieMs = (SystemClock.elapsedRealtime() - cookieStartMs).coerceAtLeast(0L)
        val captured = when (sel.source) {
            StreamSource.CAPTURED -> synchronized(captureLock) { HashMap(capturedHeaders) }
            StreamSource.SERVER -> sel.httpHeaders
            StreamSource.PHONE -> sel.httpHeaders
            StreamSource.PHONE_FAST -> sel.httpHeaders
            StreamSource.DIRECT -> emptyMap()
        }
        val headers = LinkedHashMap<String, String>()
        var sendCookie = false
        if (proxyDirect) {
            // v1.43: /private-proxy 직행·폴백은 불필요한 Origin/Referer/Cookie 를 보내지 않고 X-API-Key 만 보냅니다.
            val apiKey = captured[ServerResolverRules.HEADER_API_KEY]?.takeIf { it.isNotBlank() }
                ?: sel.httpHeaders[ServerResolverRules.HEADER_API_KEY].orEmpty()
            if (apiKey.isNotBlank()) headers[ServerResolverRules.HEADER_API_KEY] = apiKey
        } else {
            headers["Referer"] = captured["Referer"]?.takeIf { it.isNotBlank() } ?: "https://www.youtube.com/"
            headers["Origin"] = captured["Origin"]?.takeIf { it.isNotBlank() } ?: "https://www.youtube.com"
            sendCookie = cookie.isNotBlank() && !(isPhoneSource && phoneForceNoCookie)
            if (sendCookie) headers["Cookie"] = cookie
            captured[ServerResolverRules.HEADER_API_KEY]?.takeIf { it.isNotBlank() }?.let { apiKey ->
                headers[ServerResolverRules.HEADER_API_KEY] = apiKey
                headers.remove("Cookie")
                sendCookie = false
            }
        }
        PlaybackDebugLog.add(
            "APPLY",
            "src=${sel.source} h=${sel.height} sendCookie=$sendCookie proxy=$proxyDirect cookieMs=$cookieMs " +
                "origin=${headers["Origin"] ?: "-"} ref=${headers["Referer"] ?: "-"}"
        )
        val userAgent = captured["User-Agent"]?.takeIf { it.isNotBlank() } ?: PLAYER_UA

        val rangeSource = isPhoneSource || sel.source == StreamSource.SERVER
        val netKeySnapshot = routeNetKey
        val videoIdSnapshot = currentVideoId
        // v1.46: phoneStable 보수화 — audio 포함 전체 2MB + READY 후 3초 무사고 + 403 없음일 때만 판정합니다.
        // 403 이 관찰되면 즉시 해제해 다음 탭부터 SERVER warm 을 다시 돌립니다.
        val phoneMonitor: PhoneStabilityMonitor? = if (sel.source == StreamSource.PHONE) {
            PhoneStabilityMonitor(
                videoId = videoIdSnapshot,
                separateAudio = sel is StreamSelection.Merged,
                onStable = {
                    PlaybackRouteCacheProvider.get(applicationContext).markPhoneStable(netKeySnapshot, videoIdSnapshot)
                },
                on403Release = { tr, it, p ->
                    val had = PlaybackRouteCacheProvider.get(applicationContext)
                        .releasePhoneStable(netKeySnapshot, videoIdSnapshot)
                    PlaybackDebugLog.add(
                        "ROUTE",
                        "phone_stable_release id=$videoIdSnapshot reason=phone403_internal track=$tr itag=$it pos=$p had=${if (had) 1 else 0}"
                    )
                }
            ).also { phoneStabilityMonitor = it }
        } else {
            phoneStabilityMonitor = null
            null
        }
        // v1.46: PHONE 403 복구 3단계(URL 재해석) 훅 — 같은 영상·트랙·itag 의 새 URL 을 폰에서 다시 해석합니다.
        // v1.48: PHONE_FAST(360p) 도 같은 훅을 쓰되, 재해석은 fast-start(360p, TVHTML5/MWEB 회전) 로 요청합니다.
        val phoneRecoveryHooks: PhoneRecoveryHooks? = if (isPhoneSource && videoIdSnapshot.isNotBlank()) {
            val resolveHeight = sel.height.takeIf { it > 0 }
            val fastStartRecovery = sel.source == StreamSource.PHONE_FAST
            val cookieSnapshot = readYouTubeCookieHeader()
            val monitorRef = phoneMonitor
            val budget = phoneRecoveryBudget
                ?: PhoneResolveBudget(RangeRetryRules.MAX_RESOLVE_PER_VIDEO).also { phoneRecoveryBudget = it }
            var hooksRef: PhoneRecoveryHooks? = null
            val created = PhoneRecoveryHooks(
                budget = budget,
                resolveUrl = { req ->
                    resolvePhoneUrlForRecovery(
                        videoIdSnapshot, cookieSnapshot, resolveHeight, req, hooksRef, fastStartRecovery
                    )
                },
                on403 = { tr, it, p, _ -> monitorRef?.on403(tr, it, p) }
            )
            hooksRef = created
            // v1.47: 초기 선택 클라이언트는 이미 써 본 것으로 표시 → 403 재해석은 다음 후보부터 회전합니다.
            if (phoneClientTag.isNotBlank() && phoneClientTag != "none") created.markClientUsed(phoneClientTag)
            created
        } else null
        val videoFactory: DataSource.Factory
        val audioFactory: DataSource.Factory
        if (rangeSource) {
            // v1.43: 트랙별( video=512KB/1MB, audio 동일 청크) 구분과 2MB phoneStable 계측을 위한 별도 DataSource
            videoFactory = PhoneRangeDataSource.Factory(
                userAgent, headers, sel.source, "video", videoIdSnapshot, null, phoneMonitor, phoneRecoveryHooks, phoneClientTag
            )
            audioFactory = PhoneRangeDataSource.Factory(
                userAgent, headers, sel.source, "audio", videoIdSnapshot, null, phoneMonitor, phoneRecoveryHooks, phoneClientTag
            )
        } else {
            val direct = DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(5_000)
                .setReadTimeoutMs(12_000)
                .setDefaultRequestProperties(headers)
            videoFactory = direct
            audioFactory = direct
        }
        val fastErrorPolicy = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                var err: Throwable? = loadErrorInfo.exception
                var depth = 0
                while (err != null && depth < 6) {
                    if (err is HttpDataSource.InvalidResponseCodeException &&
                        err.responseCode in setOf(400, 401, 403, 404, 410)
                    ) {
                        return C.TIME_UNSET
                    }
                    err = err.cause
                    depth++
                }
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
        val videoSourceFactory = DefaultMediaSourceFactory(videoFactory)
            .setLoadErrorHandlingPolicy(fastErrorPolicy)
        val audioSourceFactory = DefaultMediaSourceFactory(audioFactory)
            .setLoadErrorHandlingPolicy(fastErrorPolicy)

        try {
            val source = when (sel) {
                is StreamSelection.Merged -> {
                    val videoItem = MediaItem.Builder()
                        .setUri(sel.videoUrl)
                        .setMediaId(currentVideoId)
                        .build()
                    val audioItem = MediaItem.Builder()
                        .setUri(sel.audioUrl)
                        .setMediaId("${currentVideoId}-audio")
                        .build()
                    MergingMediaSource(
                        videoSourceFactory.createMediaSource(videoItem),
                        audioSourceFactory.createMediaSource(audioItem)
                    )
                }
                is StreamSelection.Progressive -> {
                    val item = MediaItem.Builder()
                        .setUri(sel.url)
                        .setMediaId(currentVideoId)
                        .build()
                    videoSourceFactory.createMediaSource(item)
                }
                is StreamSelection.WebFallback -> return
            }
            if (startAtMs > 0L) {
                exo.setMediaSource(source, startAtMs)
            } else {
                exo.setMediaSource(source)
            }
            exo.playbackParameters = PlaybackParameters(currentSpeed)
            exo.prepare()
            PlaybackDebugLog.add("PREP", "src=${sel.source} h=${sel.height} startAtMs=$startAtMs proxy=$proxyDirect")
            val sourceLabel = sourceLabelFor(sel.source)
            if (startAtMs > 0L) {
                if (announceResume) {
                    toast("이어보기 ${formatDuration(startAtMs)} · ${sel.qualityLabel} ($sourceLabel)")
                }
            } else if (announceResume) {
                toast("ExoPlayer · ${sel.qualityLabel} ($sourceLabel)")
            }
            exo.playWhenReady = true
            updateQualityChip(sel)
            updatePlayUi()
            stopExtractorPage()
            // 재생이 시작되면 플레이리스트의 다음 영상 1개를 백그라운드에서 조용히 미리 해석합니다.
            maybePrefetchNextVideo()
        } catch (_: Exception) {
            triggerFallback(FallbackTrigger.PLAYER_ERROR)
        }
    }

    /**
     * v1.21: 백그라운드 프리페치 기본 OFF — 서버 보호를 위해 재생 시작 시 다음 영상
     * `GET /private-resolve` 를 전혀 호출하지 않습니다(기본 `FastStartupRules.BACKGROUND_PREFETCH_ENABLED = false` → 서버 부하 0).
     * v1.20: 플레이리스트의 다음 영상 1개를 `GET /private-resolve` 로 조용히 프리페치해
     * [StreamPrefetchCache] 에 저장합니다. 실패는 완전 무시하고 토스트·진단에도 남기지 않습니다.
     */
    private fun maybePrefetchNextVideo() {
        if (destroyed) return
        if (ServerResolverRules.isActive(ServerResolverStore(this).load())) return
        val nextId = FastStartupRules.nextVideoId(playlistIds, playlistIndex)
        if (nextId.isEmpty()) return
        val maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT
        if (StreamPrefetchCache.containsFresh(nextId, maxHeight, System.currentTimeMillis())) return

        val phoneAllowed = FastStartupRules.isPhonePrefetchAllowed()
        val serverAllowed = FastStartupRules.isBackgroundPrefetchAllowed()
        if (!phoneAllowed && !serverAllowed) return

        val cookie = if (phoneAllowed) readYouTubeCookieHeader() else ""
        val cfg = if (serverAllowed) ServerResolverStore(this).load() else null
        if (cookie.isBlank() && (cfg == null || !ServerResolverRules.isActive(cfg))) return

        synchronized(prefetchLock) {
            if (prefetchInFlightId == nextId) return
            prefetchInFlightId = nextId
        }
        Thread({
            try {
                if (cookie.isNotBlank()) {
                    val phoneOutcome = PhoneInnerTubeResolver.resolve(nextId, cookie, decipher = EjsWebViewCipherDecipher)
                    if (phoneOutcome is PhoneInnerTubeOutcome.Success) {
                        StreamPrefetchCache.put(nextId, maxHeight, phoneOutcome.toServerSuccess(), System.currentTimeMillis())
                        return@Thread
                    }
                }
                if (cfg != null && ServerResolverRules.isActive(cfg)) {
                    val outcome = PrivateResolveClient.resolve(cfg, nextId, maxHeight)
                    if (outcome is ServerResolveOutcome.Success) {
                        StreamPrefetchCache.put(nextId, maxHeight, outcome, System.currentTimeMillis())
                    }
                }
            } catch (_: Exception) {
                // 프리페치 실패는 재생 흐름에 영향을 주지 않습니다.
            } finally {
                synchronized(prefetchLock) {
                    if (prefetchInFlightId == nextId) prefetchInFlightId = ""
                }
            }
        }, "prefetch-next").start()
    }

    private fun stopExtractorPage() {
        // 추출/가로채기가 끝나면 숨김 WebView 의 watch 페이지가 자체 미디어를 더 받지 않게 비웁니다.
        synchronized(captureLock) {
            stage2Armed = false
            stage2Active = false
            preCaptured.clear()
        }
        stage2Token++
        hideExtractorWebView()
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
            val selectionNow = currentSelection ?: return@setOnMenuItemClickListener true
            val json = parsedJson
            val chosenHeight: Int? = if (item.itemId == QUALITY_AUTO_ID) {
                null
            } else {
                options.getOrNull(item.itemId - QUALITY_OPTION_BASE)?.height
            }
            preferHeight = chosenHeight
            if (selectionNow.source == StreamSource.PHONE || selectionNow.source == StreamSource.PHONE_FAST) {
                // 폰 직접 인증 InnerTube(및 360p fast-start): 다른 해상도를 고르면 그 화질로 다시 해석합니다(실패 시 현재 화면 유지).
                val keepPos = try {
                    player?.currentPosition ?: 0L
                } catch (_: Exception) {
                    0L
                }
                val wasPlaying = player?.playWhenReady ?: true
                toast(if (chosenHeight == null) "자동 화질 불러오는 중…" else "${chosenHeight}p 화질 불러오는 중…")
                startPhoneInnerTube(
                    videoId = currentVideoId,
                    serverConfig = ServerResolverStore(this).load(),
                    preferHeight = chosenHeight,
                    keepPos = keepPos,
                    restorePlay = wasPlaying,
                    qualitySwitch = true
                )
                showControls(autoHide = wasPlaying)
                return@setOnMenuItemClickListener true
            }
            if (selectionNow.source == StreamSource.SERVER) {
                // 서버(Stage 0) 해석: 다른 해상도를 고르면 max_height={선택}으로 재호출합니다.
                val cfg = ServerResolverStore(this).load()
                if (!ServerResolverRules.isActive(cfg)) {
                    toast("서버 설정이 꺼져 있어 화질을 바꿀 수 없습니다")
                } else {
                    val keepPos = try {
                        player?.currentPosition ?: 0L
                    } catch (_: Exception) {
                        0L
                    }
                    val wasPlaying = player?.playWhenReady ?: true
                    val maxHeight = chosenHeight ?: ServerResolverRules.DEFAULT_MAX_HEIGHT
                    toast(if (chosenHeight == null) "자동 화질 불러오는 중…" else "${chosenHeight}p 화질 불러오는 중…")
                    startStage0(
                        config = cfg,
                        videoId = currentVideoId,
                        maxHeight = maxHeight,
                        keepPos = keepPos,
                        restorePlay = wasPlaying,
                        qualitySwitch = true
                    )
                }
                showControls(autoHide = selectionNow.source == StreamSource.SERVER)
                return@setOnMenuItemClickListener true
            }
            val keepPos = try {
                player?.currentPosition ?: 0L
            } catch (_: Exception) {
                0L
            }
            val wasPlaying = player?.playWhenReady ?: true
            val capturedNow: StreamSelection? = synchronized(captureLock) {
                stage2Buffer?.buildSelection(chosenHeight)
            }
            val direct = if (json != null) StreamSelector.select(json, chosenHeight) else null
            val next = CapturedStreamRules.chooseBetter(capturedNow, direct)
            if (next == null || next is StreamSelection.WebFallback) {
                toast("선택한 화질은 바로 재생할 수 없습니다")
            } else {
                applySelection(next, keepPos, announceResume = false)
                player?.playWhenReady = wasPlaying
            }
            showControls(autoHide = wasPlaying)
            true
        }
        menu.show()
    }

    private fun sourceLabelFor(source: StreamSource): String = when (source) {
        StreamSource.CAPTURED -> "HD가로채기"
        StreamSource.SERVER -> "서버 yt-dlp"
        StreamSource.PHONE -> "폰 직접 인증"
        StreamSource.PHONE_FAST -> "폰 빠른 시작"
        StreamSource.DIRECT -> "직접"
    }

    private fun updateQualityChip(selection: StreamSelection) {
        val label = selection.qualityLabel.ifBlank { "자동" }
        val sourceLabel = sourceLabelFor(selection.source)
        lastSourceText = "ExoPlayer · $label ($sourceLabel)"
        btnQuality.contentDescription = "화질 선택 · $lastSourceText"
        // v1.48: 360p 즉시 재생 중에는 서버 HD 도착을 기다린다는 표시를 기존 화질 배지에 작게 띄웁니다.
        btnQuality.text = if (selection.source == StreamSource.PHONE_FAST && fastStartUpgradePending) {
            "$label → 720p 준비 중…"
        } else {
            label
        }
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
        if (destroyed || fallbackInProgress || deletedHandled) return
        syncCaptureDiagnostics()
        if (diagnostics.status.isBlank() || diagnostics.status == CapturedStreamRules.STATUS_OK ||
            diagnostics.status == CapturedStreamRules.STATUS_CAPTURING
        ) {
            diagnostics = diagnostics.copy(status = trigger.name)
        }
        val guide = PlaybackFailureGuide.explainDiagnostics(diagnostics, autoFallbackUsed = false)
        if (!policy.onTrigger(trigger)) {
            // 자동 폴백을 이미 쓴 경우: 막힌 화면 대신 원인·조치와 다시 시도/웹으로 보기/진단 버튼을 보여 줍니다.
            loadingOverlay.visibility = View.GONE
            showNotice(
                title = guide.title.ifBlank { "재생할 수 없어요" },
                message = policy.messageFor(trigger),
                hint = guide.hintLine(),
                showButtons = true
            )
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
        showNotice(
            title = "웹 재생으로 전환 중…",
            message = policy.messageFor(trigger),
            hint = guide.action,
            showButtons = false
        )
        toast("인앱 유튜브 웹 전환 · ${diagnostics.status.ifBlank { trigger.name }}")
        handler.postDelayed({
            if (!destroyed) openWebInternal()
        }, FALLBACK_DELAY_MS)
    }

    /** 최종 폴백: 로그인된 유튜브 앱으로 엽니다(비공개도 재생). 실패하면 false를 돌려 웹으로 이어갑니다. */
    private fun openInYouTubeApp(): Boolean {
        if (destroyed || isFinishing) return false
        val base = YouTubeParser.canonicalWatchUrl(currentVideoId)
        if (base.isBlank()) return false
        val posSec = try { (player?.currentPosition ?: 0L) / 1000L } catch (_: Exception) { 0L }
        val url = if (posSec > 3L) "$base&t=${posSec}s" else base
        return try {
            cancelExtraction()
            saveProgressNow()
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                setPackage("com.google.android.youtube")
            })
            finish()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun openWebInternal() {
        if (destroyed || isFinishing) return
        cancelExtraction()
        saveProgressNow()
        val url = YouTubeParser.canonicalWatchUrl(currentVideoId).ifBlank {
            YouTubeWebActivity.HOME_URL
        }
        syncCaptureDiagnostics()
        val diagLog = diagnostics.toShortLog()
        val intent = Intent(this, YouTubeWebActivity::class.java)
            .putExtra(YouTubeWebActivity.EXTRA_URL, url)
            .putExtra(YouTubeWebActivity.EXTRA_TITLE, currentTitle)
            .putExtra(YouTubeWebActivity.EXTRA_VIDEO_ID, currentVideoId)
            .putExtra(YouTubeWebActivity.EXTRA_PLAYLIST_INDEX, playlistIndex)
            .putExtra(YouTubeWebActivity.EXTRA_DIAGNOSTICS_LOG, diagLog)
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

    override fun onResume() {
        super.onResume()
        if (!destroyed && (awaitingExtraction || stage2Active)) {
            showExtractorWebView()
        }
    }

    override fun onPause() {
        super.onPause()
        saveProgressNow()
        try {
            extractWebView?.onPause()
        } catch (_: Exception) {
        }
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
        unregisterServiceWorkerCapture()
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
        private const val SRV_403_SKIP_MS = 10L * 60L * 1000L
        private val srv403SkipUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private fun isSrv403Skipped(videoId: String): Boolean =
            (srv403SkipUntil[videoId] ?: 0L) > System.currentTimeMillis()
        private fun markSrv403Skipped(videoId: String) {
            if (videoId.isNotBlank()) srv403SkipUntil[videoId] = System.currentTimeMillis() + SRV_403_SKIP_MS
        }
        private fun clearSrv403Skipped(videoId: String) {
            if (videoId.isNotBlank()) srv403SkipUntil.remove(videoId)
        }
        const val EXTRA_FROM_PLAYER = "extra_from_player"

        const val PLAYER_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private const val UI_TICK_MS = 500L
        private const val PROGRESS_SAVE_MS = 2500L
        private const val AUTO_HIDE_MS = 3500L
        private const val SEEK_STEP_MS = 10_000L
        private const val EXTRACTION_TIMEOUT_MS = 12_000L
        private const val POLL_INTERVAL_MS = 200L
        private const val MAX_EXTRACT_POLLS = 20
        private const val FALLBACK_DELAY_MS = 800L
        private const val QUALITY_AUTO_ID = 1
        private const val QUALITY_OPTION_BASE = 100
        private const val STATE_INDEX = "state_playlist_index"

        // Stage 2(HD 가로채기) 타이밍/한도
        private const val STAGE2_TICK_MS = 250L
        private const val STAGE2_HARD_TIMEOUT_MS = 12_000L
        private const val STAGE2_UPGRADE_WAIT_MS = 5_000L
        private const val STAGE2_SETTLE_MS = 200L
        private const val PRE_CAPTURE_LIMIT = 24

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

        /** 페이지의 모든 <video>를 음소거합니다(숨김 WebView 무음 필수). 새 <video>·재생 이벤트에도 즉시 적용. */
        private val MUTE_JS = """
            (function(){
              try {
                var muteAll = function(){
                  var vs = document.querySelectorAll('video');
                  for (var i = 0; i < vs.length; i++) {
                    try { vs[i].muted = true; vs[i].volume = 0; } catch (e) {}
                  }
                };
                muteAll();
                if (!window.__t05MuteHooked) {
                  window.__t05MuteHooked = true;
                  try {
                    document.addEventListener('play', function(ev){
                      try {
                        if (ev.target && ev.target.tagName === 'VIDEO') {
                          ev.target.muted = true;
                          ev.target.volume = 0;
                        }
                      } catch (e0) {}
                    }, true);
                    document.addEventListener('volumechange', function(ev){
                      try {
                        if (ev.target && ev.target.tagName === 'VIDEO' && (!ev.target.muted || ev.target.volume > 0)) {
                          ev.target.muted = true;
                          ev.target.volume = 0;
                        }
                      } catch (e1) {}
                    }, true);
                  } catch (e2) {}
                  try {
                    var mo = new MutationObserver(function(){ muteAll(); });
                    mo.observe(document.documentElement, { childList: true, subtree: true });
                  } catch (e3) {}
                }
              } catch (e) {}
            })()
        """.trimIndent()

        /**
         * Stage 2 주기 주입 스크립트:
         * - 모든 <video> 무음 유지
         * - movie_player 가용 최고 화질(highres > hd2160 > hd1440 > hd1080 > hd720 > ...)으로 강제
         * - 일시정지면 muted 재생 시도 + 큰 재생 버튼 클릭
         */
        private val STAGE2_JS = """
            (function(){
              try {
                var vs = document.querySelectorAll('video');
                for (var i = 0; i < vs.length; i++) {
                  var v = vs[i];
                  try { v.muted = true; v.volume = 0; } catch (e0) {}
                  try {
                    if (v.paused || v.ended) {
                      var pr = v.play();
                      if (pr && pr.catch) { pr.catch(function(){}); }
                    }
                  } catch (e1) {}
                }
                var p = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                if (p) {
                  try {
                    var levels = (p.getAvailableQualityLevels && p.getAvailableQualityLevels()) || [];
                    var order = ['highres','hd2160','hd1440','hd1080','hd720','large','medium','small','tiny'];
                    var best = '';
                    for (var qi = 0; qi < order.length; qi++) {
                      if (levels.indexOf(order[qi]) >= 0) { best = order[qi]; break; }
                    }
                    if (!best) best = levels.length ? levels[0] : 'highres';
                    if (p.setPlaybackQualityRange) {
                      try { p.setPlaybackQualityRange(best, best); } catch (e2) {}
                    }
                    if (p.setPlaybackQuality) {
                      try { p.setPlaybackQuality(best); } catch (e3) {}
                    }
                  } catch (e4) {}
                }
                var btn = document.querySelector('.ytp-large-play-button');
                if (btn) {
                  try { if (btn.offsetParent !== null) btn.click(); } catch (e5) {}
                }
                try {
                  var pv = document.querySelector('video');
                  if (pv && (pv.paused || pv.ended)) {
                    var pb = document.querySelector('.ytp-play-button');
                    if (pb) pb.click();
                  }
                } catch (e6) {}
              } catch (e) {}
            })()
        """.trimIndent()

        /** 숨김 WebView 의 <video> 재생 상태만 토큰으로 돌려줍니다(playing / paused / missing). */
        private val PLAYSTATE_JS = """
            (function(){
              try {
                var v = document.querySelector('video');
                if (!v) return 'missing';
                if (v.paused || v.ended) return 'paused';
                return 'playing';
              } catch (e) { return 'missing'; }
            })()
        """.trimIndent()

        /**
         * performance.getEntriesByType('resource') 와 <video>.currentSrc 에서 googlevideo videoplayback URL 만 추려
         * JSON 으로 돌려줍니다. URL 은 내부 버퍼로만 전달되며 로그·진단·토스트에는 절대 쓰지 않습니다.
         * 함께 window.ytplayer.config.args.player_response / movie_player.getVideoData() 로
         * 실제 요청 호스트 토큰(ph: googlevideo / other / none)도 가볍게 판별합니다.
         */
        private val PERF_CAPTURE_JS = """
            (function(){
              try {
                var entries = [];
                try { entries = (performance && performance.getEntriesByType) ? performance.getEntriesByType('resource') : []; } catch (e0) { entries = []; }
                var total = entries ? entries.length : 0;
                var urls = [];
                var seen = {};
                for (var i = 0; i < total; i++) {
                  var n = (entries[i] && entries[i].name) ? String(entries[i].name) : '';
                  if (!n || n.indexOf('googlevideo.com/videoplayback') < 0) continue;
                  if (seen[n]) continue;
                  seen[n] = 1;
                  urls.push(n);
                }
                try {
                  var v = document.querySelector('video');
                  var cur = v ? String(v.currentSrc || v.src || '') : '';
                  if (cur && cur.indexOf('googlevideo.com/videoplayback') >= 0 && !seen[cur]) {
                    seen[cur] = 1;
                    urls.push(cur);
                  }
                } catch (e1) {}
                if (urls.length > 24) urls = urls.slice(urls.length - 24);
                var ph = 'none';
                try {
                  var pr = null;
                  try { pr = (window.ytplayer && ytplayer.config && ytplayer.config.args) ? ytplayer.config.args.player_response : null; } catch (e2) {}
                  if (pr && typeof pr === 'object') {
                    try { pr = JSON.stringify(pr); } catch (e3) { pr = null; }
                  }
                  if (typeof pr === 'string' && pr.length > 0) {
                    ph = pr.indexOf('googlevideo.com/videoplayback') >= 0 ? 'googlevideo' : 'other';
                  } else {
                    var mp = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                    if (mp && typeof mp.getVideoData === 'function') {
                      var d = mp.getVideoData();
                      if (d) {
                        var s = '';
                        try { s = JSON.stringify(d); } catch (e4) { s = ''; }
                        ph = s.indexOf('googlevideo.com') >= 0 ? 'googlevideo' : 'other';
                      }
                    } else {
                      var v2 = document.querySelector('video');
                      var cs = v2 ? String(v2.currentSrc || v2.src || '') : '';
                      if (cs.indexOf('googlevideo.com/videoplayback') >= 0) ph = 'googlevideo';
                      else if (cs) ph = 'other';
                    }
                  }
                } catch (e5) {}
                return JSON.stringify({n: total, u: urls, ph: ph});
              } catch (e) {
                return JSON.stringify({n: 0, u: [], ph: 'none'});
              }
            })()
        """.trimIndent()
    }
}
