package com.dsa.test05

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
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

private lateinit var storage: TravelStorage
private var folders: MutableList<TripFolder> = mutableListOf()
private var videos: MutableList<VideoItem> = mutableListOf()
private var selectedFolderId: String? = null
private var sortMode: SortMode = SortMode.DATE_DESC
private var searchQuery: String = ""

private lateinit var chipGroupFolders: ChipGroup
private lateinit var recyclerVideos: RecyclerView
private lateinit var emptyText: TextView
private lateinit var searchEdit: EditText
private lateinit var sortButton: Button
private lateinit var videoAdapter: VideoAdapter

private var pendingSharedUrl: String? = null
private var pendingSharedTitle: String? = null

private val exportBackupLauncher =
    registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            exportBackupToUri(uri)
        }
    }

private val importBackupLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importBackupFromUri(uri)
        }
    }

override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)

    storage = TravelStorage(this)
    val loaded = storage.loadData()
    folders = loaded.folders.toMutableList()
    videos = loaded.videos.toMutableList()

    selectedFolderId = savedInstanceState?.getString(STATE_FOLDER_ID)
        ?: folders.firstOrNull()?.id
    sortMode = savedInstanceState?.getString(STATE_SORT_MODE)?.let {
        runCatching { SortMode.valueOf(it) }.getOrDefault(SortMode.DATE_DESC)
    } ?: SortMode.DATE_DESC
    searchQuery = savedInstanceState?.getString(STATE_SEARCH_QUERY) ?: ""

    val root = findViewById<View>(R.id.rootLayout)
    val baseH = (16 * resources.displayMetrics.density).toInt()
    val baseV = (12 * resources.displayMetrics.density).toInt()
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
        )
        view.setPadding(
            baseH + bars.left,
            baseV + bars.top,
            baseH + bars.right,
            baseV + bars.bottom
        )
        insets
    }

    bindViews()
    checkRuntimePermissionsOnce()
    handleIncomingIntent(intent)
    refreshAll()
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIncomingIntent(intent)
    refreshAll()
}

override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putString(STATE_FOLDER_ID, selectedFolderId)
    outState.putString(STATE_SORT_MODE, sortMode.name)
    outState.putString(STATE_SEARCH_QUERY, searchQuery)
}

private fun checkRuntimePermissionsOnce() {
    // 현재 앱은 INTERNET 외 추가 런타임 권한이 필요하지 않으며,
    // 추후 권한 체크가 추가될 경우 거부 후 자동 반복 요청하지 않도록 기록합니다.
    if (!storage.isPermissionPromptConsumed("core_check")) {
        storage.markPermissionPromptConsumed("core_check")
    }
}

