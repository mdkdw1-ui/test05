package com.dsa.test05

import android.content.Context
import android.content.SharedPreferences
import java.net.URI
import java.util.Locale

/**
 * v1.51: 유튜브에서 삭제·제거된 영상 판정 순수 로직.
 *
 * 원칙: 삭제 신호가 명확할 때만 true 를 돌려주고, 단순 네트워크 오류·일시적 403·타임아웃·
 * 쿠키 만료·비공개 영상·지역 제한·로그인/봇 확인은 절대 "삭제된 영상"으로 오판하지 않습니다.
 */
object DeletedVideoRules {

    const val STATUS_VIDEO_DELETED = "VIDEO_DELETED"

    /**
     * `playabilityStatus.status == "ERROR"` 와 함께일 때만 삭제로 보는 사유 문구.
     * (유튜브는 삭제·업로더 제거·계정 정지 영상에 status ERROR + 아래 문구를 내려줍니다.)
     */
    private val DELETED_PLAYER_MARKERS = listOf(
        "no longer available",
        "has been removed",
        "was removed",
        "removed by the uploader",
        "has been deleted",
        "was deleted",
        "video has been deleted",
        "deleted video",
        "account associated with this video has been terminated",
        "uploader has closed their youtube account",
        "video unavailable",
        "video is unavailable",
        "video is not available"
    )

    /** yt-dlp 오류 문자열 등 자유 텍스트에서 쓰는 더 보수적인 삭제 문구(강한 신호만). */
    private val DELETED_TEXT_MARKERS = listOf(
        "video_deleted",
        "video_removed",
        "no_longer_available",
        "video has been deleted",
        "has been deleted",
        "was deleted",
        "deleted video",
        "this video has been removed",
        "has been removed",
        "was removed",
        "removed by the uploader",
        "removed for violating",
        "no longer available",
        "account associated with this video has been terminated",
        "uploader has closed their youtube account"
    )

    /** 삭제가 아닌 사유(오판 방지). 하나라도 걸리면 삭제로 보지 않습니다. */
    private val NON_DELETED_MARKERS = listOf(
        "private video",
        "is private",
        "made this video private",
        "sign in",
        "login",
        "log in",
        "not a bot",
        "captcha",
        "robot",
        "in your country",
        "your country",
        "region",
        "geo-block",
        "geo block",
        "age-restricted",
        "age restricted",
        "members-only",
        "members only",
        "join this channel",
        "requires payment",
        "too many requests",
        "rate limit",
        "timeout",
        "timed out",
        "network",
        "connection",
        "403",
        "forbidden",
        "server error",
        "please try again",
        "cookie"
    )

    private val WORD_DELETED_RE = Regex("""\b(deleted|removed)\b""")

    /**
     * 플레이어 응답(InnerTube / WebView `ytInitialPlayerResponse`)의 `playabilityStatus` 로 판정합니다.
     * - status 가 "ERROR" 일 때만 본다(UNPLAYABLE=비공개/지역, LOGIN_REQUIRED=로그인/봇 확인 등은 제외).
     * - reason 이 비어 있으면 단정하지 않는다(오판 방지).
     * - 비공개·지역 제한·로그인/봇 확인 문구가 섞여 있으면 삭제가 아니다.
     */
    fun isDeletedPlayerStatus(status: String?, reason: String?): Boolean {
        val st = status?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (st != "ERROR") return false
        val r = reason?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (r.isEmpty()) return false
        if (NON_DELETED_MARKERS.any { r.contains(it) }) return false
        if (DELETED_PLAYER_MARKERS.any { r.contains(it) }) return true
        return WORD_DELETED_RE.containsMatchIn(r)
    }

    /**
     * yt-dlp 서버 오류 detail·오류 문자열 등 자유 텍스트로 판정합니다.
     * "Video unavailable" 처럼 모호한 문구만으로는 삭제라고 하지 않고,
     * deleted / removed / no longer available / terminated 같은 강한 신호가 있어야 true 입니다.
     */
    fun isDeletedErrorText(text: String?): Boolean {
        val t = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (t.isEmpty()) return false
        if (NON_DELETED_MARKERS.any { t.contains(it) }) return false
        if (DELETED_TEXT_MARKERS.any { t.contains(it) }) return true
        return WORD_DELETED_RE.containsMatchIn(t)
    }

    /** 유튜브(youtube.com / youtu.be / youtube-nocookie.com) 호스트인지 확인합니다. */
    fun isYouTubeHost(url: String?): Boolean {
        val host = try {
            URI(url?.trim().orEmpty()).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        } ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
    }

    /**
     * HTTP 상태로 판정합니다. 유튜브 페이지·플레이어의 404 만 "영상 없음(삭제)" 신호로 보고,
     * 우리 서버 API(예: /private-resolve)의 404(엔드포인트 없음) 는 삭제가 아닙니다.
     * 403·5xx·타임아웃 등은 삭제가 아닙니다.
     */
    fun isDeletedHttpStatus(statusCode: Int, url: String?): Boolean =
        statusCode == 404 && isYouTubeHost(url)
}

/**
 * v1.51: 숨긴 영상·삭제된 영상 ID 목록 규칙(순수 로직).
 * - 숨긴 영상(hiddenVideoIds): 목록·캐시·TV 목록에서 보이지 않게 필터링합니다.
 * - 삭제된 영상(deletedVideoIds): 사용자가 "유지"를 골라 목록에 남아도 "삭제된 영상" 표시를 하기 위한 기록입니다.
 */
object HiddenVideoRules {

