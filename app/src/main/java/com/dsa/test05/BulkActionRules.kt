package com.dsa.test05

/**
 * v1.52: 선택 모드 일괄 동작(시청 완료/미시청 되돌리기, 링크 복사·공유, 숨기기)의 순수 규칙.
 * Android 클래스에 기대지 않아 JVM 단위 테스트로 검증합니다.
 */
object BulkActionRules {

    /** 일괄 시청 상태 변경 결과. `changed` 는 (목록 위치, 바꾸기 전 항목) — 되돌리기에 그대로 씁니다. */
    data class WatchedChange(
        val videos: List<TravelVideo>,
        val changed: List<Pair<Int, TravelVideo>>
    )

    /**
     * 선택한 영상들의 시청 상태를 한 번에 바꿉니다.
     * 바뀐 항목은 이어보기 위치·재생 시간을 0으로 지우고 `lastWatchedAt` 을 지금 시각으로 남깁니다(단일 토글과 동일).
     * 이미 원하는 상태인 영상은 건드리지 않습니다.
     */
    fun setWatched(
        videos: List<TravelVideo>,
        ids: Set<String>,
        watched: Boolean,
        nowMs: Long
    ): WatchedChange {
        val changed = ArrayList<Pair<Int, TravelVideo>>()
        val out = ArrayList<TravelVideo>(videos.size)
        videos.forEachIndexed { index, v ->
            if (v.id in ids && v.watched != watched) {
                changed.add(index to v)
                out.add(
                    v.copy(
                        watched = watched,
                        lastPositionMs = 0L,
                        durationMs = 0L,
                        lastWatchedAt = nowMs
                    )
                )
            } else {
                out.add(v)
            }
        }
        return WatchedChange(out, changed)
    }

    /** 선택한 영상 중 유효한 유튜브 영상 ID를 가진 것들만 숨기기 대상으로 고릅니다. */
    fun hideableIds(videos: List<TravelVideo>, ids: Set<String>): Set<String> {
        val out = LinkedHashSet<String>()
        for (v in videos) {
            if (v.id in ids && YouTubeParser.isValidVideoId(v.videoId)) out.add(v.videoId)
        }
        return out
    }

    /** 선택한 영상의 유튜브 링크를 한 줄에 하나씩(클립보드 복사용). */
    fun linksOnly(videos: List<TravelVideo>, ids: Set<String>): String =
        videos.filter { it.id in ids }
            .map { YouTubeParser.watchUrl(it.videoId, it.url) }
            .filter { it.isNotBlank() }
            .joinToString("\n")

    /** 선택한 영상을 공유용 글로: "제목\n링크" 블록을 빈 줄로 구분합니다. */
    fun shareText(videos: List<TravelVideo>, ids: Set<String>): String =
        videos.filter { it.id in ids }
            .mapNotNull { v ->
                val url = YouTubeParser.watchUrl(v.videoId, v.url)
                val title = v.title.trim()
                when {
                    url.isBlank() && title.isBlank() -> null
                    url.isBlank() -> title
                    title.isBlank() -> url
                    else -> title + "\n" + url
                }
            }
            .joinToString("\n\n")
}