private fun bindViews() {
    chipGroupFolders = findViewById(R.id.chipGroupFolders)
    recyclerVideos = findViewById(R.id.recyclerVideos)
    emptyText = findViewById(R.id.emptyText)
    searchEdit = findViewById(R.id.searchEdit)
    sortButton = findViewById(R.id.sortButton)

    searchEdit.setText(searchQuery)
    searchEdit.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            searchQuery = s?.toString()?.trim().orEmpty()
            renderVideoList()
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })

    sortButton.setOnClickListener {
        sortMode = when (sortMode) {
            SortMode.DATE_DESC -> SortMode.DATE_ASC
            SortMode.DATE_ASC -> SortMode.TITLE_ASC
            SortMode.TITLE_ASC -> SortMode.DATE_DESC
        }
        updateSortButtonLabel()
        renderVideoList()
    }
    updateSortButtonLabel()

    findViewById<Button>(R.id.btnAddFolder).setOnClickListener { showFolderDialog(null) }
    findViewById<Button>(R.id.btnEditFolder).setOnClickListener {
        currentFolder()?.let { showFolderDialog(it) }
            ?: Toast.makeText(this, "수정할 여행 폴더를 선택하세요.", Toast.LENGTH_SHORT).show()
    }
    findViewById<Button>(R.id.btnDeleteFolder).setOnClickListener {
        currentFolder()?.let { confirmDeleteFolder(it) }
            ?: Toast.makeText(this, "삭제할 여행 폴더를 선택하세요.", Toast.LENGTH_SHORT).show()
    }
    findViewById<Button>(R.id.btnShareFolder).setOnClickListener { shareCurrentFolder() }
    findViewById<Button>(R.id.btnBackup).setOnClickListener {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.KOREA).format(Date())
        exportBackupLauncher.launch("travel_videos_$stamp.json")
    }
    findViewById<Button>(R.id.btnRestore).setOnClickListener {
        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
    }

    findViewById<FloatingActionButton>(R.id.fabAddVideo).setOnClickListener {
        showVideoDialog(null, initialUrl = pendingSharedUrl, initialTitle = pendingSharedTitle)
        pendingSharedUrl = null
        pendingSharedTitle = null
    }

    videoAdapter = VideoAdapter(
        onClick = { openYouTube(it) },
        onLongClick = { showVideoActions(it) },
        onCopy = { copyLink(it) },
        onShare = { shareVideo(it) }
    )
    recyclerVideos.layoutManager = LinearLayoutManager(this)
    recyclerVideos.adapter = videoAdapter
}

private fun updateSortButtonLabel() {
    sortButton.text = when (sortMode) {
        SortMode.DATE_DESC -> "최신순"
        SortMode.DATE_ASC -> "오래된순"
        SortMode.TITLE_ASC -> "이름순"
    }
}

private fun handleIncomingIntent(intent: Intent?) {
    if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val url = YouTubeHelper.extractUrlFromSharedText(sharedText)
        if (url.isNotBlank()) {
            pendingSharedUrl = url
            pendingSharedTitle = subject.ifBlank { sharedText.replace(url, "").trim() }
            ensureDefaultFolder()
            showVideoDialog(null, initialUrl = pendingSharedUrl, initialTitle = pendingSharedTitle)
            pendingSharedUrl = null
            pendingSharedTitle = null
        }
    }
}

private fun ensureDefaultFolder() {
    if (folders.isEmpty()) {
        val folder = TripFolder(name = "공유받은 여행")
        folders.add(folder)
        selectedFolderId = folder.id
        persist()
    }
}

private fun currentFolder(): TripFolder? =
    folders.firstOrNull { it.id == selectedFolderId } ?: folders.firstOrNull()

private fun refreshAll() {
    if (folders.none { it.id == selectedFolderId }) {
        selectedFolderId = folders.firstOrNull()?.id
    }
    renderFolderChips()
    renderVideoList()
}

