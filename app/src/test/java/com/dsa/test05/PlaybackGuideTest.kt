package com.dsa.test05

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackGuideTest {

    @Test
    fun extractsHttpCodeFromErrorTokens() {
        assertEquals(403, PlaybackFailureGuide.extractHttpCode("ERROR_CODE_IO_BAD_HTTP_STATUS_403"))
        assertEquals(403, PlaybackFailureGuide.extractHttpCode("PLAYER_ERROR_403"))
        assertEquals(404, PlaybackFailureGuide.extractHttpCode("HTTP 404"))
        assertEquals(0, PlaybackFailureGuide.extractHttpCode(""))
        assertEquals(0, PlaybackFailureGuide.extractHttpCode("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertEquals(0, PlaybackFailureGuide.extractHttpCode("ERR 999"))
    }

    @Test
    fun okStatusIsHealthyWithBlankHint() {
        val g = PlaybackFailureGuide.explain(status = "OK", error = "")
        assertTrue(g.isHealthy)
        assertEquals("", g.hintLine())
        // error 가 남아 있어도 OK 가 우선합니다.
        assertTrue(PlaybackFailureGuide.explain(status = "ok", error = "403").isHealthy)
    }

    @Test
    fun http403SuggestsRetryWithNewUrl() {
        val g = PlaybackFailureGuide.explain(status = "PLAYER_ERROR", error = "ERROR_CODE_IO_BAD_HTTP_STATUS_403")
        assertFalse(g.isHealthy)
        assertTrue(g.title.contains("403"))
        assertTrue(g.canRetry)
        assertTrue(g.action.contains("다시 시도"))
        assertTrue(g.hintLine().contains("원인:"))
        assertTrue(g.hintLine().contains("조치:"))
    }

    @Test
    fun http401AsksForYoutubeLogin() {
        val g = PlaybackFailureGuide.explain(error = "PLAYER_ERROR_401")
        assertTrue(g.title.contains("로그인"))
        assertTrue(g.canRetry)
        assertTrue(g.action.contains("유튜브 로그인"))
    }

    @Test
    fun http404And410AreNotRetryable() {
        val g404 = PlaybackFailureGuide.explain(error = "PLAYER_ERROR_404")
        assertFalse(g404.canRetry)
        assertTrue(g404.title.contains("찾을 수 없어요"))
        val g410 = PlaybackFailureGuide.explain(error = "410")
        assertFalse(g410.canRetry)
        assertTrue(g410.cause.contains("만료"))
    }

    @Test
    fun rateLimitAndServerErrorsRecommendWaiting() {
        val g429 = PlaybackFailureGuide.explain(error = "ERROR_429")
        assertTrue(g429.title.contains("429"))
        assertTrue(g429.canRetry)
        val g503 = PlaybackFailureGuide.explain(error = "HTTP_503")
        assertTrue(g503.title.contains("503"))
        assertTrue(g503.canRetry)
    }

    @Test
    fun noCookieStatusAsksToLoginAgain() {
        val g = PlaybackFailureGuide.explain(status = "NO_COOKIE")
        assertTrue(g.title.contains("로그인"))
        assertFalse(g.canRetry)
    }

    @Test
    fun decoderProblemsSuggestChangingQualityOrWeb() {
        val g = PlaybackFailureGuide.explain(error = "ERROR_CODE_DECODING_FAILED")
        assertTrue(g.title.contains("재생할 수 없어요"))
        assertFalse(g.canRetry)
        assertTrue(g.action.contains("화질"))
    }

    @Test
    fun timeoutsMentionNetworkAndServer() {
        val plain = PlaybackFailureGuide.explain(status = "TIMEOUT", phoneIT = "TIMEOUT_4500ms")
        assertTrue(plain.title.contains("느려요"))
        assertTrue(plain.canRetry)
        val server = PlaybackFailureGuide.explain(error = "YTDLP_TIMED_OUT")
        assertTrue(server.cause.contains("yt-dlp"))
    }

    @Test
    fun ytdlpFailurePointsToServerSettings() {
        val g = PlaybackFailureGuide.explain(error = "YTDLP_ERROR")
        assertTrue(g.title.contains("서버"))
        assertTrue(g.canRetry)
        assertTrue(g.action.contains("서버 설정"))
    }

    @Test
    fun noPlainUrlAndPlayabilityGuides() {
        val locked = PlaybackFailureGuide.explain(status = "NO_PLAIN_URL")
        assertTrue(locked.title.contains("고화질"))
        assertTrue(locked.canRetry)
        val play = PlaybackFailureGuide.explain(status = "PLAYABILITY")
        assertTrue(play.title.contains("앱 밖"))
        assertFalse(play.canRetry)
        val notPlayable = PlaybackFailureGuide.explain(status = "NOT_PLAYABLE")
        assertTrue(notPlayable.title.contains("앱 밖"))
    }

    @Test
    fun extractionFailuresSuggestRetryOrWeb() {
        for (st in listOf("NO_STREAM", "EXTRACT_FAILED", "EXTRACT_TIMEOUT")) {
            val g = PlaybackFailureGuide.explain(status = st)
            assertTrue(st, g.title.contains("읽지 못했어요"))
            assertTrue(st, g.canRetry)
            assertTrue(st, g.action.contains("웹으로 보기"))
        }
    }

    @Test
    fun genericPlayerErrorChangesTitleWhenAutoFallbackUsed() {
        val first = PlaybackFailureGuide.explain(status = "PLAYER_ERROR", autoFallbackUsed = false)
        assertTrue(first.title.contains("재생 중 문제"))
        val after = PlaybackFailureGuide.explain(status = "PLAYER_ERROR", autoFallbackUsed = true)
        assertTrue(after.title.contains("웹으로 넘어갔어요"))
        assertTrue(first.canRetry)
    }

    @Test
    fun unknownFailureStillReturnsSafeDefault() {
        val g = PlaybackFailureGuide.explain(status = "SOMETHING_NEW", error = "")
        assertFalse(g.isHealthy)
        assertTrue(g.title.contains("준비하지 못했어요"))
        assertTrue(g.canRetry)
        assertTrue(g.hintLine().isNotBlank())
    }

    @Test
    fun explainDiagnosticsUsesDiagnosticsFields() {
        val d = PlaybackDiagnostics(status = "PLAYER_ERROR", error = "ERROR_CODE_IO_BAD_HTTP_STATUS_403", stage = "0")
        val g = PlaybackFailureGuide.explainDiagnostics(d)
        assertTrue(g.title.contains("403"))
        val ok = PlaybackDiagnostics(status = "OK", stage = "-1", phoneIT = "OK_1080p_480ms")
        assertTrue(PlaybackFailureGuide.explainDiagnostics(ok).isHealthy)
    }

    @Test
    fun checklistAdaptsToServerAndLoginState() {
        val full = PlaybackFailureGuide.checklist(hasServer = true, loggedIn = false)
        assertTrue(full.any { it.contains("로그인") })
        assertTrue(full.any { it.contains("서버 설정") })
        val minimal = PlaybackFailureGuide.checklist(hasServer = false, loggedIn = true)
        assertFalse(minimal.any { it.contains("로그인") })
        assertFalse(minimal.any { it.contains("서버 설정") })
    }

    @Test
    fun manualRetryReopensFallbackPolicyOnce() {
        val p = PlayerFallbackPolicy()
        assertTrue(p.onTrigger(FallbackTrigger.PLAYER_ERROR))
        assertFalse(p.onTrigger(FallbackTrigger.PLAYER_ERROR))
        p.onManualRetry()
        assertTrue(p.canAutoFallback)
        assertTrue(p.onTrigger(FallbackTrigger.PLAYER_ERROR))
        assertFalse(p.onTrigger(FallbackTrigger.PLAYER_ERROR))
    }

    @Test
    fun manualWebStillBlocksAutoFallbackAfterRetry() {
        val p = PlayerFallbackPolicy()
        p.onManualRetry()
        p.onManualWebOpened()
        assertFalse(p.onTrigger(FallbackTrigger.PLAYER_ERROR))
    }
}
