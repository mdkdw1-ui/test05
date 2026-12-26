package com.dsa.test05

import java.util.Locale

/**
 * v1.42: 재생 실패를 사용자 말로 풀어 주는 순수 규칙.
 *
 * - ExoPlayer 오류 코드·HTTP 코드·단계(status/phoneIT) 토큰만 보고 "무엇이 문제였는지 / 지금 무엇을 하면 되는지"를
 *   한두 줄로 안내합니다. 스트림 URL·쿠키·토큰은 입력에 넣지 않습니다(진단 토큰만).
 * - Android 의존성이 없어 JVM 단위 테스트로 검증합니다.
 */
object PlaybackFailureGuide {

    data class Guide(
        /** 짧은 제목(정상이면 빈 문자열). */
        val title: String,
        /** 왜 그런지(근거가 되는 오류/상태 토큰 기반). */
        val cause: String,
        /** 지금 누르면 좋은 다음 행동. */
        val action: String,
        /** 앱 안에서 "다시 시도"가 의미가 있는지. */
        val canRetry: Boolean
    ) {
        val isHealthy: Boolean get() = title.isEmpty()

        /** 진단 창·안내 오버레이에 그대로 넣을 두 줄 요약. */
        fun hintLine(): String = buildString {
            if (cause.isNotBlank()) append("원인: ").append(cause)
            if (action.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append("조치: ").append(action)
            }
        }
    }

    private val HTTP_CODE_RE = Regex("""(?:^|[^0-9])([45][0-9]{2})(?:$|[^0-9])""")

    /** 오류 토큰에서 4xx/5xx HTTP 코드를 뽑습니다. 없으면 0. */
    fun extractHttpCode(error: String): Int {
        val m = HTTP_CODE_RE.find(error.trim().uppercase(Locale.ROOT)) ?: return 0
        val code = m.groupValues[1].toIntOrNull() ?: return 0
        return if (code in 400..599) code else 0
    }

