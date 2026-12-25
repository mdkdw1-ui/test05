package com.dsa.test05

import java.util.Locale

/** 버전 문자열 비교 (단위 테스트 가능한 순수 로직). */
object VersionUtils {
    /** "1.07" 같은 버전 문자열을 숫자 단위로 비교합니다. a가 크면 양수. */
    fun compareVersions(a: String, b: String): Int {
        val pa = parse(a)
        val pb = parse(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val diff = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    private fun parse(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V").split(".")
            .map { part -> part.filter { it.isDigit() }.toIntOrNull() ?: 0 }
}

/**
 * 유튜브 링크/공유 텍스트 파싱.
 * youtu.be, watch?v=, shorts/, live/, embed/, v/, m.youtube.com, music.youtube.com,
 * 공유 문구가 섞인 텍스트, 스킴 없는 주소, 11자 영상 ID까지 처리합니다.
 */
object YouTubeParser {
    private const val TRAILING_PUNCTUATION = ".,;:!?)]}\"'"

    private val youtubeVideoIdRegexes = listOf(
        Regex(
            """(?:youtu\.be/|youtube\.com/(?:watch\?(?:[^#\s]*?&)?v=|embed/|v/|shorts/|live/))([A-Za-z0-9_-]{11})""",
            RegexOption.IGNORE_CASE
        ),
        Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
    )
    private val looseVideoIdRegex = Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
    private val playlistRegex = Regex("""[?&]list=([A-Za-z0-9_-]{10,})""")
    private val youtubeUrlRegex = Regex(
        """(?:(?:https?://)?(?:[A-Za-z0-9-]+\.)*(?:youtube\.com|youtu\.be)/[A-Za-z0-9\-._~:/?#\[\]@!&'()*+,;=%]*)""",
        RegexOption.IGNORE_CASE
    )
    private val httpUrlRegex = Regex(
        """https?://[A-Za-z0-9\-._~:/?#\[\]@!&'()*+,;=%]+""",
        RegexOption.IGNORE_CASE
    )

    fun isValidVideoId(id: String): Boolean =
        id.length == 11 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    fun extractVideoId(input: String?): String {
        val text = input?.trim().orEmpty()
        if (text.isBlank()) return ""
        if (isValidVideoId(text)) return text
        // 유튜브 주소가 있으면 그 주소 안에서만 영상 ID를 찾습니다 (다른 사이트 링크는 거부).
        val ytUrl = youtubeUrlRegex.find(text)?.value
        if (ytUrl != null) {
            for (regex in youtubeVideoIdRegexes) {
                val match = regex.find(ytUrl) ?: continue
                val id = match.groupValues[1]
                if (isValidVideoId(id)) return id
            }
            return ""
        }
        // 주소가 아닌 짧은 입력(예: "?v=...")만 예외적으로 허용합니다.
        if (text.contains("://") || text.contains("www.", ignoreCase = true) || text.contains('/')) return ""
        val match = looseVideoIdRegex.find(text) ?: return ""
        val id = match.groupValues[1]
        return if (isValidVideoId(id)) id else ""
    }

    fun extractPlaylistId(input: String?): String {
        val text = input?.trim().orEmpty()
        if (text.isBlank()) return ""
        return playlistRegex.find(text)?.groupValues?.get(1).orEmpty()
    }

    /** 공유 텍스트나 입력값에서 첫 번째 유튜브 주소(없으면 첫 http 주소)를 뽑아냅니다. */
    fun extractUrlFromSharedText(sharedText: String?): String {
        val text = sharedText?.trim().orEmpty()
        if (text.isBlank()) return ""
        val yt = youtubeUrlRegex.find(text)?.value?.let { cleanUrl(it) }
        if (!yt.isNullOrBlank()) return ensureScheme(yt)
        val http = httpUrlRegex.find(text)?.value?.let { cleanUrl(it) }
        if (!http.isNullOrBlank()) return http
        return text
    }

    fun canonicalWatchUrl(videoId: String): String =
        if (isValidVideoId(videoId)) "https://www.youtube.com/watch?v=$videoId" else ""

    fun watchUrl(videoId: String, fallbackUrl: String?): String {
        val canonical = canonicalWatchUrl(videoId)
        if (canonical.isNotBlank()) return canonical
        val fallback = fallbackUrl?.trim().orEmpty()
        if (fallback.isNotBlank()) return fallback
        return ""
    }

    data class ParsedInput(
        val videoId: String,
        val playlistId: String,
        val url: String
    )

    fun parse(input: String?): ParsedInput {
        val text = input?.trim().orEmpty()
        if (text.isBlank()) return ParsedInput("", "", "")
        val sharedUrl = extractUrlFromSharedText(text)
        val videoId = extractVideoId(text).ifBlank { extractVideoId(sharedUrl) }
        val playlistId = extractPlaylistId(text)
        val url = when {
            videoId.isNotBlank() -> canonicalWatchUrl(videoId)
            sharedUrl.startsWith("http://", true) || sharedUrl.startsWith("https://", true) -> sharedUrl
            else -> text
        }
        return ParsedInput(videoId, playlistId, url)
    }

    private fun cleanUrl(raw: String): String = raw.trimEnd(*TRAILING_PUNCTUATION.toCharArray())

    private fun ensureScheme(url: String): String =
        if (url.startsWith("http://", true) || url.startsWith("https://", true)) url else "https://$url"
}

/** 중복 확인·영상 ID 보정 등 영상 목록 규칙. */
object VideoRules {
    fun findDuplicate(
        videos: List<TravelVideo>,
        videoId: String,
        excludeRowId: String? = null
    ): TravelVideo? {
        if (!YouTubeParser.isValidVideoId(videoId)) return null
        return videos.firstOrNull { it.id != excludeRowId && it.videoId == videoId }
    }

    fun normalizeVideoId(videoId: String?, url: String?): String {
        val raw = videoId?.trim().orEmpty()
        if (YouTubeParser.isValidVideoId(raw)) return raw
        return YouTubeParser.extractVideoId(url)
    }

    fun dateKey(text: String): String = text.filter { it.isDigit() }
}

/** 검색·필터·정렬 순수 로직. */
object VideoQuery {
    const val ALL_FOLDERS = "__all__"

    fun filterAndSort(
        videos: List<TravelVideo>,
        folders: List<TripFolder>,
        sortMode: SortMode,
        searchQuery: String = "",
        privateOnly: Boolean = false,
        unwatchedOnly: Boolean = false,
        folderId: String? = null,
        resumeOnly: Boolean = false
    ): List<TravelVideo> {
        val folderNames = folders.associate { it.id to it.name.lowercase(Locale.ROOT) }
        val tokens = searchQuery.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

        var seq: Sequence<TravelVideo> = videos.asSequence()
        if (folderId != null) {
            seq = seq.filter { it.folderId == folderId }
        }
        if (privateOnly) {
            seq = seq.filter { it.isPrivate }
        }
        if (unwatchedOnly) {
            seq = seq.filter { !it.watched }
        }
        if (resumeOnly) {
            seq = seq.filter { it.hasResumePoint }
        }
        if (tokens.isNotEmpty()) {
            seq = seq.filter { video ->
                val folderName = folderNames[video.folderId].orEmpty()
                val haystack = buildString {
                    append(video.title.lowercase(Locale.ROOT)).append('\n')
                    append(video.memo.lowercase(Locale.ROOT)).append('\n')
                    append(video.recordedDate.lowercase(Locale.ROOT)).append('\n')
                    append(folderName).append('\n')
                    append(video.videoId.lowercase(Locale.ROOT))
                }
                tokens.all { haystack.contains(it) }
            }
        }
        return sort(seq.toList(), sortMode)
    }

    fun sort(list: List<TravelVideo>, sortMode: SortMode): List<TravelVideo> {
        return when (sortMode) {
            SortMode.DATE_DESC -> list.sortedWith(
                compareByDescending<TravelVideo> { it.createdAt }
                    .thenBy { it.title.lowercase(Locale.ROOT) }
            )
            SortMode.DATE_ASC -> list.sortedWith(
                compareBy<TravelVideo> { it.createdAt }
                    .thenBy { it.title.lowercase(Locale.ROOT) }
            )
            SortMode.TITLE_ASC -> list.sortedWith(
                compareBy<TravelVideo> { it.title.lowercase(Locale.ROOT) }
                    .thenByDescending { it.createdAt }
            )
            SortMode.RECORDED_DESC -> list.sortedWith(recordedComparator(descending = true))
            SortMode.RECORDED_ASC -> list.sortedWith(recordedComparator(descending = false))
            // v1.42: 최근에 본 순서(이어보기 가능한 영상이 시청 완료된 영상보다 먼저).
            SortMode.RECENT_WATCHED -> list.sortedWith(
                compareByDescending<TravelVideo> { it.lastWatchedAt }
                    .thenByDescending { it.hasResumePoint }
                    .thenByDescending { it.createdAt }
                    .thenBy { it.title.lowercase(Locale.ROOT) }
            )
        }
    }

    private fun recordedComparator(descending: Boolean): Comparator<TravelVideo> =
        Comparator { a, b ->
            val ka = VideoRules.dateKey(a.recordedDate)
            val kb = VideoRules.dateKey(b.recordedDate)
            val aEmpty = ka.isEmpty()
            val bEmpty = kb.isEmpty()
            if (aEmpty != bEmpty) return@Comparator if (aEmpty) 1 else -1
            if (!aEmpty) {
                val c = if (descending) kb.compareTo(ka) else ka.compareTo(kb)
                if (c != 0) return@Comparator c
            }
            val c2 = b.createdAt.compareTo(a.createdAt)
            if (c2 != 0) return@Comparator c2
            a.title.lowercase(Locale.ROOT).compareTo(b.title.lowercase(Locale.ROOT))
        }
}