    fun parseIds(raw: String?): Set<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (part in text.split(',', '\n', ' ', ';', '\t')) {
            val id = part.trim()
            if (id.isNotEmpty() && YouTubeParser.isValidVideoId(id)) out.add(id)
        }
        return out
    }

    fun serializeIds(ids: Collection<String>?): String =
        ids.orEmpty()
            .map { it.trim() }
            .filter { YouTubeParser.isValidVideoId(it) }
            .distinct()
            .sorted()
            .joinToString(",")

    /** 저장된 문자열에 ID 하나를 추가합니다(잘못된 ID 는 무시). */
    fun withId(raw: String?, videoId: String?): String {
        val id = videoId?.trim().orEmpty()
        val existing = LinkedHashSet(parseIds(raw))
        if (YouTubeParser.isValidVideoId(id)) existing.add(id)
        return serializeIds(existing)
    }

    /** 저장된 문자열에서 ID 하나를 제거합니다. */
    fun withoutId(raw: String?, videoId: String?): String {
        val id = videoId?.trim().orEmpty()
        val existing = LinkedHashSet(parseIds(raw))
        if (id.isNotEmpty()) existing.remove(id)
        return serializeIds(existing)
    }

    /** 숨긴 영상 ID 에 해당하는 항목을 목록에서 제거합니다(순서 유지). */
    fun filterVisible(videos: List<TravelVideo>, hiddenIds: Set<String>): List<TravelVideo> {
        if (hiddenIds.isEmpty()) return videos
        return videos.filter { it.videoId.isBlank() || it.videoId !in hiddenIds }
    }

    /** 전체 영상 중 숨겨진 영상 수. */
    fun hiddenCount(videos: List<TravelVideo>, hiddenIds: Set<String>): Int {
        if (hiddenIds.isEmpty()) return 0
        return videos.count { it.videoId.isNotBlank() && it.videoId in hiddenIds }
    }
}

/**
 * v1.51: 삭제 감지·숨김 목록을 SharedPreferences("deleted_video_prefs") 에 영구 저장합니다.
 * 영상 ID(11자)만 저장하며 쿠키·토큰·주소 등 민감 정보는 저장하지 않습니다.
 */
class DeletedVideoStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hiddenIds(): Set<String> = HiddenVideoRules.parseIds(prefs.getString(KEY_HIDDEN, null))

    fun deletedIds(): Set<String> = HiddenVideoRules.parseIds(prefs.getString(KEY_DELETED, null))

    fun isHidden(videoId: String): Boolean {
        val id = videoId.trim()
        return YouTubeParser.isValidVideoId(id) && id in hiddenIds()
    }

    /** 사용자가 "숨기기"를 골랐을 때: 영구 숨김 목록에 추가합니다. */
    fun hide(videoId: String) {
        val id = videoId.trim()
        if (!YouTubeParser.isValidVideoId(id)) return
        prefs.edit()
            .putString(KEY_HIDDEN, HiddenVideoRules.withId(prefs.getString(KEY_HIDDEN, null), id))
            .apply()
    }

    /** 삭제로 감지된 영상에 "삭제된 영상" 표시를 남깁니다(숨기지 않음). */
    fun markDeleted(videoId: String) {
        val id = videoId.trim()
        if (!YouTubeParser.isValidVideoId(id)) return
        prefs.edit()
            .putString(KEY_DELETED, HiddenVideoRules.withId(prefs.getString(KEY_DELETED, null), id))
            .apply()
    }

    fun clearDeleted(videoId: String) {
        val id = videoId.trim()
        if (id.isEmpty()) return
        prefs.edit()
            .putString(KEY_DELETED, HiddenVideoRules.withoutId(prefs.getString(KEY_DELETED, null), id))
            .apply()
    }

    /** v1.52: 여러 영상 ID 를 한 번에 숨김 목록에 추가합니다(잘못된 ID 무시). 새로 추가된 개수를 반환합니다. */
    fun hideAll(videoIds: Collection<String>): Int {
        var raw = prefs.getString(KEY_HIDDEN, null)
        var added = 0
        for (id in videoIds) {
            val trimmed = id.trim()
            if (!YouTubeParser.isValidVideoId(trimmed)) continue
            if (trimmed !in HiddenVideoRules.parseIds(raw)) added++
            raw = HiddenVideoRules.withId(raw, trimmed)
        }
        prefs.edit().putString(KEY_HIDDEN, raw ?: "").apply()
        return added
    }

    /** v1.52: 숨김 목록에서 지정한 영상 ID 만 다시 보이게 합니다(삭제 표시는 그대로 둠). 되돌린 개수를 반환합니다. */
    fun unhide(videoIds: Collection<String>): Int {
        val current = HiddenVideoRules.parseIds(prefs.getString(KEY_HIDDEN, null))
        val targets = videoIds.map { it.trim() }.filter { it in current }.toSet()
        if (targets.isEmpty()) return 0
        prefs.edit().putString(KEY_HIDDEN, HiddenVideoRules.serializeIds(current - targets)).apply()
        return targets.size
    }

    /** 숨긴 영상을 모두 다시 보이게 합니다(삭제 표시도 함께 해제). 되돌린 개수를 반환합니다. */
    fun restoreHidden(): Int {
        val hidden = hiddenIds()
        if (hidden.isEmpty()) return 0
        val deleted = LinkedHashSet(deletedIds()).apply { removeAll(hidden) }
        prefs.edit()
            .putString(KEY_HIDDEN, "")
            .putString(KEY_DELETED, HiddenVideoRules.serializeIds(deleted))
            .apply()
        return hidden.size
    }

    companion object {
        const val PREFS = "deleted_video_prefs"
        const val KEY_HIDDEN = "hidden_video_ids"
        const val KEY_DELETED = "deleted_video_ids"
    }
}
