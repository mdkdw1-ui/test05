package com.dsa.test05

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.CheckBox
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.snackbar.Snackbar
import org.json.JSONArray

class MainActivity : AppCompatActivity() {

    private lateinit var storage: TravelStorage
    private var folders: MutableList<TripFolder> = mutableListOf()
    private var videos: MutableList<TravelVideo> = mutableListOf()
    private var selectedFolderId: String? = null
    private var sortMode: SortMode = SortMode.DATE_DESC
    private var searchQuery: String = ""
    private var privateOnly: Boolean = false

    private lateinit var chipGroup: ChipGroup
    private lateinit var recycler: RecyclerView
    private lateinit var emptyText: TextView
    private lateinit var sortButton: Button
    private lateinit var statsText: TextView
    private lateinit var adapter: VideoAdapter

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(BackupPayload(folders, videos).toJsonString().toByteArray(Charsets.UTF_8))
                }
                toast("백업을 내보냈습니다")
            } catch (e: Exception) {
                toast("백업 실패: ${e.message}")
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
                val data = BackupPayload.fromJsonString(raw)
                folders = data.folders.toMutableList()
                videos = data.videos.toMutableList()
                selectedFolderId = folders.firstOrNull()?.id
                save()
                refreshAll()
                toast("백업을 가져왔습니다")
            } catch (e: Exception) {
                toast("가져오기 실패: ${e.message}")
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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.rootLayout)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left + dp(16), bars.top + dp(12), bars.right + dp(16), bars.bottom)
            insets
        }

        storage = TravelStorage(this)
        val data = storage.loadData()
        folders = data.folders.toMutableList()
        videos = data.videos.toMutableList()
        selectedFolderId = folders.firstOrNull()?.id

        chipGroup = findViewById(R.id.chipGroupFolders)
        recycler = findViewById(R.id.recyclerVideos)
        emptyText = findViewById(R.id.emptyText)
        sortButton = findViewById(R.id.sortButton)
        statsText = findViewById(R.id.statsText)

        adapter = VideoAdapter(
            onClick = { video -> openVideo(video) },
            onLongClick = { video -> showVideoMenu(video) },
            onCopy = { video -> copyLink(video) },
            onShare = { video -> shareText(video.title + "\n" + YouTubeUtils.watchUrl(video.videoId, video.url)) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<Button>(R.id.btnYouTubeLogin).setOnClickListener {
            // 로그인하면 내 동영상 목록을 자동으로 가져와 추가 선택창을 띄웁니다.
            openCollectMyVideos(YouTubeWebActivity.LOGIN_URL, "유튜브 로그인")
        }
        findViewById<Button>(R.id.btnMyVideos).setOnClickListener {
            openCollectMyVideos(YouTubeWebActivity.MY_VIDEOS_URL, "내 동영상 목록")
        }
        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener {
            UpdateChecker.check(this, manual = true)
        }
        findViewById<Chip>(R.id.chipPrivateOnly).setOnCheckedChangeListener { _, checked ->
            privateOnly = checked
            refreshVideos()
        }
        findViewById<Button>(R.id.btnAddFolder).setOnClickListener { showFolderDialog(null) }
        findViewById<Button>(R.id.btnEditFolder).setOnClickListener {
            currentFolder()?.let { showFolderDialog(it) } ?: toast("폴더가 없습니다")
        }
        findViewById<Button>(R.id.btnDeleteFolder).setOnClickListener { deleteCurrentFolder() }
        findViewById<Button>(R.id.btnShareFolder).setOnClickListener { shareCurrentFolder() }
        findViewById<Button>(R.id.btnBackup).setOnClickListener {
            exportLauncher.launch("travel-videos-backup.json")
        }
        findViewById<Button>(R.id.btnRestore).setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
        findViewById<ExtendedFloatingActionButton>(R.id.fabAddVideo).setOnClickListener {
            // 복사해 둔 유튜브 링크가 있으면 바로 채워서 엽니다.
            showVideoDialog(null, clipboardYouTubeUrl())
        }
        sortButton.setOnClickListener {
            sortMode = when (sortMode) {
                SortMode.DATE_DESC -> SortMode.DATE_ASC
                SortMode.DATE_ASC -> SortMode.TITLE_ASC
                SortMode.TITLE_ASC -> SortMode.DATE_DESC
            }
            updateSortLabel()
            refreshVideos()
        }
        findViewById<EditText>(R.id.searchEdit).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshVideos()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        updateSortLabel()
        refreshAll()
        handleSharedIntent(intent)
        // 자동 업데이트: 켤 때 새 버전이 있는지 확인해 알려줍니다.
        UpdateChecker.check(this, manual = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    private fun clipboardYouTubeUrl(): String {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else ""
            val url = YouTubeUtils.extractUrlFromSharedText(text)
            if (YouTubeUtils.extractVideoId(url).isNotBlank()) url else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = YouTubeUtils.extractUrlFromSharedText(shared)
        val videoId = YouTubeUtils.extractVideoId(url)
        if (url.isBlank() || videoId.isBlank()) return
        if (folders.isEmpty()) {
            toast("먼저 여행 폴더를 만들어 주세요")
            showFolderDialog(null)
            return
        }
        val folder = currentFolder() ?: folders.first()
        if (videos.any { it.videoId == videoId && it.folderId == folder.id }) {
            toast("이미 '${folder.name}'에 있는 영상입니다")
            return
        }
        // 유튜브에서 공유하면 입력창 없이 바로 현재 폴더에 추가합니다.
        val sharedTitle = shared.lines()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.contains("http") }
            .orEmpty()
        val fallbackTitle = "여행 동영상 $videoId"
        val video = TravelVideo(
            folderId = folder.id,
            url = url,
            videoId = videoId,
            title = sharedTitle.ifBlank { fallbackTitle }
        )
        videos.add(video)
        selectedFolderId = folder.id
        save()
        refreshAll()
        Snackbar.make(recycler, "'${folder.name}'에 추가했습니다", Snackbar.LENGTH_LONG)
            .setAction("되돌리기") {
                videos.removeAll { it.id == video.id }
                save()
                refreshAll()
            }.show()
        if (sharedTitle.isBlank()) {
            YouTubeUtils.fetchTitle(videoId) { fetched ->
                if (!fetched.isNullOrBlank()) {
                    val index = videos.indexOfFirst { it.id == video.id }
                    if (index >= 0 && videos[index].title == fallbackTitle) {
                        videos[index] = videos[index].copy(title = fetched)
                        save()
                        refreshVideos()
                    }
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun save() {
        storage.saveData(BackupPayload(folders, videos))
    }

    private fun currentFolder(): TripFolder? = folders.firstOrNull { it.id == selectedFolderId }

    private fun updateSortLabel() {
        sortButton.text = when (sortMode) {
            SortMode.DATE_DESC -> "최신순"
            SortMode.DATE_ASC -> "오래된순"
            SortMode.TITLE_ASC -> "제목순"
        }
    }

    private fun refreshAll() {
        refreshChips()
        refreshVideos()
    }

    private fun refreshChips() {
        chipGroup.removeAllViews()
        for (folder in folders) {
            val count = videos.count { it.folderId == folder.id }
            val chip = Chip(this).apply {
                text = "${folder.name} ($count)"
                isCheckable = true
                isChecked = folder.id == selectedFolderId
                setOnClickListener {
                    selectedFolderId = folder.id
                    refreshAll()
                }
            }
            chipGroup.addView(chip)
        }
    }

    private fun refreshVideos() {
        val privateCount = videos.count { it.isPrivate }
        statsText.text = "여행 ${folders.size}개 · 동영상 ${videos.size}개" +
            if (privateCount > 0) " · 🔒 비공개 ${privateCount}개" else ""
        var list = videos.filter { it.folderId == selectedFolderId }
        if (privateOnly) list = list.filter { it.isPrivate }
        if (searchQuery.isNotBlank()) {
            val q = searchQuery.lowercase()
            list = list.filter {
                it.title.lowercase().contains(q) ||
                    it.memo.lowercase().contains(q) ||
                    it.recordedDate.lowercase().contains(q)
            }
        }
        list = when (sortMode) {
            SortMode.DATE_DESC -> list.sortedByDescending { it.createdAt }
            SortMode.DATE_ASC -> list.sortedBy { it.createdAt }
            SortMode.TITLE_ASC -> list.sortedBy { it.title.lowercase() }
        }
        adapter.submitList(list)
        emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        recycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showFolderDialog(existing: TripFolder?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_folder, null)
        val nameEdit = view.findViewById<EditText>(R.id.editFolderName)
        val dateEdit = view.findViewById<EditText>(R.id.editFolderDate)
        val locationEdit = view.findViewById<EditText>(R.id.editFolderLocation)
        if (existing != null) {
            nameEdit.setText(existing.name)
            dateEdit.setText(existing.dateText)
            locationEdit.setText(existing.location)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "여행 폴더 추가" else "여행 폴더 수정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val name = nameEdit.text.toString().trim()
                if (name.isBlank()) {
                    toast("폴더 이름을 입력해 주세요")
                    return@setPositiveButton
                }
                if (existing == null) {
                    val folder = TripFolder(
                        name = name,
                        dateText = dateEdit.text.toString().trim(),
                        location = locationEdit.text.toString().trim()
                    )
                    folders.add(folder)
                    selectedFolderId = folder.id
                } else {
                    val index = folders.indexOfFirst { it.id == existing.id }
                    if (index >= 0) {
                        folders[index] = existing.copy(
                            name = name,
                            dateText = dateEdit.text.toString().trim(),
                            location = locationEdit.text.toString().trim()
                        )
                    }
                }
                save()
                refreshAll()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun deleteCurrentFolder() {
        val folder = currentFolder() ?: run {
            toast("폴더가 없습니다")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("폴더 삭제")
            .setMessage("'${folder.name}' 폴더와 안의 동영상 목록을 삭제할까요? 유튜브 원본은 지워지지 않습니다.")
            .setPositiveButton("삭제") { _, _ ->
                folders.removeAll { it.id == folder.id }
                videos.removeAll { it.folderId == folder.id }
                selectedFolderId = folders.firstOrNull()?.id
                save()
                refreshAll()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showVideoDialog(existing: TravelVideo?, prefillUrl: String) {
        if (folders.isEmpty()) {
            toast("먼저 여행 폴더를 만들어 주세요")
            showFolderDialog(null)
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun field(hint: String, value: String): EditText {
            val edit = EditText(this).apply {
                this.hint = hint
                setText(value)
                setSingleLine(hint != "메모")
            }
            container.addView(edit)
            return edit
        }
        val urlEdit = field("유튜브 링크", existing?.url ?: prefillUrl)
        val pasteButton = Button(this).apply {
            text = "클립보드에서 링크 붙여넣기"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(this@MainActivity)?.toString().orEmpty()
                } else ""
                val url = YouTubeUtils.extractUrlFromSharedText(text)
                if (url.isNotBlank()) urlEdit.setText(url) else toast("클립보드에 링크가 없습니다")
            }
        }
        container.addView(pasteButton)
        val titleEdit = field("제목 (비우면 자동으로 가져옵니다)", existing?.title ?: "")
        val memoEdit = field("메모", existing?.memo ?: "")
        val dateEdit = field("촬영 날짜 (예: 2026.05.01)", existing?.recordedDate ?: "")
        val privateCheck = CheckBox(this).apply {
            text = "🔒 비공개 영상 (내 계정으로 로그인해야 보입니다)"
            isChecked = existing?.isPrivate ?: false
        }
        container.addView(privateCheck)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "동영상 추가" else "동영상 수정")
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                val url = YouTubeUtils.extractUrlFromSharedText(urlEdit.text.toString())
                if (url.isBlank()) {
                    toast("유튜브 링크를 입력해 주세요")
                    return@setPositiveButton
                }
                val videoId = YouTubeUtils.extractVideoId(url)
                if (existing == null && videoId.isNotBlank() &&
                    videos.any { it.videoId == videoId && it.folderId == selectedFolderId }
                ) {
                    toast("이미 이 여행에 등록된 영상입니다")
                    return@setPositiveButton
                }
                val typedTitle = titleEdit.text.toString().trim()
                val fallbackTitle =
                    if (videoId.isNotBlank()) "여행 동영상 $videoId" else "여행 동영상"
                val savedId: String
                if (existing == null) {
                    val folderId = selectedFolderId ?: folders.first().id
                    val video = TravelVideo(
                        folderId = folderId,
                        url = url,
                        videoId = videoId,
                        title = typedTitle.ifBlank { fallbackTitle },
                        memo = memoEdit.text.toString().trim(),
                        recordedDate = dateEdit.text.toString().trim(),
                        isPrivate = privateCheck.isChecked
                    )
                    videos.add(video)
                    savedId = video.id
                } else {
                    val index = videos.indexOfFirst { it.id == existing.id }
                    if (index >= 0) {
                        videos[index] = existing.copy(
                            url = url,
                            videoId = videoId,
                            title = typedTitle.ifBlank { fallbackTitle },
                            memo = memoEdit.text.toString().trim(),
                            recordedDate = dateEdit.text.toString().trim(),
                            isPrivate = privateCheck.isChecked
                        )
                    }
                    savedId = existing.id
                }
                save()
                refreshAll()
                if (typedTitle.isBlank() && videoId.isNotBlank() && !privateCheck.isChecked) {
                    YouTubeUtils.fetchTitle(videoId) { fetched ->
                        if (!fetched.isNullOrBlank()) {
                            val index = videos.indexOfFirst { it.id == savedId }
                            if (index >= 0 && videos[index].title == fallbackTitle) {
                                videos[index] = videos[index].copy(title = fetched)
                                save()
                                refreshVideos()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showVideoMenu(video: TravelVideo) {
        val otherFolders = folders.filter { it.id != video.folderId }
        val items = mutableListOf("앱 안에서 보기", "유튜브 앱으로 열기", "수정", "링크 복사", "공유", "삭제")
        if (otherFolders.isNotEmpty()) items.add(items.size - 1, "다른 여행으로 이동")
        AlertDialog.Builder(this)
            .setTitle(video.title)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "앱 안에서 보기" -> openVideoInApp(video)
                    "유튜브 앱으로 열기" -> openVideoExternal(video)
                    "수정" -> showVideoDialog(video, "")
                    "링크 복사" -> copyLink(video)
                    "공유" -> shareText(video.title + "\n" + YouTubeUtils.watchUrl(video.videoId, video.url))
                    "삭제" -> {
                        val index = videos.indexOfFirst { it.id == video.id }
                        if (index >= 0) {
                            val removed = videos.removeAt(index)
                            save()
                            refreshAll()
                            Snackbar.make(recycler, "삭제했습니다", Snackbar.LENGTH_LONG)
                                .setAction("되돌리기") {
                                    videos.add(index.coerceAtMost(videos.size), removed)
                                    save()
                                    refreshAll()
                                }.show()
                        }
                    }
                    "다른 여행으로 이동" -> {
                        AlertDialog.Builder(this)
                            .setTitle("이동할 여행")
                            .setItems(otherFolders.map { it.name }.toTypedArray()) { _, index ->
                                val target = otherFolders[index]
                                val videoIndex = videos.indexOfFirst { it.id == video.id }
                                if (videoIndex >= 0) {
                                    videos[videoIndex] = video.copy(folderId = target.id)
                                    save()
                                    refreshAll()
                                }
                            }
                            .show()
                    }
                }
            }
            .show()
    }

    private fun openVideo(video: TravelVideo) {
        if (video.isPrivate) {
            AlertDialog.Builder(this)
                .setTitle("🔒 비공개 영상")
                .setMessage("내 계정으로 로그인해야 볼 수 있습니다. 어디에서 볼까요?")
                .setPositiveButton("앱 안에서 보기") { _, _ -> openVideoInApp(video) }
                .setNeutralButton("유튜브 앱으로 열기") { _, _ -> openVideoExternal(video) }
                .setNegativeButton("취소", null)
                .show()
        } else {
            openVideoExternal(video)
        }
    }

    private fun openCollectMyVideos(url: String, title: String) {
        collectLauncher.launch(
            Intent(this, YouTubeWebActivity::class.java)
                .putExtra(YouTubeWebActivity.EXTRA_URL, url)
                .putExtra(YouTubeWebActivity.EXTRA_TITLE, title)
                .putExtra(YouTubeWebActivity.EXTRA_COLLECT, true)
        )
    }

    /** 로그인 후 자동으로 가져온 내 동영상 목록을 보여주고 골라서 추가합니다. */
    private fun showCollectedVideos(json: String) {
        data class Collected(val videoId: String, val title: String, val visibility: String, val isPrivate: Boolean)
        val collected = mutableListOf<Collected>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val videoId = obj.optString("videoId")
                if (videoId.length != 11) continue
                if (collected.any { it.videoId == videoId }) continue
                collected.add(
                    Collected(
                        videoId = videoId,
                        title = obj.optString("title").ifBlank { "여행 동영상 $videoId" },
                        visibility = obj.optString("visibility"),
                        isPrivate = obj.optBoolean("isPrivate", false)
                    )
                )
            }
        } catch (_: Exception) {
        }
        if (collected.isEmpty()) {
            toast("가져온 동영상이 없습니다")
            return
        }
        val existingIds = videos.map { it.videoId }.toSet()
        val labels = collected.map { item ->
            val mark = when {
                item.videoId in existingIds -> " · 이미 추가됨"
                item.isPrivate -> " · 🔒 비공개"
                item.visibility.isNotBlank() -> " · ${item.visibility}"
                else -> ""
            }
            item.title + mark
        }
        val folderName = currentFolder()?.name ?: "내 유튜브 영상"
        val newCount = collected.count { it.videoId !in existingIds }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val hint = TextView(this).apply {
            text = "새 영상 ${newCount}개가 미리 선택돼 있습니다. 빼고 싶은 것만 체크를 풀거나, 전체 해제한 뒤 골라 주세요."
        }
        container.addView(hint)
        val buttonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val selectAllButton = Button(this).apply { text = "새 영상 전체 선택" }
        val clearButton = Button(this).apply { text = "전체 해제" }
        buttonRow.addView(selectAllButton)
        buttonRow.addView(clearButton)
        container.addView(buttonRow)
        val listView = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_multiple_choice,
                labels
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(420)
            )
        }
        container.addView(listView)
        collected.forEachIndexed { index, item ->
            listView.setItemChecked(index, item.videoId !in existingIds)
        }
        selectAllButton.setOnClickListener {
            collected.forEachIndexed { index, item ->
                listView.setItemChecked(index, item.videoId !in existingIds)
            }
        }
        clearButton.setOnClickListener {
            collected.indices.forEach { listView.setItemChecked(it, false) }
        }

        AlertDialog.Builder(this)
            .setTitle("내 동영상 ${collected.size}개 · 추가할 영상 선택")
            .setMessage("선택한 영상을 '$folderName' 폴더에 추가합니다.")
            .setView(container)
            .setPositiveButton("선택한 영상 추가") { _, _ ->
                var folder = currentFolder()
                if (folder == null) {
                    folder = TripFolder(name = "내 유튜브 영상")
                    folders.add(folder)
                    selectedFolderId = folder.id
                }
                var added = 0
                collected.forEachIndexed { index, item ->
                    if (!listView.isItemChecked(index)) return@forEachIndexed
                    if (videos.any { it.videoId == item.videoId && it.folderId == folder.id }) return@forEachIndexed
                    videos.add(
                        TravelVideo(
                            folderId = folder.id,
                            url = YouTubeUtils.watchUrl(item.videoId, ""),
                            videoId = item.videoId,
                            title = item.title,
                            isPrivate = item.isPrivate
                        )
                    )
                    added++
                }
                save()
                refreshAll()
                toast(if (added > 0) "동영상 ${added}개를 추가했습니다" else "추가한 동영상이 없습니다")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun openVideoInApp(video: TravelVideo) {
        openYouTubeWeb(YouTubeUtils.watchUrl(video.videoId, video.url), video.title)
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
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("youtube", url))
        toast("링크를 복사했습니다")
    }

    private fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "공유"))
    }

    private fun shareCurrentFolder() {
        val folder = currentFolder() ?: run {
            toast("폴더가 없습니다")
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

    private class VideoAdapter(
        private val onClick: (TravelVideo) -> Unit,
        private val onLongClick: (TravelVideo) -> Unit,
        private val onCopy: (TravelVideo) -> Unit,
        private val onShare: (TravelVideo) -> Unit
    ) : RecyclerView.Adapter<VideoAdapter.Holder>() {

        private var items: List<TravelVideo> = emptyList()

        fun submitList(list: List<TravelVideo>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_video, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val video = items[position]
            holder.title.text = video.title
            holder.meta.text = listOf(
                video.recordedDate,
                if (video.isPrivate) "🔒 비공개" else "일부공개·공개"
            ).filter { it.isNotBlank() }.joinToString(" · ")
            holder.privateBadge.visibility = if (video.isPrivate) View.VISIBLE else View.GONE
            holder.memo.text = video.memo
            holder.memo.visibility = if (video.memo.isBlank()) View.GONE else View.VISIBLE
            YouTubeUtils.loadThumbnail(
                holder.thumb, video.videoId, android.R.drawable.ic_media_play
            )
            holder.itemView.setOnClickListener { onClick(video) }
            holder.itemView.setOnLongClickListener {
                onLongClick(video)
                true
            }
            holder.copy.setOnClickListener { onCopy(video) }
            holder.share.setOnClickListener { onShare(video) }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.thumbImage)
            val title: TextView = view.findViewById(R.id.titleText)
            val meta: TextView = view.findViewById(R.id.metaText)
            val memo: TextView = view.findViewById(R.id.memoText)
            val copy: ImageButton = view.findViewById(R.id.btnCopyLink)
            val share: ImageButton = view.findViewById(R.id.btnShareVideo)
            val privateBadge: TextView = view.findViewById(R.id.privateBadge)
        }
    }
}