private fun renderFolderChips() {
    chipGroupFolders.removeAllViews()
    for (folder in folders) {
        val count = videos.count { it.folderId == folder.id }
        val chip = Chip(this).apply {
            val meta = listOfNotNull(
                folder.dateRange.takeIf { it.isNotBlank() },
                folder.location.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            text = if (meta.isBlank()) "${folder.name} ($count)" else "${folder.name} · $meta ($count)"
            isCheckable = true
            isChecked = folder.id == selectedFolderId
            setOnClickListener {
                selectedFolderId = folder.id
                renderFolderChips()
                renderVideoList()
            }
        }
        chipGroupFolders.addView(chip)
    }
}

private fun renderVideoList() {
    val folder = currentFolder()
    val filtered = videos
        .filter { item ->
            (folder == null || item.folderId == folder.id) &&
                (searchQuery.isBlank() ||
                    item.title.contains(searchQuery, ignoreCase = true) ||
                    item.memo.contains(searchQuery, ignoreCase = true) ||
                    item.recordedDate.contains(searchQuery, ignoreCase = true))
        }
        .let { list ->
            when (sortMode) {
                SortMode.DATE_DESC -> list.sortedWith(
                    compareByDescending<VideoItem> { it.recordedDate }.thenByDescending { it.createdAt }
                )
                SortMode.DATE_ASC -> list.sortedWith(
                    compareBy<VideoItem> { it.recordedDate }.thenBy { it.createdAt }
                )
                SortMode.TITLE_ASC -> list.sortedBy { it.title.lowercase(Locale.KOREA) }
            }
        }

    videoAdapter.submitList(filtered)
    emptyText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
}

private fun showFolderDialog(existing: TripFolder?) {
    val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_folder, null)
    val nameEdit = dialogView.findViewById<EditText>(R.id.editFolderName)
    val dateEdit = dialogView.findViewById<EditText>(R.id.editFolderDate)
    val locationEdit = dialogView.findViewById<EditText>(R.id.editFolderLocation)
    val coverSpinner = dialogView.findViewById<Spinner>(R.id.spinnerCoverVideo)

    val folderVideos = existing?.let { f -> videos.filter { it.folderId == f.id } } ?: emptyList()
    val coverLabels = listOf("자동(첫 동영상)") + folderVideos.map { it.title.ifBlank { it.videoId } }
    coverSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, coverLabels)

    if (existing != null) {
        nameEdit.setText(existing.name)
        dateEdit.setText(existing.dateRange)
        locationEdit.setText(existing.location)
        val idx = folderVideos.indexOfFirst { it.videoId == existing.coverVideoId }
        if (idx >= 0) coverSpinner.setSelection(idx + 1)
    }

    AlertDialog.Builder(this)
        .setTitle(if (existing == null) "여행 폴더 만들기" else "여행 폴더 수정")
        .setView(dialogView)
        .setPositiveButton("저장") { _, _ ->
            val name = nameEdit.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "여행 이름을 입력하세요.", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            val dateRange = dateEdit.text.toString().trim()
            val location = locationEdit.text.toString().trim()
            val selectedIdx = coverSpinner.selectedItemPosition - 1
            val coverId = if (selectedIdx in folderVideos.indices) folderVideos[selectedIdx].videoId else ""

            if (existing == null) {
                val created = TripFolder(
                    name = name,
                    dateRange = dateRange,
                    location = location,
                    coverVideoId = coverId
                )
                folders.add(0, created)
                selectedFolderId = created.id
            } else {
                val idx = folders.indexOfFirst { it.id == existing.id }
                if (idx >= 0) {
                    folders[idx] = existing.copy(
                        name = name,
                        dateRange = dateRange,
                        location = location,
                        coverVideoId = coverId
                    )
                }
            }
            persist()
            refreshAll()
        }
        .setNegativeButton("취소", null)
        .show()
}

private fun confirmDeleteFolder(folder: TripFolder) {
    AlertDialog.Builder(this)
        .setTitle("폴더 삭제")
        .setMessage("'${folder.name}' 폴더와 포함된 동영상을 삭제할까요?")
        .setPositiveButton("삭제") { _, _ ->
            folders.removeAll { it.id == folder.id }
            videos.removeAll { it.folderId == folder.id }
            if (selectedFolderId == folder.id) {
                selectedFolderId = folders.firstOrNull()?.id
            }
            persist()
            refreshAll()
        }
        .setNegativeButton("취소", null)
        .show()
}

