package com.dsa.test05

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var storage: TravelStorage
    private var folders: MutableList<TripFolder> = mutableListOf()
    private var videos: MutableList<TravelVideo> = mutableListOf()
    private var selectedFolderId: String? = null
    private var sortMode: SortMode = SortMode.DATE_DESC
    private var searchQuery: String = ""
    private var privateOnly: Boolean = false
    private var unwatchedOnly: Boolean = false
    private var resumeOnly: Boolean = false
    private var viewMode: ViewMode = ViewMode.DEFAULT

    private var displayedVideos: List<TravelVideo> = emptyList()
    /** v1.51: 숨긴 영상을 제외한 전체 목록(카드·검색·재개 카드 공통 기준). */
    private var visibleVideos: List<TravelVideo> = emptyList()
    private lateinit var deletedStore: DeletedVideoStore
    private var hiddenIds: Set<String> = emptySet()
    private var deletedIds: Set<String> = emptySet()
    private var selectionMode: Boolean = false
    private val selectedIds = linkedSetOf<String>()
    private var pendingShared: PendingShared? = null

    private lateinit var rootLayout: View
    private lateinit var chipGroup: ChipGroup
    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptySubtitle: TextView
    private lateinit var btnEmptyAdd: MaterialButton
    private lateinit var btnEmptyCollect: MaterialButton
    private lateinit var sortButton: MaterialButton
    private lateinit var statsText: TextView
    private lateinit var loginStatusBadge: TextView
    private lateinit var selectionBar: MaterialCardView
    private lateinit var selectionCountText: TextView
    private lateinit var btnSelectAll: MaterialButton
    private lateinit var btnBulkMove: MaterialButton
    private lateinit var btnBulkDelete: MaterialButton
    private lateinit var btnBulkMore: MaterialButton
    private lateinit var btnCancelSelection: MaterialButton
    private lateinit var btnSelectMode: MaterialButton
    private lateinit var fabAddVideo: ExtendedFloatingActionButton
    private lateinit var chipPrivateOnly: Chip
    private lateinit var chipUnwatchedOnly: Chip
    private lateinit var chipResumeOnly: Chip
    private lateinit var chipGroupViewMode: ChipGroup
    private lateinit var chipViewLarge: Chip
    private lateinit var chipViewSmall: Chip
    private lateinit var chipViewList: Chip
    private lateinit var searchEdit: EditText
    private lateinit var adapter: VideoAdapter
    private lateinit var btnTvHotspot: MaterialButton
    private lateinit var tvStatusBox: View
    private lateinit var tvStatusText: TextView
    private lateinit var resumeCard: MaterialCardView
    private lateinit var resumeTitleText: TextView
    private lateinit var resumeMetaText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null
    /** 목록 진입 시 서버 /private-prefetch 를 이 Activity 에서 한 번만 보내도록 합니다. */
    private var listServerPrefetchDone = false
    private var listPhonePrefetchDone = false

    private data class PendingShared(val url: String, val videoId: String, val title: String)

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                val json = BackupPayload(folders, videos).toJsonString()
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { out ->
                    out.write(json)
                } ?: throw IllegalStateException("파일을 쓸 수 없습니다")
                toast("백업을 내보냈습니다 (${folders.size}개 여행 · ${videos.size}개 영상)")
            } catch (e: Exception) {
                toast("백업 실패: ${e.message ?: "알 수 없는 오류"}")
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw IllegalStateException("파일을 읽을 수 없습니다")
                val data = BackupPayload.fromJsonString(raw).normalized()
                AlertDialog.Builder(this)
                    .setTitle("백업 가져오기")
                    .setMessage("기존 데이터를 백업 내용으로 바꿉니다.\n\n폴더 ${data.folders.size}개 · 동영상 ${data.videos.size}개\n\n계속할까요?")
                    .setPositiveButton("가져오기") { _, _ ->
                        folders = data.folders.toMutableList()
                        videos = data.videos.toMutableList()
                        selectedFolderId = folders.firstOrNull()?.id
                        if (selectionMode) exitSelectionMode()
                        ensureSelectionValid()
                        saveUiPrefs()
                        save()
                        refreshAll()
                        toast("백업을 가져왔습니다")
                    }
                    .setNegativeButton("취소", null)
                    .show()
            } catch (e: Exception) {
                toast("가져오기 실패: ${e.message ?: "백업 파일 형식을 확인해 주세요"}")
            }
        }
    }

    private val collectLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val json = result.data?.getStringExtra(YouTubeWebActivity.EXTRA_COLLECTED_JSON)
            if (!json.isNullOrBlank()) showCollectedVideos(json)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EjsWebViewCipherDecipher.init(applicationContext)
        TvHotspotProxyServer.init(applicationContext)
        TvHotspotProxyServer.setCookieProvider {
            val cm = try { CookieManager.getInstance() } catch (_: Exception) { null }
            val raw = linkedMapOf<String, String?>()
            if (cm != null) for (u in listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com")) raw[u] = try { cm.getCookie(u) } catch (_: Exception) { null }
            NetscapeCookieFormatter.merge(raw).filter { it.domain == NetscapeCookieFormatter.DOMAIN_YOUTUBE && it.value.isNotEmpty() }.joinToString("; ") { "${it.name}=${it.value}" }
        }
        if (TvHotspotStore(this).load().enabled) TvHotspotProxyService.startService(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        applySystemBarAppearance()

        rootLayout = findViewById(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), bars.bottom)
            insets
        }

        bindViews()

        storage = TravelStorage(this)
        val data = storage.loadData()
        folders = data.folders.toMutableList()
        videos = data.videos.toMutableList()
        deletedStore = DeletedVideoStore(this)
        loadDeletedMarks()
        loadUiPrefs()
        ensureSelectionValid()

        adapter = VideoAdapter(
            onClick = { video -> if (selectionMode) toggleSelection(video) else openVideo(video) },
            onLongClick = { video -> if (selectionMode) toggleSelection(video) else showVideoMenu(video) },
            onCopy = { video -> copyLink(video) },
            onShare = { video ->
                shareText(video.title + "\n" + YouTubeUtils.watchUrl(video.videoId, video.url))
            },
            onToggleSelect = { video -> if (selectionMode) toggleSelection(video) },
            folderNameProvider = { id -> folders.firstOrNull { it.id == id }?.name ?: "" },
            formatDuration = { ms -> formatDuration(ms) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        setupSwipeActions()

        restoreFilterChips()
        setupListeners()
        updateSortLabel()
        refreshAll()
        handleSharedIntent(intent)
        UpdateChecker.check(this, manual = false)
    }

    private fun bindViews() {
        chipGroup = findViewById(R.id.chipGroupFolders)
        recycler = findViewById(R.id.recyclerVideos)
        emptyState = findViewById(R.id.emptyState)
        emptyTitle = findViewById(R.id.emptyTitle)
        emptySubtitle = findViewById(R.id.emptySubtitle)
        btnEmptyAdd = findViewById(R.id.btnEmptyAdd)
        btnEmptyCollect = findViewById(R.id.btnEmptyCollect)
        sortButton = findViewById(R.id.sortButton)
        statsText = findViewById(R.id.statsText)
        loginStatusBadge = findViewById(R.id.loginStatusBadge)
        selectionBar = findViewById(R.id.selectionBar)
        selectionCountText = findViewById(R.id.selectionCountText)
        btnSelectAll = findViewById(R.id.btnSelectAll)
        btnBulkMove = findViewById(R.id.btnBulkMove)
        btnBulkDelete = findViewById(R.id.btnBulkDelete)
        btnBulkMore = findViewById(R.id.btnBulkMore)
        btnCancelSelection = findViewById(R.id.btnCancelSelection)
        btnSelectMode = findViewById(R.id.btnSelectMode)
        fabAddVideo = findViewById(R.id.fabAddVideo)
        chipPrivateOnly = findViewById(R.id.chipPrivateOnly)
        chipUnwatchedOnly = findViewById(R.id.chipUnwatchedOnly)
        chipResumeOnly = findViewById(R.id.chipResumeOnly)
        chipGroupViewMode = findViewById(R.id.chipGroupViewMode)
        chipViewLarge = findViewById(R.id.chipViewLarge)
        chipViewSmall = findViewById(R.id.chipViewSmall)
        chipViewList = findViewById(R.id.chipViewList)
        styleFolderChip(chipViewLarge)
        styleFolderChip(chipViewSmall)
        styleFolderChip(chipViewList)
        searchEdit = findViewById(R.id.searchEdit)
        btnTvHotspot = findViewById(R.id.btnTvHotspot)
        tvStatusBox = findViewById(R.id.tvStatusBox)
        tvStatusText = findViewById(R.id.tvStatusText)
        resumeCard = findViewById(R.id.resumeCard)
        resumeTitleText = findViewById(R.id.resumeTitleText)
        resumeMetaText = findViewById(R.id.resumeMetaText)
    }

    private fun setupListeners() {
        findViewById<MaterialButton>(R.id.btnYouTubeLogin).setOnClickListener {
            openCollectMyVideos(YouTubeWebActivity.LOGIN_URL, "유튜브 로그인", askOnLogin = true)
        }
        findViewById<MaterialButton>(R.id.btnMyVideos).setOnClickListener {
            openCollectMyVideos(YouTubeWebActivity.MY_VIDEOS_URL, "내 동영상 목록", askOnLogin = false)
        }
        findViewById<MaterialButton>(R.id.btnCheckUpdate).setOnClickListener {
            UpdateChecker.check(this, manual = true)
        }
        btnTvHotspot.setOnClickListener { TvHotspotDialog.show(this) { updateTvStatusUi() } }
        tvStatusBox.setOnClickListener { TvHotspotDialog.show(this) { updateTvStatusUi() } }
        findViewById<MaterialButton>(R.id.btnServerSettings).setOnClickListener {
            showServerSettingsDialog()
        }
        findViewById<MaterialButton>(R.id.btnAddFolder).setOnClickListener { showFolderDialog(null) }
        findViewById<ImageButton>(R.id.btnEditFolder).setOnClickListener {
            currentFolder()?.let { showFolderDialog(it) } ?: toast("수정할 폴더가 없습니다")
        }
        findViewById<ImageButton>(R.id.btnDeleteFolder).setOnClickListener { deleteCurrentFolder() }
        findViewById<ImageButton>(R.id.btnShareFolder).setOnClickListener { shareCurrentFolder() }
        findViewById<ImageButton>(R.id.btnBackup).setOnClickListener { showBackupMenu() }
        fabAddVideo.setOnClickListener {
            showVideoDialog(null, clipboardYouTubeUrl())
        }
        sortButton.setOnClickListener { showSortMenu() }
        btnSelectMode.setOnClickListener {
            if (selectionMode) exitSelectionMode() else enterSelectionMode(null)
        }
        btnSelectAll.setOnClickListener {
            if (displayedVideos.isNotEmpty() && displayedVideos.all { selectedIds.contains(it.id) }) {
                selectedIds.clear()
            } else {
                selectedIds.clear()
                displayedVideos.forEach { selectedIds.add(it.id) }
            }
            adapter.notifyDataSetChanged()
            refreshSelectionCount()
        }
        btnBulkMove.setOnClickListener { promptBulkMove() }
        btnBulkDelete.setOnClickListener { promptBulkDelete() }
        btnBulkMore.setOnClickListener { promptBulkMore() }
        btnCancelSelection.setOnClickListener { exitSelectionMode() }

        chipPrivateOnly.setOnCheckedChangeListener { _, checked ->
            privateOnly = checked
            saveUiPrefs()
            refreshVideos()
        }
        chipUnwatchedOnly.setOnCheckedChangeListener { _, checked ->
            unwatchedOnly = checked
            saveUiPrefs()
            refreshVideos()
        }
        chipResumeOnly.setOnCheckedChangeListener { _, checked ->
            resumeOnly = checked
            saveUiPrefs()
            refreshVideos()
        }
        chipViewLarge.setOnClickListener { selectViewMode(ViewMode.LARGE) }
        chipViewSmall.setOnClickListener { selectViewMode(ViewMode.SMALL) }
        chipViewList.setOnClickListener { selectViewMode(ViewMode.LIST) }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                pendingSearch?.let { uiHandler.removeCallbacks(it) }
                val runnable = Runnable { refreshVideos() }
                pendingSearch = runnable
                uiHandler.postDelayed(runnable, 150)
            }

            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun restoreFilterChips() {
        chipPrivateOnly.isChecked = privateOnly
        chipUnwatchedOnly.isChecked = unwatchedOnly
        chipResumeOnly.isChecked = resumeOnly
        syncViewModeChips()
    }

    private fun syncViewModeChips() {
        chipViewLarge.isChecked = viewMode == ViewMode.LARGE
        chipViewSmall.isChecked = viewMode == ViewMode.SMALL
        chipViewList.isChecked = viewMode == ViewMode.LIST
    }

    private fun selectViewMode(mode: ViewMode) {
        if (viewMode == mode) {
            syncViewModeChips()
            return
        }
        viewMode = mode
        saveUiPrefs()
        syncViewModeChips()
        refreshVideos()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshLoginBadge()
        // v1.51: 재생 화면에서 “숨기기”를 골랐거나 돌아온 뒤 목록을 최신 숨김·삭제 표시로 다시 그립니다.
        if (::deletedStore.isInitialized) {
            loadDeletedMarks()
            refreshVideos()
        }
        syncPlaybackProgress()
        updateTvStatusUi()
        // 웹 재생 화면이 막 돌아오며 마지막 위치를 기록할 시간을 잠깐 준 뒤 한 번 더 맞춥니다.
        uiHandler.postDelayed({
            if (!isFinishing && !isDestroyed) syncPlaybackProgress()
        }, 1000)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
    }

    private fun applySystemBarAppearance() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
    }

    // ---------------------------------------------------------------- 저장/상태

    private fun uiPrefs() = getSharedPreferences("ui_prefs", MODE_PRIVATE)

    private fun loadUiPrefs() {
        val prefs = uiPrefs()
        sortMode = try {
            SortMode.valueOf(prefs.getString("sort_mode", SortMode.DATE_DESC.name) ?: SortMode.DATE_DESC.name)
        } catch (_: Exception) {
            SortMode.DATE_DESC
        }
        privateOnly = prefs.getBoolean("private_only", false)
        unwatchedOnly = prefs.getBoolean("unwatched_only", false)
        resumeOnly = prefs.getBoolean("resume_only", false)
        viewMode = ViewMode.fromStoredName(prefs.getString(ViewMode.PREF_KEY, null))
        selectedFolderId = prefs.getString("selected_folder", null)
    }

    private fun saveUiPrefs() {
        uiPrefs().edit()
            .putString("sort_mode", sortMode.name)
            .putBoolean("private_only", privateOnly)
            .putBoolean("unwatched_only", unwatchedOnly)
            .putBoolean("resume_only", resumeOnly)
            .putString(ViewMode.PREF_KEY, viewMode.storedName())
            .putString("selected_folder", selectedFolderId)
            .apply()
    }

    private fun ensureSelectionValid() {
        val current = selectedFolderId
        selectedFolderId = when {
            folders.isEmpty() -> null
            current == VideoQuery.ALL_FOLDERS -> if (folders.size > 1) current else folders.first().id
            current != null && folders.any { it.id == current } -> current
            else -> folders.first().id
        }
    }

    private fun save() {
        storage.saveData(BackupPayload(folders, videos))
    }

    // ---------------------------------------------------------------- v1.51 삭제 영상 숨김

    private fun loadDeletedMarks() {
        hiddenIds = deletedStore.hiddenIds()
        deletedIds = deletedStore.deletedIds()
    }

    /** 길게 누르기 메뉴의 “앱에서 숨기기”: 영구 숨김 목록에 추가하고 목록에서 즉시 뺍니다. */
    private fun hideVideoFromList(video: TravelVideo) {
        if (!YouTubeParser.isValidVideoId(video.videoId)) {
            toast("숨길 수 있는 영상 ID가 없습니다")
            return
        }
        deletedStore.hide(video.videoId)
        loadDeletedMarks()
        refreshVideos()
        toast("앱 목록에서 숨겼습니다 · 백업·캐시 관리에서 되돌릴 수 있어요")
    }

    private fun promptRestoreHiddenVideos() {
        val hiddenCount = hiddenIds.size
        if (hiddenCount <= 0) return
        AlertDialog.Builder(this)
            .setTitle("숨긴 영상 되돌리기")
            .setMessage("숨긴 영상 ${hiddenCount}개를 다시 목록에 표시할까요?")
            .setPositiveButton("다시 보이기") { _, _ ->
                val restored = deletedStore.restoreHidden()
                loadDeletedMarks()
                refreshAll()
                toast("숨긴 영상 ${restored}개를 다시 표시했습니다")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun currentFolder(): TripFolder? =
        if (selectedFolderId == VideoQuery.ALL_FOLDERS) null
        else folders.firstOrNull { it.id == selectedFolderId }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    // ---------------------------------------------------------------- 새로고침

    private fun refreshLoginBadge() {
        val loggedIn = YouTubeUtils.isLoggedIn()
        loginStatusBadge.text = if (loggedIn) "● 로그인됨" else "○ 로그인 전"
        loginStatusBadge.setBackgroundResource(if (loggedIn) R.drawable.bg_badge_watched else R.drawable.bg_pill_dark)
    }

    private fun refreshAll() {
        TvHotspotProxyServer.setCatalog(HiddenVideoRules.filterVisible(videos, hiddenIds))
        ensureSelectionValid()
        refreshChips()
        refreshVideos()
    }

    private fun styleFolderChip(chip: Chip) {
        chip.isCheckable = true
        chip.setCheckedIconVisible(false)
        chip.setChipIconVisible(false)
        chip.setChipStrokeWidth(resources.displayMetrics.density)
        chip.setChipBackgroundColor(ContextCompat.getColorStateList(this, R.color.folder_chip_bg))
        chip.setChipStrokeColor(ContextCompat.getColorStateList(this, R.color.folder_chip_stroke))
        chip.setTextColor(ContextCompat.getColorStateList(this, R.color.folder_chip_text))
        chip.textSize = 13f
        chip.setEnsureMinTouchTargetSize(false)
        chip.minimumHeight = dp(36)
    }

    private fun refreshChips() {
        chipGroup.removeAllViews()
        if (folders.size > 1) {
            val chip = Chip(this)
            styleFolderChip(chip)
            chip.id = View.generateViewId()
            chip.text = "전체 (${videos.size})"
            chip.isChecked = selectedFolderId == VideoQuery.ALL_FOLDERS
            chip.setOnClickListener { selectFolder(VideoQuery.ALL_FOLDERS) }
            chipGroup.addView(chip)
        }
        for (folder in folders) {
            val count = videos.count { it.folderId == folder.id }
            val chip = Chip(this)
            styleFolderChip(chip)
            chip.id = View.generateViewId()
            chip.text = "${folder.name} ($count)"
            chip.isChecked = folder.id == selectedFolderId
            chip.setOnClickListener { selectFolder(folder.id) }
            chipGroup.addView(chip)
        }
    }

    private fun selectFolder(folderId: String) {
        selectedFolderId = folderId
        saveUiPrefs()
        if (selectionMode) exitSelectionMode()
        refreshAll()
    }

    private fun refreshVideos() {
        // v1.51: 숨긴 영상은 목록·검색·이어보기 카드·TV 목록 어디에도 뜨지 않습니다.
        val visible = HiddenVideoRules.filterVisible(videos, hiddenIds)
        visibleVideos = visible
        val hiddenCount = HiddenVideoRules.hiddenCount(videos, hiddenIds)
        val privateCount = visible.count { it.isPrivate }
        val watchedCount = visible.count { it.watched }
        val resumeCount = visible.count { it.hasResumePoint }
        statsText.text = buildString {
            append("여행 ${folders.size}개 · 동영상 ${visible.size}개")
            if (privateCount > 0) append(" · 🔒 비공개 ${privateCount}개")
            if (watchedCount > 0) append(" · ✓ 시청 ${watchedCount}개")
            if (resumeCount > 0) append(" · ▶ 이어보기 ${resumeCount}개")
            if (hiddenCount > 0) append(" · 🙈 숨김 ${hiddenCount}개")
        }

        val folderFilterId = currentFolder()?.id
        displayedVideos = VideoQuery.filterAndSort(
            videos = visible,
            folders = folders,
            sortMode = sortMode,
            searchQuery = searchQuery,
            privateOnly = privateOnly,
            unwatchedOnly = unwatchedOnly,
            folderId = folderFilterId,
            resumeOnly = resumeOnly
        )

        // 현재 목록에 없는 선택은 정리
        if (selectedIds.isNotEmpty()) {
            val visibleIds = displayedVideos.mapTo(HashSet()) { it.id }
            selectedIds.retainAll(visibleIds)
        }

        adapter.submit(
            list = displayedVideos,
            selectionMode = selectionMode,
            selectedIds = selectedIds,
            showFolderName = selectedFolderId == VideoQuery.ALL_FOLDERS,
            viewMode = viewMode,
            deletedIds = deletedIds
        )

        val isEmpty = displayedVideos.isEmpty()
        emptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
        recycler.visibility = if (isEmpty) View.GONE else View.VISIBLE
        if (isEmpty) updateEmptyState(visible)
        refreshSelectionCount()
        updateResumeCard()
        updateTvStatusUi()
        maybePrefetchTopVideos()
    }

    // ---------------------------------------------------------------- v1.42 이어보기 카드 · TV 상태

    /** 가장 최근에 보던 영상을 목록 위 이어보기 카드로 보여 줍니다(선택 모드·후보 없음이면 숨김). */
    private fun updateResumeCard() {
        val candidate = if (selectionMode) null else ResumeRules.mostRecentResume(visibleVideos, currentFolder()?.id)
        if (candidate == null) {
            resumeCard.visibility = View.GONE
            return
        }
        val folderName = folders.firstOrNull { it.id == candidate.folderId }?.name
        resumeCard.visibility = View.VISIBLE
        resumeTitleText.text = ResumeRules.cardHeadline(candidate)
        resumeMetaText.text = ResumeRules.cardDetail(
            candidate,
            if (selectedFolderId == VideoQuery.ALL_FOLDERS) folderName else null
        )
        resumeCard.setOnClickListener { openVideo(candidate) }
    }

    private fun currentTvStatus(): TvStatusSnapshot {
        val running = TvHotspotProxyServer.isRunning()
        val cfg = PhoneNetworkProvider.currentConfig()
        val urls = if (running) TvHotspotProxyServer.detectLanUrls() else emptyList()
        return TvStatusSnapshot(
            running = running,
            port = TvHotspotProxyServer.currentPort(),
            lanUrls = urls,
            dlnaRunning = TvDlnaServer.isRunning(),
            dlnaError = TvDlnaServer.lastError,
            activeClients = TvHotspotProxyServer.activeCount(),
            servedMb = TvHotspotProxyServer.servedMegabytes(),
            currentTitle = TvHotspotProxyServer.currentVideoTitle(),
            lastError = TvHotspotProxyServer.lastErrorMessage(),
            shareMode = cfg.shareMyInternetHotspot,
            preferProgressive = cfg.preferProgressiveForTv
        )
    }

    /** 헤더의 TV 버튼 배지와 실시간 상태 줄을 갱신합니다(중계 중일 때만 상태 줄 표시). */
    private fun updateTvStatusUi() {
        val s = currentTvStatus()
        btnTvHotspot.text = TvStatusRules.badgeLabel(s.running, s.shareMode)
        if (s.running) {
            btnTvHotspot.setBackgroundColor(ContextCompat.getColor(this, R.color.tv_on_bg))
            btnTvHotspot.setTextColor(ContextCompat.getColor(this, R.color.tv_on_text))
            btnTvHotspot.cornerRadius = dp(12)
            tvStatusBox.visibility = View.VISIBLE
            tvStatusText.text = TvStatusRules.headerLine(s)
        } else {
            btnTvHotspot.setBackgroundColor(Color.TRANSPARENT)
            btnTvHotspot.setTextColor(ContextCompat.getColor(this, R.color.tv_off_text))
            tvStatusBox.visibility = View.GONE
        }
    }

    /**
     * v1.21: 백그라운드 프리페치 기본 OFF — 서버 보호를 위해 목록 진입 시 `POST /private-prefetch` 를
     * 전혀 호출하지 않습니다(기본 `FastStartupRules.BACKGROUND_PREFETCH_ENABLED = false` → 서버 부하 0).
     * v1.20: 목록에 영상이 보이면 서버 설정이 켜져 있을 때만 최근/상위 최대 3개 영상 ID 로
     * `POST /private-prefetch` 를 백그라운드에서 조용히 1회 호출해 서버 캐시를 미리 데웁니다.
     * 구버전 서버(404)·오프라인·타임아웃·오류는 모두 완전 무시하며 토스트·진단에 남기지 않습니다.
     */
    private fun maybePrefetchTopVideos() {
        if (FastStartupRules.isPhonePrefetchAllowed() && !listPhonePrefetchDone) {
            val topIds = FastStartupRules.topVideoIds(
                displayedVideos.map { it.videoId },
                1
            )
            if (topIds.isNotEmpty() && YouTubeUtils.isLoggedIn() && !ServerResolverRules.isActive(ServerResolverStore(this).load())) {
                val cm = try { CookieManager.getInstance() } catch (_: Exception) { null }
                val raw = linkedMapOf<String, String?>()
                if (cm != null) {
                    for (u in listOf("https://www.youtube.com", "https://m.youtube.com", "https://youtube.com")) {
                        raw[u] = try { cm.getCookie(u) } catch (_: Exception) { null }
                    }
                }
                val cookie = NetscapeCookieFormatter.merge(raw)
                    .filter { it.domain == NetscapeCookieFormatter.DOMAIN_YOUTUBE && it.value.isNotEmpty() }
                    .joinToString("; ") { "${it.name}=${it.value}" }
                if (cookie.isNotBlank()) {
                    listPhonePrefetchDone = true
                    val maxHeight = ServerResolverRules.DEFAULT_MAX_HEIGHT
                    Thread({
                        for (id in topIds) {
                            try {
                                if (StreamPrefetchCache.containsFresh(id, maxHeight, System.currentTimeMillis())) continue
                                val outcome = PhoneInnerTubeResolver.resolve(id, cookie, decipher = EjsWebViewCipherDecipher)
                                if (outcome is PhoneInnerTubeOutcome.Success) {
                                    StreamPrefetchCache.put(id, maxHeight, outcome.toServerSuccess(), System.currentTimeMillis())
                                }
                            } catch (_: Exception) {
                                // 조용히 무시: 프리페치 실패는 목록·재생 흐름에 영향을 주지 않습니다.
                            }
                        }
                    }, "list-phone-prefetch").start()
                }
            }
        }
        return // AMD Micro 서버 과부하 방지: 백그라운드 서버 프리페치 비활성화
        if (listServerPrefetchDone) return
        val cfg = ServerResolverStore(this).load()
        if (!ServerResolverRules.isActive(cfg)) return
        val ids = FastStartupRules.topVideoIds(
            displayedVideos.map { it.videoId },
            FastStartupRules.PREFETCH_MAX_VIDEOS
        )
        if (ids.isEmpty()) return
        listServerPrefetchDone = true
        Thread({
            try {
                PrivateResolveClient.prefetch(cfg, ids)
            } catch (_: Exception) {
                // 조용히 무시: 프리페치 실패는 목록·재생 흐름에 영향을 주지 않습니다.
            }
        }, "list-prefetch").start()
    }

    private fun updateEmptyState(visible: List<TravelVideo> = visibleVideos) {
        val folder = currentFolder()
        val hasAnyInScope = visible.any { folder == null || it.folderId == folder.id }
        val filtering = searchQuery.isNotBlank() || privateOnly || unwatchedOnly || resumeOnly
        when {
            folders.isEmpty() -> {
                emptyTitle.text = "여행 폴더를 먼저 만들어 보세요"
                emptySubtitle.text = "여행지를 하나 추가하면\n영상을 모아 정리할 수 있어요."
                btnEmptyAdd.text = "여행 폴더 추가"
                btnEmptyAdd.setOnClickListener { showFolderDialog(null) }
                btnEmptyCollect.visibility = View.GONE
            }
            filtering && hasAnyInScope -> {
                emptyTitle.text = "조건에 맞는 영상이 없어요"
                emptySubtitle.text = "검색어나 필터를 바꿔 보세요."
                btnEmptyAdd.text = "필터 초기화"
                btnEmptyAdd.setOnClickListener { clearFilters() }
                btnEmptyCollect.visibility = View.GONE
            }
            else -> {
                emptyTitle.text = "아직 이 여행의 영상이 없어요"
                emptySubtitle.text = "아래 + 버튼으로 링크를 추가하거나\n유튜브에서 공유해 바로 담아 보세요."
                btnEmptyAdd.text = "영상 추가"
                btnEmptyAdd.setOnClickListener { showVideoDialog(null, clipboardYouTubeUrl()) }
                btnEmptyCollect.visibility = View.VISIBLE
                btnEmptyCollect.setOnClickListener {
                    openCollectMyVideos(YouTubeWebActivity.MY_VIDEOS_URL, "내 동영상 목록", askOnLogin = false)
                }
            }
        }
    }

    private fun clearFilters() {
        if (searchEdit.text?.isNotEmpty() == true) searchEdit.setText("")
        searchQuery = ""
        privateOnly = false
        unwatchedOnly = false
        resumeOnly = false
        chipPrivateOnly.isChecked = false
        chipUnwatchedOnly.isChecked = false
        chipResumeOnly.isChecked = false
        saveUiPrefs()
        refreshVideos()
    }

    private fun updateSortLabel() {
        sortButton.text = when (sortMode) {
            SortMode.DATE_DESC -> "최신순"
            SortMode.DATE_ASC -> "오래된순"
            SortMode.TITLE_ASC -> "제목순"
            SortMode.RECORDED_DESC -> "촬영일↓"
            SortMode.RECORDED_ASC -> "촬영일↑"
            SortMode.RECENT_WATCHED -> "시청순"
        }
    }

    private fun showSortMenu() {
        val popup = PopupMenu(this, sortButton)
        val labels = listOf(
            SortMode.DATE_DESC to "최근 추가순",
            SortMode.DATE_ASC to "오래된 추가순",
            SortMode.TITLE_ASC to "제목 가나다순",
            SortMode.RECORDED_DESC to "촬영일 최신순",
            SortMode.RECORDED_ASC to "촬영일 오래된순",
            SortMode.RECENT_WATCHED to "최근 시청순"
        )
        labels.forEachIndexed { index, pair ->
            val item = popup.menu.add(0, index, index, pair.second)
            item.isCheckable = true
            item.isChecked = pair.first == sortMode
        }
        popup.setOnMenuItemClickListener { item ->
            val mode = labels[item.itemId].first
            sortMode = mode
            saveUiPrefs()
            updateSortLabel()
            refreshVideos()
            true
        }
        popup.show()
    }

    // ---------------------------------------------------------------- 선택 모드

    private fun enterSelectionMode(initial: TravelVideo?) {
        if (displayedVideos.isEmpty()) {
            toast("선택할 동영상이 없습니다")
            return
        }
        selectionMode = true
        selectedIds.clear()
        if (initial != null) selectedIds.add(initial.id)
        applySelectionModeUi()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        applySelectionModeUi()
    }

    private fun applySelectionModeUi() {
        selectionBar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        fabAddVideo.visibility = if (selectionMode) View.GONE else View.VISIBLE
        btnSelectMode.text = if (selectionMode) "완료" else "선택"
        adapter.submit(
            list = displayedVideos,
            selectionMode = selectionMode,
            selectedIds = selectedIds,
            showFolderName = selectedFolderId == VideoQuery.ALL_FOLDERS,
            viewMode = viewMode
        )
        refreshSelectionCount()
        updateResumeCard()
    }

    private fun toggleSelection(video: TravelVideo) {
        if (selectedIds.contains(video.id)) selectedIds.remove(video.id) else selectedIds.add(video.id)
        adapter.notifyDataSetChanged()
        refreshSelectionCount()
    }

    private fun refreshSelectionCount() {
        selectionCountText.text = "${selectedIds.size}개 선택"
        val allSelected = displayedVideos.isNotEmpty() && displayedVideos.all { selectedIds.contains(it.id) }
        btnSelectAll.text = if (allSelected) "전체 해제" else "전체 선택"
        btnBulkMove.isEnabled = selectedIds.isNotEmpty()
        btnBulkDelete.isEnabled = selectedIds.isNotEmpty()
        btnBulkMore.isEnabled = selectedIds.isNotEmpty()
    }

    private fun promptBulkMove() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) {
            toast("이동할 동영상을 선택해 주세요")
            return
        }
        if (folders.size <= 1) {
            toast("이동할 다른 여행 폴더가 없습니다")
            return
        }
        val selectedFolderIds = videos.filter { it.id in ids }.mapTo(HashSet()) { it.folderId }
        val targets = folders.filter { target ->
            videos.any { it.id in ids && it.folderId != target.id } && selectedFolderIds.isNotEmpty()
        }
        if (targets.isEmpty()) {
            toast("이동할 다른 여행 폴더가 없습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("${ids.size}개 이동할 여행")
            .setItems(targets.map { it.name }.toTypedArray()) { _, which ->
                val target = targets[which]
                exitSelectionMode()
                moveVideosWithUndo(ids, target.id)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun promptBulkDelete() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) {
            toast("삭제할 동영상을 선택해 주세요")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("동영상 ${ids.size}개 삭제")
            .setMessage("선택한 동영상 목록을 삭제할까요? 유튜브 원본은 지워지지 않습니다.")
            .setPositiveButton("삭제") { _, _ ->
                exitSelectionMode()
                deleteVideosWithUndo(ids)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ---------------------------------------------------------------- v1.52 선택 모드 일괄 동작

    /** 선택한 영상들에 시청 완료/미시청 되돌리기·링크 복사·공유·숨기기를 한 번에 적용합니다. */
    private fun promptBulkMore() {
        val ids = selectedIds.toSet()
        if (ids.isEmpty()) {
            toast("동작할 동영상을 선택해 주세요")
            return
        }
        val options = arrayOf(
            "✓ 시청 완료로 표시",
            "○ 미시청으로 되돌리기",
            "🔗 링크 모두 복사",
            "📤 공유",
            "🙈 앱에서 숨기기"
        )
        AlertDialog.Builder(this)
            .setTitle("선택한 ${ids.size}개 동영상")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> bulkSetWatched(ids, true)
                    1 -> bulkSetWatched(ids, false)
                    2 -> bulkCopyLinks(ids)
                    3 -> {
                        val body = BulkActionRules.shareText(videos, ids)
                        if (body.isBlank()) {
                            toast("공유할 동영상이 없습니다")
                        } else {
                            exitSelectionMode()
                            shareText(body)
                        }
                    }
                    4 -> promptBulkHide(ids)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun bulkSetWatched(ids: Set<String>, watched: Boolean) {
        val result = BulkActionRules.setWatched(videos, ids, watched, System.currentTimeMillis())
        if (result.changed.isEmpty()) {
            toast(if (watched) "이미 시청 완료된 영상입니다" else "이미 미시청인 영상입니다")
            return
        }
        for ((_, old) in result.changed) PlaybackStore.clear(this, old.videoId)
        videos = result.videos.toMutableList()
        exitSelectionMode()
        save()
        refreshAll()
        val message = if (watched) {
            "${result.changed.size}개를 시청 완료로 표시했습니다"
        } else {
            "${result.changed.size}개를 미시청으로 되돌렸습니다"
        }
        Snackbar.make(rootLayout, message, Snackbar.LENGTH_LONG)
            .setAction("되돌리기") {
                val restore = result.changed.associate { (_, old) -> old.id to old }
                for (i in videos.indices) {
                    val old = restore[videos[i].id] ?: continue
                    videos[i] = old
                }
                save()
                refreshAll()
            }
            .show()
    }

    private fun bulkCopyLinks(ids: Set<String>) {
        val text = BulkActionRules.linksOnly(videos, ids)
        if (text.isBlank()) {
            toast("복사할 링크가 없습니다")
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("유튜브 링크", text))
        toast("링크 ${text.lines().size}개를 복사했습니다")
    }

    private fun promptBulkHide(ids: Set<String>) {
        val hideable = BulkActionRules.hideableIds(videos, ids)
        if (hideable.isEmpty()) {
            toast("숨길 수 있는 영상 ID가 없습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("앱에서 숨기기")
            .setMessage("선택한 영상 ${hideable.size}개를 앱 목록에서 숨길까요?\n백업·캐시 관리에서 다시 보이게 할 수 있습니다.")
            .setPositiveButton("숨기기") { _, _ ->
                val added = deletedStore.hideAll(hideable)
                loadDeletedMarks()
                exitSelectionMode()
                refreshAll()
                Snackbar.make(rootLayout, "영상 ${added}개를 앱에서 숨겼습니다", Snackbar.LENGTH_LONG)
                    .setAction("되돌리기") {
                        deletedStore.unhide(hideable)
                        loadDeletedMarks()
                        refreshAll()
                    }
                    .show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun moveVideosWithUndo(ids: Set<String>, targetFolderId: String) {
        val target = folders.firstOrNull { it.id == targetFolderId } ?: return
        val before = videos.filter { it.id in ids }.map { it.id to it.folderId }
        var moved = 0
        for (i in videos.indices) {
            if (videos[i].id in ids && videos[i].folderId != targetFolderId) {
                videos[i] = videos[i].copy(folderId = targetFolderId)
                moved++
            }
        }
        if (moved == 0) {
            toast("이동할 영상이 없습니다")
            return
        }
        save()
        refreshAll()
        Snackbar.make(rootLayout, "${moved}개를 '${target.name}'(으)로 이동했습니다", Snackbar.LENGTH_LONG)
            .setAction("되돌리기") {
                val oldFolders = before.toMap()
                for (i in videos.indices) {
                    val old = oldFolders[videos[i].id]
                    if (old != null) videos[i] = videos[i].copy(folderId = old)
                }
                save()
                refreshAll()
            }
            .show()
    }

    private fun deleteVideosWithUndo(ids: Set<String>) {
        val removed = mutableListOf<Pair<Int, TravelVideo>>()
        for (i in videos.indices.reversed()) {
            if (videos[i].id in ids) removed.add(0, i to videos[i])
        }
        if (removed.isEmpty()) {
            refreshVideos()
            return
        }
        videos.removeAll { it.id in ids }
        save()
        refreshAll()
        Snackbar.make(rootLayout, "동영상 ${removed.size}개를 삭제했습니다", Snackbar.LENGTH_LONG)
            .setAction("되돌리기") {
                for ((index, video) in removed) {
                    videos.add(index.coerceIn(0, videos.size), video)
                }
                save()
                refreshAll()
            }
            .show()
    }

    // ---------------------------------------------------------------- 스와이프

    private fun setupSwipeActions() {
        val callback = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun getSwipeDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                if (selectionMode) return 0
                val pos = viewHolder.bindingAdapterPosition
                if (pos < 0 || pos >= displayedVideos.size) return 0
                return ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val pos = viewHolder.bindingAdapterPosition
                val video = displayedVideos.getOrNull(pos)
                viewHolder.itemView.translationX = 0f
                if (video == null) {
                    refreshVideos()
                    return
                }
                if (direction == ItemTouchHelper.LEFT) {
                    deleteVideosWithUndo(setOf(video.id))
                } else {
                    toggleWatched(video)
                    adapter.notifyItemChanged(pos)
                }
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                if (dX != 0f) drawSwipeBackground(c, viewHolder, dX)
                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(recycler)
    }

    private fun drawSwipeBackground(canvas: Canvas, viewHolder: RecyclerView.ViewHolder, dX: Float) {
        val itemView = viewHolder.itemView
        val left = itemView.left.toFloat()
        val top = itemView.top.toFloat()
        val right = itemView.right.toFloat()
        val bottom = itemView.bottom.toFloat()
        if (right <= left || bottom <= top) return

        val radius = when (viewHolder.itemViewType) {
            ViewMode.SMALL.ordinal -> dp(16)
            ViewMode.LIST.ordinal -> dp(10)
            else -> dp(20)
        }.toFloat()
        val rect = RectF(left, top, right, bottom)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val fraction = (abs(dX) / (itemView.width.coerceAtLeast(1) * 0.35f)).coerceIn(0f, 1f)
        val alpha = (fraction * 255).toInt().coerceIn(0, 255)

        val video = displayedVideos.getOrNull(viewHolder.bindingAdapterPosition)
        val isRight = dX > 0
        val iconRes: Int
        val label: String
        if (isRight) {
            bgPaint.color = ContextCompat.getColor(this, R.color.swipe_watched)
            iconRes = R.drawable.ic_check_circle
            label = if (video?.watched == true) "미시청으로" else "시청 완료"
        } else {
            bgPaint.color = ContextCompat.getColor(this, R.color.swipe_delete)
            iconRes = R.drawable.ic_delete
            label = "삭제"
        }
        canvas.drawRoundRect(rect, radius, radius, bgPaint)

        val icon = ContextCompat.getDrawable(this, iconRes)?.mutate()
        val iconSize = dp(26)
        val margin = dp(20)
        val iconLeft = if (isRight) itemView.left + margin else itemView.right - margin - iconSize
        val iconTop = itemView.top + (itemView.height - iconSize) / 2
        if (icon != null) {
            icon.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
            icon.setTint(Color.WHITE)
            icon.alpha = alpha
            icon.draw(canvas)
        }

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(13).toFloat()
            typeface = Typeface.DEFAULT_BOLD
            this.alpha = alpha
            textAlign = if (isRight) Paint.Align.LEFT else Paint.Align.RIGHT
        }
        val textX = if (isRight) {
            iconLeft + iconSize + dp(10)
        } else {
            itemView.right - margin - iconSize - dp(10)
        }
        val fm = textPaint.fontMetrics
        val textY = itemView.top + itemView.height / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, textX.toFloat(), textY, textPaint)
    }

    // ---------------------------------------------------------------- 폴더

    private fun showFolderDialog(existing: TripFolder?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_folder, null)
        val nameEdit = view.findViewById<TextInputEditText>(R.id.editFolderName)
        val dateEdit = view.findViewById<TextInputEditText>(R.id.editFolderDate)
        val locationEdit = view.findViewById<TextInputEditText>(R.id.editFolderLocation)
        if (existing != null) {
            nameEdit.setText(existing.name)
            dateEdit.setText(existing.dateText)
            locationEdit.setText(existing.location)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "여행 폴더 추가" else "여행 폴더 수정")
            .setView(view)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소") { _, _ ->
                if (existing == null) pendingShared = null
            }
            .create()
        dialog.setOnCancelListener {
            if (existing == null) pendingShared = null
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameEdit.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) {
                    toast("폴더 이름을 입력해 주세요")
                    return@setOnClickListener
                }
                val duplicateName = folders.firstOrNull {
                    it.id != existing?.id && it.name.equals(name, ignoreCase = true)
                }
                if (duplicateName != null) {
                    toast("같은 이름의 폴더가 이미 있습니다")
                    return@setOnClickListener
                }
                val dateText = dateEdit.text?.toString()?.trim().orEmpty()
                val location = locationEdit.text?.toString()?.trim().orEmpty()
                var createdFolder: TripFolder? = null
                if (existing == null) {
                    val folder = TripFolder(name = name, dateText = dateText, location = location)
                    folders.add(folder)
                    selectedFolderId = folder.id
                    createdFolder = folder
                } else {
                    val index = folders.indexOfFirst { it.id == existing.id }
                    if (index >= 0) {
                        folders[index] = existing.copy(name = name, dateText = dateText, location = location)
                    }
                }
                ensureSelectionValid()
                saveUiPrefs()
                save()
                refreshAll()
                dialog.dismiss()
                val pending = pendingShared
                pendingShared = null
                if (createdFolder != null && pending != null) {
                    addSharedVideoToFolder(pending, createdFolder)
                }
            }
        }
        dialog.show()
    }

    private fun deleteCurrentFolder() {
        val folder = currentFolder() ?: run {
            toast("삭제할 폴더가 없습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("폴더 삭제")
            .setMessage("'${folder.name}' 폴더와 안의 동영상 목록을 삭제할까요? 유튜브 원본은 지워지지 않습니다.")
            .setPositiveButton("삭제") { _, _ ->
                val folderIndex = folders.indexOfFirst { it.id == folder.id }
                val removedVideos = videos.mapIndexedNotNull { i, v ->
                    if (v.folderId == folder.id) i to v else null
                }
                folders.removeAll { it.id == folder.id }
                videos.removeAll { it.folderId == folder.id }
                if (selectionMode) exitSelectionMode()
                ensureSelectionValid()
                saveUiPrefs()
                save()
                refreshAll()
                Snackbar.make(rootLayout, "'${folder.name}' 폴더를 삭제했습니다", Snackbar.LENGTH_LONG)
                    .setAction("되돌리기") {
                        if (folders.none { it.id == folder.id }) {
                            folders.add(folderIndex.coerceIn(0, folders.size), folder)
                        }
                        val existingIds = videos.mapTo(HashSet()) { it.id }
                        for ((index, video) in removedVideos) {
                            if (existingIds.add(video.id)) {
                                videos.add(index.coerceIn(0, videos.size), video)
                            }
                        }
                        selectedFolderId = folder.id
                        ensureSelectionValid()
                        saveUiPrefs()
                        save()
                        refreshAll()
                    }
                    .show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun shareCurrentFolder() {
        val folder = currentFolder() ?: run {
            toast("공유할 여행 폴더를 선택해 주세요")
            return
        }
        val list = videos.filter { it.folderId == folder.id }.sortedBy { it.createdAt }
        if (list.isEmpty()) {
            toast("공유할 동영상이 없습니다")
            return
        }
        val text = buildString {
            append(folder.name)
            if (folder.dateText.isNotBlank()) append(" (${folder.dateText})")
            append("\n")
            list.forEachIndexed { index, video ->
                append("\n${index + 1}. ${video.title}\n")
                append(YouTubeUtils.watchUrl(video.videoId, video.url))
            }
        }
        shareText(text)
    }

    // ---------------------------------------------------------------- 동영상 다이얼로그

    private fun buildFolderChips(group: ChipGroup, selectedId: String?, onSelect: (String) -> Unit) {
        group.removeAllViews()
        var initial = selectedId
        if (initial == null || folders.none { it.id == initial }) initial = folders.firstOrNull()?.id
        for (folder in folders) {
            val chip = Chip(this)
            styleFolderChip(chip)
            chip.id = View.generateViewId()
            chip.tag = folder.id
            chip.text = folder.name
            group.addView(chip)
            chip.isChecked = folder.id == initial
            chip.setOnClickListener { onSelect(folder.id) }
        }
        initial?.let(onSelect)
    }

    private fun showVideoDialog(existing: TravelVideo?, prefillUrl: String) {
        if (folders.isEmpty()) {
            toast("먼저 여행 폴더를 만들어 주세요")
            showFolderDialog(null)
            return
        }
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_video, null)
        val urlEdit = view.findViewById<TextInputEditText>(R.id.editVideoUrl)
        val titleEdit = view.findViewById<TextInputEditText>(R.id.editVideoTitle)
        val memoEdit = view.findViewById<TextInputEditText>(R.id.editVideoMemo)
        val dateEdit = view.findViewById<TextInputEditText>(R.id.editVideoDate)
        val privateCheck = view.findViewById<MaterialCheckBox>(R.id.checkPrivate)
        val folderGroup = view.findViewById<ChipGroup>(R.id.chipGroupVideoFolder)
        val pasteButton = view.findViewById<MaterialButton>(R.id.btnPasteClipboard)

        urlEdit.setText(existing?.url ?: prefillUrl)
        titleEdit.setText(existing?.title ?: "")
        memoEdit.setText(existing?.memo ?: "")
        dateEdit.setText(existing?.recordedDate ?: "")
        privateCheck.isChecked = existing?.isPrivate ?: false

        var selectedFolder = existing?.folderId
            ?: currentFolder()?.id
            ?: folders.first().id
        buildFolderChips(folderGroup, selectedFolder) { id -> selectedFolder = id }

        pasteButton.setOnClickListener {
            val url = clipboardYouTubeUrl()
            if (url.isNotBlank()) urlEdit.setText(url) else toast("클립보드에 유튜브 링크가 없습니다")
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "동영상 추가" else "동영상 수정")
            .setView(view)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawInput = urlEdit.text?.toString().orEmpty()
                if (rawInput.isBlank()) {
                    toast("유튜브 링크를 입력해 주세요")
                    return@setOnClickListener
                }
                val parsed = YouTubeParser.parse(rawInput)
                if (parsed.videoId.isBlank()) {
                    val msg = if (parsed.playlistId.isNotBlank()) {
                        "재생목록 링크입니다. 재생목록 속 영상 링크를 붙여넣어 주세요."
                    } else {
                        "유튜브 영상 링크를 찾을 수 없습니다. youtu.be · watch · shorts · live 링크를 넣어 주세요."
                    }
                    toast(msg)
                    return@setOnClickListener
                }
                val duplicate = VideoRules.findDuplicate(videos, parsed.videoId, existing?.id)
                if (duplicate != null) {
                    val folderName = folders.firstOrNull { it.id == duplicate.folderId }?.name ?: "다른 여행"
                    dialog.dismiss()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("이미 등록된 영상")
                        .setMessage("'$folderName'에 이미 등록된 영상입니다.\n같은 영상은 한 번만 추가할 수 있습니다.")
                        .setPositiveButton("그 여행 보기") { _, _ -> revealVideo(duplicate) }
                        .setNegativeButton("닫기", null)
                        .show()
                    return@setOnClickListener
                }

                val checkedChipId = folderGroup.checkedChipId
                val chipFolderId = if (checkedChipId != View.NO_ID) {
                    folderGroup.findViewById<Chip>(checkedChipId)?.tag as? String
                } else null
                val chosenFolderId = chipFolderId ?: selectedFolder
                val folderId = folders.firstOrNull { it.id == chosenFolderId }?.id ?: folders.first().id

                val typedTitle = titleEdit.text?.toString()?.trim().orEmpty()
                val fallbackTitle = "여행 동영상 ${parsed.videoId}"
                val newTitle = typedTitle.ifBlank { fallbackTitle }
                val memo = memoEdit.text?.toString()?.trim().orEmpty()
                val date = dateEdit.text?.toString()?.trim().orEmpty()
                val isPrivate = privateCheck.isChecked

                var savedId: String? = null
                if (existing == null) {
                    val video = TravelVideo(
                        folderId = folderId,
                        url = parsed.url,
                        videoId = parsed.videoId,
                        title = newTitle,
                        memo = memo,
                        recordedDate = date,
                        isPrivate = isPrivate
                    )
                    videos.add(video)
                    savedId = video.id
                } else {
                    val index = videos.indexOfFirst { it.id == existing.id }
                    if (index >= 0) {
                        val sameVideo = existing.videoId == parsed.videoId
                        videos[index] = existing.copy(
                            folderId = folderId,
                            url = parsed.url,
                            videoId = parsed.videoId,
                            title = newTitle,
                            memo = memo,
                            recordedDate = date,
                            isPrivate = isPrivate,
                            watched = if (sameVideo) existing.watched else false,
                            lastPositionMs = if (sameVideo) existing.lastPositionMs else 0L,
                            durationMs = if (sameVideo) existing.durationMs else 0L,
                            lastWatchedAt = if (sameVideo) existing.lastWatchedAt else 0L,
                            thumbnailUrl = if (sameVideo) existing.thumbnailUrl else ""
                        )
                        if (!sameVideo) PlaybackStore.clear(this@MainActivity, existing.videoId)
                        savedId = existing.id
                    }
                }
                if (savedId == null) return@setOnClickListener
                save()
                refreshAll()
                dialog.dismiss()

                if (typedTitle.isBlank() && !isPrivate) {
                    val targetId = savedId
                    YouTubeUtils.fetchTitle(parsed.videoId) { fetched ->
                        if (isFinishing || isDestroyed) return@fetchTitle
                        if (!fetched.isNullOrBlank()) {
                            val index = videos.indexOfFirst { it.id == targetId }
                            if (index >= 0 && videos[index].title == fallbackTitle) {
                                videos[index] = videos[index].copy(title = fetched)
                                save()
                                refreshVideos()
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun revealVideo(video: TravelVideo) {
        val folder = folders.firstOrNull { it.id == video.folderId }
        if (folder != null) {
            selectedFolderId = folder.id
            saveUiPrefs()
        }
        if (selectionMode) exitSelectionMode()
        refreshAll()
        val index = displayedVideos.indexOfFirst { it.id == video.id }
        if (index >= 0) recycler.scrollToPosition(index)
        toast("'${folder?.name ?: "여행"}' 폴더로 이동했습니다")
    }

    // ---------------------------------------------------------------- 동영상 메뉴/재생

    private fun showVideoMenu(video: TravelVideo) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options.add("▶ 앱에서 재생" to { openVideoInAppPlaylist(video) })
        options.add("🌐 웹에서 재생" to { openVideoInWebPlaylist(video) })
        options.add("유튜브 앱으로 열기" to { openVideoExternal(video) })
        options.add(
            (if (video.watched) "○ 시청 완료 해제" else "✓ 시청 완료 표시") to { toggleWatched(video) }
        )
        if (video.hasResumePoint) {
            options.add("↺ 이어보기 위치 지우기" to { clearResume(video) })
        }
        options.add("수정" to { showVideoDialog(video, "") })
        if (folders.size > 1) {
            options.add("다른 여행으로 이동" to { showMoveVideoDialog(video) })
        }
        options.add("링크 복사" to { copyLink(video) })
        options.add(
            "공유" to {
                shareText(video.title + "\n" + YouTubeUtils.watchUrl(video.videoId, video.url))
            }
        )
        options.add("여러 개 선택" to { enterSelectionMode(video) })
        if (YouTubeParser.isValidVideoId(video.videoId)) {
            options.add("🙈 앱에서 숨기기" to { hideVideoFromList(video) })
        }
        options.add("삭제" to { deleteVideosWithUndo(setOf(video.id)) })

        AlertDialog.Builder(this)
            .setTitle(video.title)
            .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                options[which].second()
            }
            .show()
    }

    private fun showMoveVideoDialog(video: TravelVideo) {
        val targets = folders.filter { it.id != video.folderId }
        if (targets.isEmpty()) {
            toast("이동할 다른 여행 폴더가 없습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("이동할 여행")
            .setItems(targets.map { it.name }.toTypedArray()) { _, index ->
                moveVideosWithUndo(setOf(video.id), targets[index].id)
            }
            .show()
    }

    private fun toggleWatched(video: TravelVideo) {
        val index = videos.indexOfFirst { it.id == video.id }
        if (index < 0) return
        val current = videos[index]
        val newWatched = !current.watched
        videos[index] = current.copy(
            watched = newWatched,
            lastPositionMs = 0L,
            durationMs = 0L,
            lastWatchedAt = System.currentTimeMillis()
        )
        PlaybackStore.clear(this, current.videoId)
        save()
        refreshVideos()
        toast(if (newWatched) "시청 완료로 표시했습니다" else "미시청으로 되돌렸습니다")
    }

    private fun clearResume(video: TravelVideo) {
        val index = videos.indexOfFirst { it.id == video.id }
        if (index < 0) return
        videos[index] = videos[index].copy(lastPositionMs = 0L, durationMs = 0L)
        PlaybackStore.clear(this, video.videoId)
        save()
        refreshVideos()
        toast("이어보기 위치를 지웠습니다")
    }

    private fun syncPlaybackProgress() {
        val snapshot = PlaybackStore.snapshot(this)
        if (snapshot.isEmpty()) return
        var changed = false
        for (i in videos.indices) {
            val v = videos[i]
            val p = snapshot[v.videoId] ?: continue
            if (p.updatedAt <= v.lastWatchedAt) continue
            val completed = p.durationMs > 0L && p.positionMs >= (p.durationMs * 0.9).toLong()
            val newWatched = v.watched || completed
            val newPos = if (newWatched) 0L else p.positionMs
            val newDur = if (completed) 0L else p.durationMs
            if (newWatched != v.watched || newPos != v.lastPositionMs ||
                newDur != v.durationMs || p.updatedAt != v.lastWatchedAt
            ) {
                videos[i] = v.copy(
                    watched = newWatched,
                    lastPositionMs = newPos,
                    durationMs = newDur,
                    lastWatchedAt = p.updatedAt
                )
                changed = true
            }
        }
        if (changed) {
            save()
            refreshAll()
        }
    }

    private fun openVideo(video: TravelVideo) {
        if (video.isPrivate && !YouTubeUtils.isLoggedIn()) {
            AlertDialog.Builder(this)
                .setTitle("🔒 비공개 영상")
                .setMessage("비공개 영상은 유튜브 로그인이 필요합니다.\n로그인 화면으로 이동할까요?")
                .setPositiveButton("로그인") { _, _ ->
                    openYouTubeWeb(YouTubeWebActivity.LOGIN_URL, "유튜브 로그인")
                }
                .setNeutralButton("그냥 열기") { _, _ -> openVideoInAppPlaylist(video) }
                .setNegativeButton("취소", null)
                .show()
            return
        }
        openVideoInAppPlaylist(video)
    }

    private fun openVideoInAppPlaylist(video: TravelVideo) {
        val url = YouTubeUtils.watchUrl(video.videoId, video.url)
        if (url.isBlank()) {
            toast("재생할 수 있는 주소가 없습니다")
            return
        }
        val list = displayedVideos.ifEmpty { listOf(video) }
        val ids = ArrayList<String>(list.size)
        val titles = ArrayList<String>(list.size)
        list.forEach {
            ids.add(it.videoId)
            titles.add(it.title)
        }
        val index = list.indexOfFirst { it.id == video.id }.coerceAtLeast(0)
        // v1.12: 앱 안에서는 ExoPlayer(VideoPlayerActivity)로 먼저 깨끗하게 재생하고,
        // 막히면 자동으로 깨끗한 웹 재생(YouTubeWebActivity)으로 전환합니다.
        startActivity(
            Intent(this, VideoPlayerActivity::class.java)
                .putExtra(YouTubeWebActivity.EXTRA_URL, url)
                .putExtra(YouTubeWebActivity.EXTRA_TITLE, video.title)
                .putExtra(YouTubeWebActivity.EXTRA_VIDEO_ID, video.videoId)
                .putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_IDS, ids)
                .putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_TITLES, titles)
                .putExtra(YouTubeWebActivity.EXTRA_PLAYLIST_INDEX, index)
        )
    }

    private fun openVideoInWebPlaylist(video: TravelVideo) {
        val url = YouTubeUtils.watchUrl(video.videoId, video.url)
        if (url.isBlank()) {
            toast("재생할 수 있는 주소가 없습니다")
            return
        }
        val list = displayedVideos.ifEmpty { listOf(video) }
        val ids = ArrayList<String>(list.size)
        val titles = ArrayList<String>(list.size)
        list.forEach {
            ids.add(it.videoId)
            titles.add(it.title)
        }
        val index = list.indexOfFirst { it.id == video.id }.coerceAtLeast(0)
        startActivity(
            Intent(this, YouTubeWebActivity::class.java)
                .putExtra(YouTubeWebActivity.EXTRA_URL, url)
                .putExtra(YouTubeWebActivity.EXTRA_TITLE, video.title)
                .putExtra(YouTubeWebActivity.EXTRA_VIDEO_ID, video.videoId)
                .putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_IDS, ids)
                .putStringArrayListExtra(YouTubeWebActivity.EXTRA_PLAYLIST_TITLES, titles)
                .putExtra(YouTubeWebActivity.EXTRA_PLAYLIST_INDEX, index)
        )
    }

    private fun openCollectMyVideos(url: String, title: String, askOnLogin: Boolean) {
        val existing = ArrayList<String>()
        videos.forEach { if (it.videoId.isNotBlank() && it.videoId !in existing) existing.add(it.videoId) }
        collectLauncher.launch(
            Intent(this, YouTubeWebActivity::class.java)
                .putExtra(YouTubeWebActivity.EXTRA_URL, url)
                .putExtra(YouTubeWebActivity.EXTRA_TITLE, title)
                .putExtra(YouTubeWebActivity.EXTRA_COLLECT, true)
                .putExtra(YouTubeWebActivity.EXTRA_ASK_ON_LOGIN, askOnLogin)
                .putStringArrayListExtra(YouTubeWebActivity.EXTRA_EXISTING_IDS, existing)
        )
    }

    private fun openYouTubeWeb(url: String, title: String) {
        startActivity(
            Intent(this, YouTubeWebActivity::class.java)
                .putExtra(YouTubeWebActivity.EXTRA_URL, url)
                .putExtra(YouTubeWebActivity.EXTRA_TITLE, title)
        )
    }

    private fun openVideoExternal(video: TravelVideo) {
        val url = YouTubeUtils.watchUrl(video.videoId, video.url)
        if (url.isBlank()) {
            toast("열 수 있는 주소가 없습니다")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.google.android.youtube")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                toast("열 수 있는 앱이 없습니다")
            }
        }
    }

    private fun copyLink(video: TravelVideo) {
        val url = YouTubeUtils.watchUrl(video.videoId, video.url)
        if (url.isBlank()) {
            toast("복사할 링크가 없습니다")
            return
        }
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("youtube", url))
            toast("링크를 복사했습니다")
        } catch (_: Exception) {
            toast("클립보드에 복사하지 못했습니다")
        }
    }

    private fun shareText(text: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, "공유"))
        } catch (_: Exception) {
            toast("공유할 앱이 없습니다")
        }
    }

    // ---------------------------------------------------------------- 클립보드/공유

    private fun clipboardYouTubeUrl(): String {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else ""
            val parsed = YouTubeParser.parse(text)
            if (parsed.videoId.isNotBlank()) parsed.url else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val type = intent.type.orEmpty()
        if (type.isNotBlank() && !type.startsWith("text/")) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        if (shared.isBlank()) return
        val parsed = YouTubeParser.parse(shared)
        if (parsed.videoId.isBlank()) {
            if (parsed.playlistId.isNotBlank()) {
                toast("재생목록 링크입니다. 영상 링크를 공유해 주세요")
            } else {
                toast("유튜브 영상 링크가 아닙니다")
            }
            return
        }
        val sharedTitle = shared.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.contains("http", ignoreCase = true) }
            .orEmpty()
        val pending = PendingShared(
            url = parsed.url,
            videoId = parsed.videoId,
            title = sharedTitle.ifBlank { "여행 동영상 ${parsed.videoId}" }
        )
        if (folders.isEmpty()) {
            pendingShared = pending
            toast("여행 폴더를 먼저 만들어 주세요. 폴더를 만들면 자동으로 추가됩니다")
            showFolderDialog(null)
            return
        }
        val folder = currentFolder() ?: folders.first()
        addSharedVideoToFolder(pending, folder)
    }

    private fun addSharedVideoToFolder(pending: PendingShared, folder: TripFolder) {
        val duplicate = VideoRules.findDuplicate(videos, pending.videoId)
        if (duplicate != null) {
            val folderName = folders.firstOrNull { it.id == duplicate.folderId }?.name ?: "여행"
            Snackbar.make(rootLayout, "이미 '$folderName'에 있는 영상입니다", Snackbar.LENGTH_LONG)
                .setAction("그 여행 보기") { revealVideo(duplicate) }
                .show()
            return
        }
        val video = TravelVideo(
            folderId = folder.id,
            url = pending.url,
            videoId = pending.videoId,
            title = pending.title
        )
        videos.add(video)
        selectedFolderId = folder.id
        saveUiPrefs()
        save()
        refreshAll()
        Snackbar.make(rootLayout, "'${folder.name}'에 추가했습니다", Snackbar.LENGTH_LONG)
            .setAction("되돌리기") {
                videos.removeAll { it.id == video.id }
                save()
                refreshAll()
            }
            .show()
        if (pending.title == "여행 동영상 ${pending.videoId}") {
            YouTubeUtils.fetchTitle(pending.videoId) { fetched ->
                if (isFinishing || isDestroyed) return@fetchTitle
                if (!fetched.isNullOrBlank()) {
                    val index = videos.indexOfFirst { it.id == video.id }
                    if (index >= 0 && videos[index].title == pending.title) {
                        videos[index] = videos[index].copy(title = fetched)
                        save()
                        refreshVideos()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 수집 결과 선택

    private fun showCollectedVideos(json: String) {
        data class Collected(
            val videoId: String,
            val title: String,
            val visibility: String,
            val isPrivate: Boolean,
            val thumbnailUrl: String,
            val existingFolderName: String?
        )

        val collected = mutableListOf<Collected>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val videoId = obj.optString("videoId").trim()
                if (!YouTubeParser.isValidVideoId(videoId)) continue
                if (collected.any { it.videoId == videoId }) continue
                val visibility = obj.optString("visibility").trim()
                val isPrivate = obj.optBoolean("isPrivate", visibility == "비공개")
                val duplicate = VideoRules.findDuplicate(videos, videoId)
                collected.add(
                    Collected(
                        videoId = videoId,
                        title = obj.optString("title").trim().ifBlank { "여행 동영상 $videoId" },
                        visibility = visibility,
                        isPrivate = isPrivate,
                        thumbnailUrl = obj.optString("thumbnailUrl").trim(),
                        existingFolderName = duplicate?.let { dup ->
                            folders.firstOrNull { it.id == dup.folderId }?.name ?: "여행"
                        }
                    )
                )
            }
        } catch (_: Exception) {
        }
        if (collected.isEmpty()) {
            toast("가져온 동영상이 없습니다")
            return
        }

        // 이미 등록된 영상도 thumbnailUrl·로컬 썸네일이 비어 있으면 자동으로 보강합니다.
        var existingThumbUpdated = 0
        val prefetchEntries = ArrayList<Pair<String, String?>>()
        for (item in collected) {
            val duplicate = VideoRules.findDuplicate(videos, item.videoId)
            if (duplicate != null && item.thumbnailUrl.isNotBlank() &&
                duplicate.thumbnailUrl != item.thumbnailUrl
            ) {
                val idx = videos.indexOfFirst { it.id == duplicate.id }
                if (idx >= 0) {
                    videos[idx] = videos[idx].copy(thumbnailUrl = item.thumbnailUrl)
                    existingThumbUpdated++
                }
            }
            if (item.thumbnailUrl.isNotBlank()) prefetchEntries.add(item.videoId to item.thumbnailUrl)
        }
        if (existingThumbUpdated > 0) {
            save()
            refreshVideos()
        }
        if (prefetchEntries.isNotEmpty()) {
            ThumbnailLoader.prefetch(this, prefetchEntries) {
                if (!isFinishing && !isDestroyed) refreshVideos()
            }
        }

        val newCount = collected.count { it.existingFolderName == null }
        val existingCount = collected.size - newCount
        if (newCount == 0) {
            val message = if (existingThumbUpdated > 0) {
                "가져온 동영상이 모두 이미 등록되어 있습니다.\n\n기존 영상 ${existingThumbUpdated}개의 썸네일을 새로 저장하고 있어요. 잠시 후 목록에 표시됩니다."
            } else {
                "가져온 동영상이 모두 이미 등록되어 있습니다."
            }
            AlertDialog.Builder(this)
                .setTitle("내 동영상 ${collected.size}개")
                .setMessage(message)
                .setPositiveButton("확인", null)
                .show()
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_collect, null)
        val hint = view.findViewById<TextView>(R.id.collectHint)
        val btnSelectAll = view.findViewById<MaterialButton>(R.id.btnCollectSelectAll)
        val btnClear = view.findViewById<MaterialButton>(R.id.btnCollectClear)
        val folderGroup = view.findViewById<ChipGroup>(R.id.chipGroupCollectFolder)
        val listView = view.findViewById<ListView>(R.id.collectListView)

        val targetFolderName = currentFolder()?.name ?: if (folders.isEmpty()) "내 유튜브 영상" else folders.first().name
        hint.text = "내 동영상 ${collected.size}개 · 새 영상 ${newCount}개 · 이미 등록 ${existingCount}개 제외\n" +
            "새 영상이 미리 선택돼 있습니다. 추가할 영상을 고르고 여행 폴더를 선택해 주세요."
        buildFolderChips(folderGroup, currentFolder()?.id ?: folders.firstOrNull()?.id) { }

        val checked = BooleanArray(collected.size) { collected[it].existingFolderName == null }

        val listAdapter = object : BaseAdapter() {
            override fun getCount(): Int = collected.size
            override fun getItem(position: Int): Any = collected[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row = convertView ?: LayoutInflater.from(this@MainActivity)
                    .inflate(R.layout.item_collect, parent, false)
                val item = collected[position]
                val check = row.findViewById<CheckBox>(R.id.collectCheck)
                val title = row.findViewById<TextView>(R.id.collectTitle)
                val meta = row.findViewById<TextView>(R.id.collectMeta)
                title.text = item.title
                val badges = mutableListOf<String>()
                if (item.existingFolderName != null) badges.add("이미 등록됨 · ${item.existingFolderName}")
                if (item.isPrivate) badges.add("🔒 비공개")
                if (item.visibility.isNotBlank() && !item.isPrivate) badges.add(item.visibility)
                meta.text = badges.joinToString(" · ")
                meta.visibility = if (badges.isEmpty()) View.GONE else View.VISIBLE
                val isExisting = item.existingFolderName != null
                check.isChecked = !isExisting && checked[position]
                check.isEnabled = !isExisting
                row.alpha = if (isExisting) 0.55f else 1f
                return row
            }
        }
        listView.adapter = listAdapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val item = collected[position]
            if (item.existingFolderName != null) {
                toast("이미 '${item.existingFolderName}'에 등록된 영상입니다")
            } else {
                checked[position] = !checked[position]
                listAdapter.notifyDataSetChanged()
            }
        }
        btnSelectAll.setOnClickListener {
            collected.forEachIndexed { index, item ->
                checked[index] = item.existingFolderName == null
            }
            listAdapter.notifyDataSetChanged()
        }
        btnClear.setOnClickListener {
            collected.indices.forEach { checked[it] = false }
            listAdapter.notifyDataSetChanged()
        }

        AlertDialog.Builder(this)
            .setTitle("내 동영상 ${collected.size}개 · 추가할 영상 선택")
            .setMessage("선택한 영상을 '$targetFolderName' 폴더에 추가합니다.")
            .setView(view)
            .setPositiveButton("선택한 영상 추가") { _, _ ->
                val folder = if (folders.isEmpty()) {
                    TripFolder(name = "내 유튜브 영상").also {
                        folders.add(it)
                        selectedFolderId = it.id
                    }
                } else {
                    val checkedChipId = folderGroup.checkedChipId
                    val chipFolderId = if (checkedChipId != View.NO_ID) {
                        folderGroup.findViewById<Chip>(checkedChipId)?.tag as? String
                    } else null
                    folders.firstOrNull { it.id == chipFolderId }
                        ?: currentFolder()
                        ?: folders.first()
                }
                var added = 0
                collected.forEachIndexed { index, item ->
                    if (!checked[index]) return@forEachIndexed
                    if (item.existingFolderName != null) return@forEachIndexed
                    if (VideoRules.findDuplicate(videos, item.videoId) != null) return@forEachIndexed
                    videos.add(
                        TravelVideo(
                            folderId = folder.id,
                            url = YouTubeParser.canonicalWatchUrl(item.videoId),
                            videoId = item.videoId,
                            title = item.title,
                            isPrivate = item.isPrivate,
                            thumbnailUrl = item.thumbnailUrl
                        )
                    )
                    added++
                }
                ensureSelectionValid()
                saveUiPrefs()
                save()
                refreshAll()
                toast(if (added > 0) "동영상 ${added}개를 추가했습니다" else "추가한 동영상이 없습니다")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ---------------------------------------------------------------- 서버(yt-dlp) 설정

    /**
     * 서버(yt-dlp) Stage 0 설정 대화상자.
     * 서버 주소·API 토큰은 오직 이 화면에서 입력해 폰 내부 SharedPreferences(server_prefs)에만
     * 저장하며, 백업 JSON·로그·진단·토스트에는 절대 넣지 않습니다.
     */
    private fun showServerSettingsDialog() {
        val store = ServerResolverStore(this)
        val current = store.load()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_server_settings, null)
        val switchEnabled = view.findViewById<MaterialSwitch>(R.id.switchServerEnabled)
        val urlLayout = view.findViewById<TextInputLayout>(R.id.serverUrlLayout)
        val tokenLayout = view.findViewById<TextInputLayout>(R.id.serverTokenLayout)
        val editUrl = view.findViewById<TextInputEditText>(R.id.editServerUrl)
        val editToken = view.findViewById<TextInputEditText>(R.id.editServerToken)
        val testResult = view.findViewById<TextView>(R.id.serverTestResult)
        val btnTest = view.findViewById<MaterialButton>(R.id.btnServerTest)
        val btnSendCookies = view.findViewById<MaterialButton>(R.id.btnSendCookies)

        switchEnabled.isChecked = current.enabled
        editUrl.setText(current.baseUrl)
        editToken.setText(current.apiToken)

        fun bothFieldsReady(): Boolean =
            ServerResolverRules.normalizeBaseUrl(editUrl.text?.toString()) != null &&
                ServerResolverRules.normalizeToken(editToken.text?.toString()).isNotEmpty()

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                urlLayout.error = null
                tokenLayout.error = null
                testResult.text = ""
                // URL+토큰이 둘 다 입력되면 자동 활성
                if (bothFieldsReady() && !switchEnabled.isChecked) {
                    switchEnabled.isChecked = true
                }
            }
        }
        editUrl.addTextChangedListener(watcher)
        editToken.addTextChangedListener(watcher)

        btnTest.setOnClickListener {
            val base = ServerResolverRules.normalizeBaseUrl(editUrl.text?.toString())
            val token = ServerResolverRules.normalizeToken(editToken.text?.toString())
            if (base == null) {
                testResult.text = "서버 주소를 http:// 또는 https://로 입력하세요"
                return@setOnClickListener
            }
            if (token.isEmpty()) {
                testResult.text = "API 토큰을 입력하세요"
                return@setOnClickListener
            }
            btnTest.isEnabled = false
            btnTest.text = "확인 중…"
            testResult.text = "서버 연결을 확인하는 중…"
            val cfg = ServerResolverConfig(enabled = true, baseUrl = base, apiToken = token)
            Thread({
                val result = PrivateResolveClient.testConnection(cfg)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnTest.isEnabled = true
                    btnTest.text = "연결 테스트"
                    testResult.text = result.message
                    testResult.setTextColor(
                        ContextCompat.getColor(this, if (result.ok) R.color.brand_teal else R.color.brand_private)
                    )
                }
            }, "stage0-test").start()
        }

        // 이미 로그인된 WebView 쿠키를 Netscape cookies.txt 로 뽑아 서버 POST /private-cookies 로 전송.
        // 쿠키 원문은 메모리에서 요청 본문으로만 쓰고 상태 문구·토스트·저장소·로그 어디에도 남기지 않습니다.
        btnSendCookies.setOnClickListener {
            val base = ServerResolverRules.normalizeBaseUrl(editUrl.text?.toString())
            val token = ServerResolverRules.normalizeToken(editToken.text?.toString())
            if (base == null) {
                testResult.text = "서버 주소를 http:// 또는 https://로 입력하세요"
                testResult.setTextColor(ContextCompat.getColor(this, R.color.brand_private))
                return@setOnClickListener
            }
            if (token.isEmpty()) {
                testResult.text = "API 토큰을 입력하세요"
                testResult.setTextColor(ContextCompat.getColor(this, R.color.brand_private))
                return@setOnClickListener
            }
            // CookieManager 는 메인 스레드에서 읽고, 원문은 이 지역 변수에만 둡니다.
            val cookieManager = CookieManager.getInstance()
            val rawByUrl = LinkedHashMap<String, String?>()
            for (url in NetscapeCookieFormatter.COOKIE_URLS) {
                rawByUrl[url] = cookieManager.getCookie(url)
            }
            val cookies = NetscapeCookieFormatter.merge(rawByUrl)
            if (!NetscapeCookieFormatter.hasYouTubeAuthCookie(cookies)) {
                testResult.text = "먼저 내 동영상 목록에서 YouTube 로그인을 완료해 주세요."
                testResult.setTextColor(ContextCompat.getColor(this, R.color.brand_private))
                toast("YouTube 로그인이 필요합니다")
                return@setOnClickListener
            }
            val cookiesTxt = NetscapeCookieFormatter.format(cookies)
            btnSendCookies.isEnabled = false
            btnSendCookies.text = "전송 중…"
            testResult.text = "서버로 쿠키를 전송하는 중…"
            val cfg = ServerResolverConfig(enabled = true, baseUrl = base, apiToken = token)
            Thread({
                val result = PrivateResolveClient.uploadCookies(cfg, cookiesTxt)
                uiHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    btnSendCookies.isEnabled = true
                    btnSendCookies.text = "내 쿠키 서버로 전송"
                    testResult.text = result.message
                    testResult.setTextColor(
                        ContextCompat.getColor(this, if (result.ok) R.color.brand_teal else R.color.brand_private)
                    )
                    toast(result.message)
                }
            }, "cookie-upload").start()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("서버(yt-dlp) 설정")
            .setView(view)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
            .setNeutralButton("지우기", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val rawUrl = editUrl.text?.toString().orEmpty().trim()
            val token = ServerResolverRules.normalizeToken(editToken.text?.toString())
            val enabled = switchEnabled.isChecked
            if (rawUrl.isEmpty() && token.isEmpty()) {
                store.save(ServerResolverConfig(enabled = false, baseUrl = "", apiToken = ""))
                toast("서버 설정을 비웠습니다")
                dialog.dismiss()
                return@setOnClickListener
            }
            val base = ServerResolverRules.normalizeBaseUrl(rawUrl)
            if (base == null) {
                urlLayout.error = "http:// 또는 https:// 주소를 입력하세요"
                return@setOnClickListener
            }
            if (enabled && token.isEmpty()) {
                tokenLayout.error = "API 토큰을 입력하세요"
                return@setOnClickListener
            }
            store.save(ServerResolverConfig(enabled = enabled, baseUrl = base, apiToken = token))
            toast(if (enabled) "서버 설정을 저장했습니다" else "서버 설정을 저장했습니다 (사용 안 함)")
            dialog.dismiss()
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            store.clear()
            toast("서버 설정을 지웠습니다")
            dialog.dismiss()
        }
    }

    // ---------------------------------------------------------------- 백업

    private fun showBackupMenu() {
        val date = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val hiddenCount = hiddenIds.size
        val items = mutableListOf(
            "백업 내보내기 (JSON 파일로 저장)",
            "백업 가져오기 (JSON 파일 불러오기)",
            "🧹 캐시 · 저장공간 정리"
        )
        if (hiddenCount > 0) items.add("🙈 숨긴 영상 ${hiddenCount}개 다시 보이기")
        AlertDialog.Builder(this)
            .setTitle("백업 · 캐시 관리")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> exportLauncher.launch("travel-videos-backup-$date.json")
                    1 -> importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    2 -> showStorageDialog()
                    else -> if (hiddenCount > 0) promptRestoreHiddenVideos()
                }
            }
            .show()
    }

    /** v1.42: 썸네일·메모리·재생기록·진단 로그 캐시를 보여 주고 골라서 비웁니다. */
    private fun showStorageDialog() {
        val (thumbFiles, thumbBytes) = ThumbnailLoader.diskStats(this)
        val progress = PlaybackStore.snapshot(this)
        val stats = CacheStats(
            thumbDiskFiles = thumbFiles,
            thumbDiskBytes = thumbBytes,
            memoryThumbEntries = ThumbnailLoader.memoryEntryCount(),
            memoryThumbKb = ThumbnailLoader.memoryUsageKb(),
            prefetchEntries = StreamPrefetchCache.size(),
            progressEntries = progress.size,
            debugLogEntries = PlaybackDebugLog.snapshot().size
        )
        val orphans = CacheCleanupRules.orphanProgressIds(progress.keys, videos.map { it.videoId })
        val message = CacheCleanupRules.summaryLines(stats).joinToString("\n") +
            if (orphans.isNotEmpty()) "\n\n· 목록에 없는 재생기록: ${orphans.size}개" else ""
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items.add(
            "🧹 썸네일 캐시 비우기 (파일 ${thumbFiles}개 · ${CacheCleanupRules.formatBytes(thumbBytes)})" to {
                val removed = ThumbnailLoader.clearDiskCache(this)
                toast("썸네일 캐시 ${removed}개를 비웠습니다")
                refreshVideos()
            }
        )
        items.add(
            "⚡ 메모리 캐시 · 진단 로그 비우기" to {
                ThumbnailLoader.clearMemoryCache()
                StreamPrefetchCache.clear()
                PlaybackDebugLog.clear()
                toast("메모리 캐시와 진단 로그를 비웠습니다")
                refreshVideos()
            }
        )
        if (orphans.isNotEmpty()) {
            items.add(
                "↺ 목록에 없는 재생기록 ${orphans.size}개 지우기" to {
                    val removed = PlaybackStore.remove(this, orphans)
                    syncPlaybackProgress()
                    toast("재생기록 ${removed}개를 정리했습니다")
                    refreshVideos()
                }
            )
        }
        AlertDialog.Builder(this)
            .setTitle("캐시 · 저장공간")
            .setMessage(message)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setNegativeButton("닫기", null)
            .show()
    }

    // ---------------------------------------------------------------- 어댑터

    private class VideoAdapter(
        private val onClick: (TravelVideo) -> Unit,
        private val onLongClick: (TravelVideo) -> Unit,
        private val onCopy: (TravelVideo) -> Unit,
        private val onShare: (TravelVideo) -> Unit,
        private val onToggleSelect: (TravelVideo) -> Unit,
        private val folderNameProvider: (String) -> String,
        private val formatDuration: (Long) -> String
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<TravelVideo> = emptyList()
        private var selectionMode: Boolean = false
        private var selectedIds: Set<String> = emptySet()
        private var showFolderName: Boolean = false
        private var viewMode: ViewMode = ViewMode.DEFAULT
        private var deletedIds: Set<String> = emptySet()

        fun submit(
            list: List<TravelVideo>,
            selectionMode: Boolean,
            selectedIds: Set<String>,
            showFolderName: Boolean,
            viewMode: ViewMode,
            deletedIds: Set<String> = emptySet()
        ) {
            this.items = list
            this.selectionMode = selectionMode
            this.selectedIds = selectedIds
            this.showFolderName = showFolderName
            this.viewMode = viewMode
            this.deletedIds = deletedIds
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = viewMode.ordinal

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (ViewMode.values().getOrElse(viewType) { ViewMode.DEFAULT }) {
                ViewMode.LARGE -> LargeHolder(inflater.inflate(R.layout.item_video, parent, false))
                ViewMode.SMALL -> SmallHolder(inflater.inflate(R.layout.item_video_small, parent, false))
                ViewMode.LIST -> ListHolder(inflater.inflate(R.layout.item_video_list, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val video = items[position]
            when (holder) {
                is LargeHolder -> bindLarge(holder, video)
                is SmallHolder -> bindSmall(holder, video)
                is ListHolder -> bindList(holder, video, position)
            }
        }

        private fun bindClicks(itemView: View, check: CheckBox, video: TravelVideo) {
            val isSelected = selectedIds.contains(video.id)
            check.visibility = if (selectionMode) View.VISIBLE else View.GONE
            check.isChecked = isSelected
            check.alpha = if (isSelected) 1f else 0.75f
            itemView.setOnClickListener { onClick(video) }
            itemView.setOnLongClickListener {
                onLongClick(video)
                true
            }
            check.setOnClickListener { onToggleSelect(video) }
        }

        private fun progressPercent(video: TravelVideo): Int? =
            if (!video.watched && video.durationMs > 0L && video.lastPositionMs > 0L) {
                video.progressPercent
            } else null

        private fun folderMeta(video: TravelVideo): String? =
            if (showFolderName) folderNameProvider(video.folderId).takeIf { it.isNotBlank() } else null

        /** v1.51: 유튜브에서 삭제된 것으로 확인된 영상인지(목록에 유지한 경우 “삭제된 영상” 표시). */
        private fun isDeleted(video: TravelVideo): Boolean =
            video.videoId.isNotBlank() && video.videoId in deletedIds

        private fun bindLarge(holder: LargeHolder, video: TravelVideo) {
            holder.title.text = video.title

            val metaParts = mutableListOf<String>()
            if (video.recordedDate.isNotBlank()) metaParts.add("📅 ${video.recordedDate}")
            folderMeta(video)?.let { metaParts.add("📁 $it") }
            if (isDeleted(video)) metaParts.add("🗑 삭제된 영상")
            if (video.isPrivate) metaParts.add("🔒 비공개")
            if (video.watched) metaParts.add("✓ 시청 완료")
            holder.meta.text = metaParts.joinToString(" · ")
            holder.meta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE

            holder.deletedBadge.visibility = if (isDeleted(video)) View.VISIBLE else View.GONE
            holder.privateBadge.visibility = if (video.isPrivate) View.VISIBLE else View.GONE
            holder.watchedBadge.visibility = if (video.watched) View.VISIBLE else View.GONE
            holder.memo.text = video.memo
            holder.memo.visibility = if (video.memo.isBlank()) View.GONE else View.VISIBLE

            if (video.hasResumePoint) {
                holder.resumeBadge.visibility = View.VISIBLE
                holder.resumeBadge.text = "▶ 이어보기 ${formatDuration(video.lastPositionMs)}"
            } else {
                holder.resumeBadge.visibility = View.GONE
            }
            if (video.durationMs > 0L) {
                holder.durationBadge.visibility = View.VISIBLE
                holder.durationBadge.text = formatDuration(video.durationMs)
            } else {
                holder.durationBadge.visibility = View.GONE
            }
            val percent = progressPercent(video)
            if (percent != null) {
                holder.watchProgress.visibility = View.VISIBLE
                holder.watchProgress.setProgressCompat(percent, false)
            } else {
                holder.watchProgress.visibility = View.GONE
            }

            ThumbnailLoader.load(holder.thumb, video.videoId, video.thumbnailUrl, video.isPrivate)
            bindClicks(holder.itemView, holder.selectionCheck, video)
            holder.copy.setOnClickListener { onCopy(video) }
            holder.share.setOnClickListener { onShare(video) }
        }

        private fun bindSmall(holder: SmallHolder, video: TravelVideo) {
            holder.title.text = video.title

            val metaParts = mutableListOf<String>()
            if (video.recordedDate.isNotBlank()) metaParts.add("📅 ${video.recordedDate}")
            folderMeta(video)?.let { metaParts.add("📁 $it") }
            if (isDeleted(video)) metaParts.add("🗑 삭제된 영상")
            if (video.hasResumePoint) metaParts.add("▶ ${formatDuration(video.lastPositionMs)}")
            holder.meta.text = metaParts.joinToString(" · ")
            holder.meta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE

            holder.privateBadge.visibility = if (video.isPrivate) View.VISIBLE else View.GONE
            holder.watchedBadge.visibility = if (video.watched) View.VISIBLE else View.GONE
            holder.resumeBadge.visibility = if (video.hasResumePoint) View.VISIBLE else View.GONE
            if (video.durationMs > 0L) {
                holder.durationBadge.visibility = View.VISIBLE
                holder.durationBadge.text = formatDuration(video.durationMs)
            } else {
                holder.durationBadge.visibility = View.GONE
            }

            val percent = progressPercent(video)
            if (percent != null) {
                holder.watchProgress.visibility = View.VISIBLE
                holder.watchProgress.setProgressCompat(percent, false)
            } else {
                holder.watchProgress.visibility = View.GONE
            }

            ThumbnailLoader.load(holder.thumb, video.videoId, video.thumbnailUrl, video.isPrivate)
            bindClicks(holder.itemView, holder.selectionCheck, video)
        }

        private fun bindList(holder: ListHolder, video: TravelVideo, position: Int) {
            holder.title.text = video.title

            holder.index.text = if (video.watched) "✓" else (position + 1).toString()
            val indexColor = if (video.watched) R.color.watched_bg else R.color.text_tertiary
            holder.index.setTextColor(ContextCompat.getColor(holder.itemView.context, indexColor))
            holder.index.visibility = if (selectionMode) View.GONE else View.VISIBLE

            val metaParts = mutableListOf<String>()
            if (video.recordedDate.isNotBlank()) metaParts.add(video.recordedDate)
            if (isDeleted(video)) metaParts.add("🗑 삭제된 영상")
            if (video.isPrivate) metaParts.add("🔒")
            if (video.hasResumePoint) metaParts.add("▶ ${formatDuration(video.lastPositionMs)}")
            holder.meta.text = metaParts.joinToString(" · ")
            holder.meta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE

            val percent = progressPercent(video)
            if (percent != null) {
                holder.watchProgress.visibility = View.VISIBLE
                holder.watchProgress.setProgressCompat(percent, false)
            } else {
                holder.watchProgress.visibility = View.GONE
            }

            bindClicks(holder.itemView, holder.selectionCheck, video)
        }

        class LargeHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.thumbImage)
            val title: TextView = view.findViewById(R.id.titleText)
            val meta: TextView = view.findViewById(R.id.metaText)
            val memo: TextView = view.findViewById(R.id.memoText)
            val copy: ImageButton = view.findViewById(R.id.btnCopyLink)
            val share: ImageButton = view.findViewById(R.id.btnShareVideo)
            val privateBadge: TextView = view.findViewById(R.id.privateBadge)
            val deletedBadge: TextView = view.findViewById(R.id.deletedBadge)
            val watchedBadge: TextView = view.findViewById(R.id.watchedBadge)
            val resumeBadge: TextView = view.findViewById(R.id.resumeBadge)
            val durationBadge: TextView = view.findViewById(R.id.durationBadge)
            val selectionCheck: CheckBox = view.findViewById(R.id.selectionCheck)
            val watchProgress: LinearProgressIndicator = view.findViewById(R.id.watchProgress)
        }

        class SmallHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.thumbImage)
            val title: TextView = view.findViewById(R.id.titleText)
            val meta: TextView = view.findViewById(R.id.metaText)
            val privateBadge: TextView = view.findViewById(R.id.privateBadge)
            val watchedBadge: TextView = view.findViewById(R.id.watchedBadge)
            val resumeBadge: TextView = view.findViewById(R.id.resumeBadge)
            val durationBadge: TextView = view.findViewById(R.id.durationBadge)
            val selectionCheck: CheckBox = view.findViewById(R.id.selectionCheck)
            val watchProgress: LinearProgressIndicator = view.findViewById(R.id.watchProgress)
        }

        class ListHolder(view: View) : RecyclerView.ViewHolder(view) {
            val index: TextView = view.findViewById(R.id.listIndexText)
            val title: TextView = view.findViewById(R.id.titleText)
            val meta: TextView = view.findViewById(R.id.metaText)
            val selectionCheck: CheckBox = view.findViewById(R.id.selectionCheck)
            val watchProgress: LinearProgressIndicator = view.findViewById(R.id.watchProgress)
        }
    }
}
