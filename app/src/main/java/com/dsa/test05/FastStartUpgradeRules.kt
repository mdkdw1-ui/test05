package com.dsa.test05

import java.util.Locale

/**
 * v1.48: 360p 즉시 재생(fast-start) → 서버 HD(720p+) 자동 업그레이드 규칙(Android 의존 없는 순수 Kotlin).
 *
 * - TVHTML5(1순위) / MWEB(2순위)가 HTTP 200 으로 `itag=18` progressive 360p 만 줄 때 HD 미달로 버리지 않고
 *   임시 빠른 시작 후보([StreamSource.PHONE_FAST])로 채택합니다.
 * - 재생 시작과 동시에 서버 warm(720p+)을 병렬로 돌리고, 도착하면 현재 재생 위치(posMs)와 재생 의사
 *   (playWhenReady)를 그대로 보존한 채 교체합니다.
 * - 영상이 바뀌었거나(다른 영상으로 이동), 로드 세대가 달라졌거나(늦게 도착), 이미 HD 이거나,
 *   사용자가 일시정지·종료했으면 업그레이드를 무시합니다.
 * - 로그: `[PHONE_FAST]` 성공/403 폴백, `[UPGRADE] 360->720 posMs=.. ms=..` (둘 다 핵심 로그 태그).
 */
object FastStartUpgradeRules {

    /** fast-start 로 허용하는 최대 높이(360p)와 전용 progressive itag. */
    const val FAST_START_HEIGHT = 360
    const val FAST_START_ITAG = 18
    const val FAST_START_MAX_HEIGHT = 360

    /** fast-start 360p 를 허용하는 InnerTube 클라이언트(우선순위 순). */
    val FAST_START_CLIENTS = listOf("TVHTML5", "MWEB")

    const val REASON_VIDEO_CHANGED = "video_changed"
    const val REASON_STALE_GENERATION = "stale_generation"
    const val REASON_NOT_FAST_START = "not_fast_start"
    const val REASON_ENDED = "ended"
    const val REASON_PAUSED = "paused"
    const val REASON_NOT_SERVER = "not_server"
    const val REASON_BELOW_HD = "below_hd"
    const val REASON_NO_GAIN = "no_gain"

    fun isFastStartClient(clientName: String?): Boolean {
        val t = clientName?.trim()?.uppercase(Locale.ROOT) ?: return false
        return FAST_START_CLIENTS.any { it == t }
    }

    /** 360p itag=18 progressive 이고 TVHTML5/MWEB 응답일 때만 fast-start 후보로 인정합니다. */
    fun isFastStartCandidate(clientName: String?, itag: Int, height: Int, kind: String): Boolean =
        isFastStartClient(clientName) &&
            itag == FAST_START_ITAG &&
            height in 1..FAST_START_MAX_HEIGHT &&
            kind == PhoneInnerTubeResolver.KIND_PROGRESSIVE

    /** 업그레이드 판단에 필요한 현재 재생 상태. */
    data class Context(
        val videoId: String,
        val generation: Int,
        val source: StreamSource,
        val height: Int,
        /** 사용자가 재생 의사를 유지하고 있는지(pause 아님). 버퍼링 중이어도 true. */
        val playWhenReady: Boolean,
        val ended: Boolean
    )

    /** 백그라운드(SERVER warm 등)에서 도착한 업그레이드 후보. */
    data class UpgradeOffer(
        val videoId: String,
        val generation: Int,
        val targetSource: StreamSource,
        val targetHeight: Int
    )

    sealed class Decision {
        /** [posMs] 로 이동해 [keepPlaying] 의사를 유지한 채 교체합니다. */
        data class Apply(
            val posMs: Long,
            val keepPlaying: Boolean,
            val fromHeight: Int,
            val toHeight: Int,
            val elapsedMs: Long
        ) : Decision()

        data class Ignore(val reason: String) : Decision()
    }

    fun decideUpgrade(
        ctx: Context,
        offer: UpgradeOffer,
        posMs: Long,
        elapsedMs: Long
    ): Decision {
        if (ctx.videoId.isBlank() || offer.videoId.trim() != ctx.videoId.trim()) {
            return Decision.Ignore(REASON_VIDEO_CHANGED)
        }
        if (offer.generation != ctx.generation) {
            return Decision.Ignore(REASON_STALE_GENERATION)
        }
        if (ctx.source != StreamSource.PHONE_FAST) {
            return Decision.Ignore(REASON_NOT_FAST_START)
        }
        if (ctx.ended) return Decision.Ignore(REASON_ENDED)
        if (!ctx.playWhenReady) return Decision.Ignore(REASON_PAUSED)
        if (offer.targetSource != StreamSource.SERVER) {
            return Decision.Ignore(REASON_NOT_SERVER)
        }
        if (offer.targetHeight < PhoneInnerTubeResolver.MIN_HD_HEIGHT) {
            return Decision.Ignore(REASON_BELOW_HD)
        }
        if (offer.targetHeight <= ctx.height) {
            return Decision.Ignore(REASON_NO_GAIN)
        }
        return Decision.Apply(
            posMs = posMs.coerceAtLeast(0L),
            keepPlaying = ctx.playWhenReady,
            fromHeight = ctx.height,
            toHeight = offer.targetHeight,
            elapsedMs = elapsedMs.coerceAtLeast(0L)
        )
    }

    /** `[PHONE_FAST]` 360p 즉시 재생 채택 로그(영상 id·클라이언트 태그·높이·itag·ms 만). */
    fun fastStartLogMessage(videoId: String, client: String, height: Int, elapsedMs: Long): String =
        "id=${CapturedStreamRules.sanitizeVideoId(videoId)} c=${PhoneInnerTubeResolver.clientTagOf(client)} " +
            "h=$height itag=$FAST_START_ITAG ok=1 ms=${elapsedMs.coerceAtLeast(0L)}"

    /** `[PHONE_FAST]` 360p 403 폴백 로그(ok=0, code=403, route=server/web). */
    fun fastStartFailLogMessage(
        videoId: String,
        client: String,
        height: Int,
        code: Int,
        route: String,
        posMs: Long
    ): String {
        val safeRoute = route.filter { it.isLetterOrDigit() || it == '_' }.take(12).ifBlank { "none" }
        return "id=${CapturedStreamRules.sanitizeVideoId(videoId)} c=${PhoneInnerTubeResolver.clientTagOf(client)} " +
            "h=$height itag=$FAST_START_ITAG ok=0 code=$code route=$safeRoute pos=${posMs.coerceAtLeast(0L)}"
    }

    /** `[UPGRADE]` 로그 본문: `360->720 posMs=.. ms=..`. */
    fun upgradeLogMessage(fromHeight: Int, toHeight: Int, posMs: Long, elapsedMs: Long): String =
        "$fromHeight->$toHeight posMs=${posMs.coerceAtLeast(0L)} ms=${elapsedMs.coerceAtLeast(0L)}"
}