private fun showVideoDialog(
    existing: VideoItem?,
    initialUrl: String? = null,
    initialTitle: String? = null
) {
    if (folders.isEmpty()) {
        ensureDefaultFolder()
    }
    val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_video, null)
    val urlEdit = dialogView.findViewById<EditText>(R.id.editVideoUrl)
    val titleEdit = dialogView.findViewById<EditText>(R.id.editVideoTitle)
    val memoEdit = dialogView.findViewById<EditText>(R.id.editVideoMemo)
    val dateEdit = dialogView.findViewById<EditText>(R.id.editVideoDate)
    val folderSpinner = dialogView.findViewById<Spinner>(R.id.spinnerVideoFolder)

    folderSpinner.adapter = ArrayAdapter(
        this,
        android.R.layout.simple_spinner_dropdown_item,
        folders.map { it.name }
    )

    val targetFolderId = existing?.folderId ?: selectedFolderId
    val folderIdx = folders.indexOfFirst { it.id == targetFolderId }.coerceAtLeast(0)
    folderSpinner.setSelection(folderIdx)

    urlEdit.setText(existing?.url ?: initialUrl.orEmpty())
    titleEdit.setText(existing?.title ?: initialTitle.orEmpty())
    memoEdit.setText(existing?.memo.orEmpty())
    dateEdit.setText(
        existing?.recordedDate
            ?: SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date())
    )

    AlertDialog.Builder(this)
        .setTitle(if (existing == null) "동영상 추가" else "동영상 수정")
        .setView(dialogView)
        .setPositiveButton("저장") { _, _ ->
            val rawUrl = urlEdit.text.toString().trim()
            val extractedUrl = YouTubeHelper.extractUrlFromSharedText(rawUrl)
            val videoId = YouTubeHelper.extractVideoId(extractedUrl)
            if (extractedUrl.isEmpty()) {
                Toast.makeText(this, "유튜브 링크를 입력하세요.", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            val title = titleEdit.text.toString().trim().ifBlank {
                if (videoId.isNotBlank()) "유튜브 영상 ($videoId)" else "여행 동영상"
            }
            val memo = memoEdit.text.toString().trim()
            val date = dateEdit.text.toString().trim()
            val chosenFolder = folders.getOrNull(folderSpinner.selectedItemPosition) ?: return@setPositiveButton

            if (existing == null) {
                videos.add(
                    0,
                    VideoItem(
                        folderId = chosenFolder.id,
                        url = extractedUrl,
                        videoId = videoId,
                        title = title,
                        memo = memo,
                        recordedDate = date
                    )
                )
            } else {
                val idx = videos.indexOfFirst { it.id == existing.id }
                if (idx >= 0) {
                    videos[idx] = existing.copy(
                        folderId = chosenFolder.id,
                        url = extractedUrl,
                        videoId = videoId,
                        title = title,
                        memo = memo,
                        recordedDate = date
                    )
                }
            }
            selectedFolderId = chosenFolder.id
            persist()
            refreshAll()
        }
        .setNegativeButton("취소", null)
        .show()
}

private fun showVideoActions(item: VideoItem) {
    val options = arrayOf("수정", "삭제", "다른 여행 폴더로 이동")
    AlertDialog.Builder(this)
        .setTitle(item.title)
        .setItems(options) { _, which ->
            when (which) {
                0 -> showVideoDialog(item)
                1 -> {
                    videos.removeAll { it.id == item.id }
                    persist()
                    refreshAll()
                }
                2 -> showMoveVideoDialog(item)
            }
        }
        .show()
}

private fun showMoveVideoDialog(item: VideoItem) {
    if (folders.isEmpty()) return
    val names = folders.map { it.name }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle("이동할 여행 폴더 선택")
        .setItems(names) { _, which ->
            val target = folders[which]
            val idx = videos.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                videos[idx] = item.copy(folderId = target.id)
                selectedFolderId = target.id
                persist()
                refreshAll()
            }
        }
        .show()
}

private fun openYouTube(item: VideoItem) {
    val targetUrl = YouTubeHelper.watchUrl(item.videoId, item.url)
    val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
        setPackage("com.google.android.youtube")
    }
    try {
        startActivity(appIntent)
    } catch (_: Exception) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
        } catch (_: Exception) {
            Toast.makeText(this, "유튜브 앱이나 브라우저를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }
}

private fun copyLink(item: VideoItem) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("YouTube Link", item.url))
    Toast.makeText(this, "링크가 복사되었습니다.", Toast.LENGTH_SHORT).show()
}