    fun explain(
        status: String = "",
        error: String = "",
        stage: String = "",
        phoneIT: String = "",
        autoFallbackUsed: Boolean = false
    ): Guide {
        val st = status.trim().uppercase(Locale.ROOT)
        val er = error.trim().uppercase(Locale.ROOT)
        // 정상 재생(READY) 상태 — error 가 남아 있어도 OK 가 우선합니다.
        if (st == "OK") return Guide("", "", "", false)

        val http = extractHttpCode(er)
        when (http) {
            403 -> return Guide(
                title = "스트림 주소가 막혔어요 (403)",
                cause = "유튜브가 주소를 거절했습니다. 주소가 오래됐거나 다른 네트워크에서 요청될 때 생깁니다.",
                action = "다시 시도를 누르면 새 주소를 받아 재생합니다. 계속 막히면 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
            401 -> return Guide(
                title = "로그인이 필요한 영상이에요 (401)",
                cause = "비공개 영상은 유튜브 로그인 쿠키가 있어야 재생됩니다.",
                action = "메인에서 유튜브 로그인을 한 뒤 내 동영상 목록을 한 번 열어 주세요. 그다음 다시 시도하세요.",
                canRetry = true
            )
            404, 410 -> return Guide(
                title = "영상 주소를 찾을 수 없어요 ($http)",
                cause = "영상이 삭제됐거나 비공개로 바뀌었거나, 주소가 만료됐습니다.",
                action = "웹으로 보기에서 로그인 상태와 영상 공개 범위를 확인해 주세요.",
                canRetry = false
            )
            429 -> return Guide(
                title = "요청이 잠시 제한됐어요 (429)",
                cause = "유튜브가 짧은 시간에 요청이 많다고 판단했습니다.",
                action = "1~2분 뒤 다시 시도를 누르거나, 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
            in 500..599 -> return Guide(
                title = "유튜브 응답이 불안정해요 ($http)",
                cause = "유튜브 서버가 잠시 오류를 냈습니다.",
                action = "잠시 뒤 다시 시도하거나 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
        }

        val token = "$st $er"
        if (token.contains("NO_COOKIE") || token.contains("NO_LOGIN") || token.contains("LOGIN_REQUIRED")) {
            return Guide(
                title = "유튜브 로그인이 필요해요",
                cause = "앱에 저장된 로그인 쿠키가 없거나 만료됐습니다.",
                action = "메인에서 유튜브 로그인을 한 뒤 내 동영상 목록을 한 번 열어 주세요.",
                canRetry = false
            )
        }
        if (token.contains("DECODER") || token.contains("DECODING") || token.contains("PARSING_CONTAINER") ||
            token.contains("UNSUPPORTED")
        ) {
            return Guide(
                title = "기기에서 이 화질을 재생할 수 없어요",
                cause = "선택한 화질의 코덱을 이 폰 디코더가 지원하지 않습니다.",
                action = "화질 버튼에서 다른 화질을 고르거나 웹으로 보기를 눌러 주세요.",
                canRetry = false
            )
        }
        if ((token.contains("TIMEOUT") || token.contains("TIMED_OUT") || token.contains("TIMEDOUT")) &&
            !token.contains("EXTRACT")
        ) {
            return Guide(
                title = "응답이 너무 느려요",
                cause = if (token.contains("YTDLP")) "서버(yt-dlp)가 제한 시간 안에 주소를 받지 못했습니다."
                else "네트워크나 스트림 준비가 제한 시간 안에 끝나지 않았습니다.",
                action = "Wi-Fi/핫스팟 연결을 확인하고 다시 시도하세요. 서버 오류면 서버 설정의 연결 테스트를 확인해 주세요.",
                canRetry = true
            )
        }
        if (token.contains("YTDLP")) {
            return Guide(
                title = "서버(yt-dlp)에서 주소를 받지 못했어요",
                cause = "서버 주소·토큰이 바뀌었거나 서버에서 유튜브 요청이 막혔습니다.",
                action = "서버 설정에서 연결 테스트를 확인하고, 다시 시도하거나 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
        }
        if (token.contains("NO_PLAIN_URL")) {
            return Guide(
                title = "고화질 스트림이 잠겨 있어요",
                cause = "유튜브가 HD 주소를 암호화해 앱이 바로 쓸 수 없습니다.",
                action = "다시 시도하거나 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
        }
        if (token.contains("PLAYABILITY") || token.contains("NOT_PLAYABLE")) {
            return Guide(
                title = "이 영상은 앱 밖에서만 열 수 있어요",
                cause = "유튜브가 이 영상의 앱 내 재생을 허용하지 않습니다.",
                action = "웹으로 보기 또는 유튜브 앱으로 열기를 눌러 주세요.",
                canRetry = false
            )
        }
        if (token.contains("NO_STREAM") || token.contains("EXTRACT_FAILED") || token.contains("EXTRACT_TIMEOUT") ||
            token.contains("CAPTURE")
        ) {
            return Guide(
                title = "영상 정보를 읽지 못했어요",
                cause = "로그인 상태나 페이지 구조 때문에 재생 정보를 찾지 못했습니다.",
                action = "다시 시도하거나 웹으로 보기를 눌러 주세요. 웹은 깨끗한 유튜브 화면에서 재생됩니다.",
                canRetry = true
            )
        }
        if (st == "PLAYER_ERROR" || token.contains("ERROR_CODE")) {
            return Guide(
                title = if (autoFallbackUsed) "앱 재생이 막혀 웹으로 넘어갔어요" else "재생 중 문제가 생겼어요",
                cause = "스트림 주소 만료·네트워크 끊김·코덱 문제 중 하나일 수 있습니다.",
                action = "다시 시도를 누르면 새 스트림으로 한 번 더 시도합니다. 안 되면 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
        }
        if (st == "TIMEOUT") {
            return Guide(
                title = "준비가 오래 걸려요",
                cause = "단계: ${stage.ifBlank { "?" }} · 폰 직접 인증 ${phoneIT.ifBlank { "none" }}",
                action = "다시 시도하거나 웹으로 보기를 눌러 주세요.",
                canRetry = true
            )
        }
        return Guide(
            title = "재생을 준비하지 못했어요",
            cause = "원인 토큰: ${(er.ifBlank { st }).ifBlank { "없음" }.take(120)}",
            action = "다시 시도를 누르거나 웹으로 보기를 눌러 주세요.",
            canRetry = true
        )
    }

    fun explainDiagnostics(d: PlaybackDiagnostics, autoFallbackUsed: Boolean = false): Guide =
        explain(
            status = d.status,
            error = d.error,
            stage = d.stage,
            phoneIT = d.phoneIT,
            autoFallbackUsed = autoFallbackUsed
        )

    /** 지금 상황에서 점검할 순서(짧은 체크리스트). */
    fun checklist(hasServer: Boolean, loggedIn: Boolean): List<String> = buildList {
        add("Wi-Fi/핫스팟 연결 확인")
        if (!loggedIn) add("유튜브 로그인 후 내 동영상 목록 다시 열기")
        add("다시 시도 → 안 되면 웹으로 보기")
        if (hasServer) add("서버 설정에서 연결 테스트")
    }
}
