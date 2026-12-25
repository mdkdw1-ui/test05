package com.dsa.test05

/** 앱(ExoPlayer) 재생을 깨끗한 웹 폴백으로 넘겨야 하는 이유. */
enum class FallbackTrigger {
    PLAYABILITY,
    NO_STREAM,
    NO_PLAIN_URL,
    PLAYER_ERROR,
    TIMEOUT,
    EXTRACT_FAILED
}

/**
 * ExoPlayer 재생 실패/불가 시 깨끗한 웹 폴백으로 자동 전환할지 판단하는 순수 정책.
 * - 자동 폴백은 기본 1회만 허용해 재시도 루프(앱 ↔ 웹 왕복)를 막습니다.
 * - 사용자가 직접 '웹으로 보기'를 연 뒤에는 자동 폴백을 다시 열지 않습니다.
 */
class PlayerFallbackPolicy(private val maxAutoFallbacks: Int = 1) {

    private var autoFallbacksUsed = 0
    private var webOpened = false

    /** 자동 폴백을 열어야 하면 true. 이미 한 번 했거나 웹을 연 뒤면 false. */
    fun onTrigger(trigger: FallbackTrigger): Boolean {
        if (webOpened) return false
        if (autoFallbacksUsed >= maxAutoFallbacks) return false
        autoFallbacksUsed++
        webOpened = true
        return true
    }

    /** 사용자가 '웹으로 보기' 버튼으로 직접 연 경우. */
    fun onManualWebOpened() {
        webOpened = true
    }

    /**
     * v1.42: 사용자가 '다시 시도'를 직접 누른 경우. 첫 시도와 같은 조건으로 자동 폴백 1회를 다시 엽니다.
     * (사용자가 누른 경우에만 호출하며, 자동 루프는 여전히 최대 1회입니다.)
     */
    fun onManualRetry() {
        autoFallbacksUsed = 0
        webOpened = false
    }

    val autoFallbackCount: Int get() = autoFallbacksUsed
    val webOpenedAlready: Boolean get() = webOpened
    val canAutoFallback: Boolean get() = !webOpened && autoFallbacksUsed < maxAutoFallbacks

    fun messageFor(trigger: FallbackTrigger): String = when (trigger) {
        FallbackTrigger.PLAYABILITY -> "이 영상은 앱 재생으로 열 수 없어 유튜브 앱으로 전환합니다"
        FallbackTrigger.NO_STREAM -> "재생 정보를 찾지 못해 유튜브 앱으로 전환합니다"
        FallbackTrigger.NO_PLAIN_URL -> "고화질 스트림이 막혀 유튜브 앱으로 전환합니다"
        FallbackTrigger.PLAYER_ERROR -> "재생이 막혀 유튜브 앱으로 전환합니다"
        FallbackTrigger.TIMEOUT -> "준비가 지연되어 유튜브 앱으로 전환합니다"
        FallbackTrigger.EXTRACT_FAILED -> "영상 정보를 읽지 못해 유튜브 앱으로 전환합니다"
    }

    companion object {
        /** 숨김 WebView로 재생 정보를 읽어 보는 최대 시도 횟수(www → m). */
        const val MAX_EXTRACTION_ATTEMPTS = 2

        fun hasMoreExtractionAttempts(attemptIndex: Int): Boolean =
            attemptIndex + 1 < MAX_EXTRACTION_ATTEMPTS

        /** StreamSelector 폴백 사유를 폴백 트리거로 변환. */
        fun triggerForReason(reason: String): FallbackTrigger = when (reason) {
            StreamSelector.REASON_NOT_PLAYABLE -> FallbackTrigger.PLAYABILITY
            StreamSelector.REASON_NO_STREAMING_DATA -> FallbackTrigger.NO_STREAM
            StreamSelector.REASON_NO_PLAIN_URL -> FallbackTrigger.NO_PLAIN_URL
            else -> FallbackTrigger.EXTRACT_FAILED
        }
    }
}