private fun shareVideo(item: VideoItem) {
    val text = buildString {
        append(item.title)
        if (item.memo.isNotBlank()) append("\n메모: ${item.memo}")
        append("\n${item.url}")
    }
    startActivity(
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            },
            "동영상 공유"
        )
    )
}

private fun shareCurrentFolder() {
    val folder = currentFolder()
    if (folder == null) {
        Toast.makeText(this, "공유할 여행 폴더가 없습니다.", Toast.LENGTH_SHORT).show()
        return
    }
    val list = videos.filter { it.folderId == folder.id }
    val text = buildString {
        append("[${folder.name}]")
        if (folder.dateRange.isNotBlank()) append(" (${folder.dateRange})")
        if (folder.location.isNotBlank()) append(" - ${folder.location}")
        append("\n")
        if (list.isEmpty()) {
            append("등록된 동영상이 없습니다.")
        } else {
            list.forEachIndexed { i, v ->
                append("${i + 1}. ${v.title}\n   ${v.url}\n")
            }
        }
    }
    startActivity(
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text.trim())
            },
            "여행 목록 공유"
        )
    )
}

private fun exportBackupToUri(uri: Uri) {
    try {
        contentResolver.openOutputStream(uri)?.use { out ->
            out.write(TravelBackupData(folders, videos).toJsonString().toByteArray(Charsets.UTF_8))
        }
        Toast.makeText(this, "백업 파일을 저장했습니다.", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(this, "백업 저장에 실패했습니다.", Toast.LENGTH_SHORT).show()
    }
}

private fun importBackupFromUri(uri: Uri) {
    try {
        val raw = contentResolver.openInputStream(uri)?.use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }.orEmpty()
        val restored = TravelBackupData.fromJsonString(raw)
        folders = restored.folders.toMutableList()
        videos = restored.videos.toMutableList()
        selectedFolderId = folders.firstOrNull()?.id
        persist()
        refreshAll()
        Toast.makeText(this, "백업 데이터를 복원했습니다.", Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(this, "백업 파일 복원에 실패했습니다.", Toast.LENGTH_SHORT).show()
    }
}

private fun persist() {
    storage.saveData(TravelBackupData(folders, videos))
}

private class VideoAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onLongClick: (VideoItem) -> Unit,
    private val onCopy: (VideoItem) -> Unit,
    private val onShare: (VideoItem) -> Unit
) : RecyclerView.Adapter<VideoAdapter.Holder>() {

    private var items: List<VideoItem> = emptyList()

    fun submitList(newItems: List<VideoItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false)
        return Holder(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: ImageView = view.findViewById(R.id.thumbImage)
        private val title: TextView = view.findViewById(R.id.titleText)
        private val meta: TextView = view.findViewById(R.id.metaText)
        private val memo: TextView = view.findViewById(R.id.memoText)
        private val btnCopy: ImageButton = view.findViewById(R.id.btnCopyLink)
        private val btnShare: ImageButton = view.findViewById(R.id.btnShareVideo)

        fun bind(item: VideoItem) {
            title.text = item.title
            meta.text = if (item.recordedDate.isNotBlank()) item.recordedDate else item.url
            memo.text = item.memo
            memo.visibility = if (item.memo.isBlank()) View.GONE else View.VISIBLE

            thumb.tag = item.videoId
            thumb.setImageResource(android.R.drawable.ic_media_play)
            YouTubeHelper.loadThumbnail(item.videoId) { bmp ->
                thumb.post {
                    if (thumb.tag == item.videoId && bmp != null) {
                        thumb.setImageBitmap(bmp)
                    }
                }
            }

            itemView.setOnClickListener { onClick(item) }
            itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
            btnCopy.setOnClickListener { onCopy(item) }
            btnShare.setOnClickListener { onShare(item) }
        }
    }
}

companion object {
    private const val STATE_FOLDER_ID = "state_folder_id"
    private const val STATE_SORT_MODE = "state_sort_mode"
    private const val STATE_SEARCH_QUERY = "state_search_query"
}


}
