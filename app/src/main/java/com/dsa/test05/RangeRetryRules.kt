package com.dsa.test05

import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.46: PHONE 청크 403 복구 규칙(Android 의존 없는 순수 Kotlin, JVM 단위 테스트 대상).
 *
 * `audio` 403 이 나도 SERVER warm(12~15초)을 기다리지 않고 폰 안에서 복구합니다.
 * 모든 403 은 ExoPlayer 로 넘기기 전에 내부에서 흡수하고, 최종 실패할 때만 마지막
 * `InvalidResponseCodeException` 을 ExoPlayer 로 올려 기존 SERVER 경로로 전환합니다.
 *
 * 복구 순서(한 번의 openChunk 403 에 대해):
 *  1) `retry`   — 200~400ms 백오프 + 지터 후 현재 청크 크기 그대로 1회 재시도
 *  2) `512k` → `256k` → `128k` — 현재 청크보다 작은 반토막 청크만 순서대로(중복 단계는 건너뜀)
 *  3) `resolve` — URL 재해석(InnerTube + EJS, 콜백 주입) 후 같은 pos·같은 itag/트랙의 새 URL 로 1회 시도.
 *                 재해석은 한 호출당 최대 1회([MAX_RESOLVE_PER_CALL]), 영상당 최대
 *                 [MAX_RESOLVE_PER_VIDEO]회([PhoneResolveBudget]).
 *  4) 그래도 403 이거나 재해석 URL 이 없으면 그때만 예외를 ExoPlayer 로 전달.
 *
 * 상한:
 *  - HTTP 시도 횟수 최대 [MAX_RECOVERY_ATTEMPTS]회(백오프 재시도 + 축소 + 재해석 후 시도 포함)
 *  - 시도·백오프 누적 시간 최대 [MAX_RECOVERY_TOTAL_MS] (재해석 소요 시간은 여기에 포함하지 않고
 *    별도로 잽니다 — 재해석 내부 예산은 PhoneInnerTubeResolver.TOTAL_BUDGET_MS).
 *  - UB: 원본 IP·전체 URL·서명 원문은 로그에 남기지 않습니다(호스트 토큰·새 서명 여부 0/1 만).
 */
object RangeRetryRules {

    /** v1.45: [PROBE_1M] 프로브 기본 OFF. */
    const val PROBE_1M_ENABLED: Boolean = false

    /** 2단계 청크 축소 사다리 크기. */
    const val RETRY_512K = 512L * 1024L
    const val RETRY_256K = 256L * 1024L
    const val RETRY_128K = 128L * 1024L

    /** 1단계 백오프: 기본 200ms + 지터(0~200ms) = 200~400ms. */
    const val BACKOFF_MIN_MS = 200L
    const val BACKOFF_MAX_MS = 400L
    const val BACKOFF_JITTER_SPAN_MS = BACKOFF_MAX_MS - BACKOFF_MIN_MS

    /** 한 번의 403 복구에서 HTTP 시도 상한(백오프 재시도 + 축소 3 + 재해석 후 시도 1 = 최대 5). */
    const val MAX_RECOVERY_ATTEMPTS = 6

    /** 한 번의 403 복구에서 시도·백오프 누적 시간 상한(ms). 재해석 시간은 별도. */
    const val MAX_RECOVERY_TOTAL_MS = 8_000L

    /** URL 재해석 예산: 영상당 최대 2회, 한 번의 openChunk 호출(복구 1회)당 최대 1회. */
    const val MAX_RESOLVE_PER_VIDEO = 2
    const val MAX_RESOLVE_PER_CALL = 1

    const val STEP_RETRY = "retry"
    const val STEP_RESOLVE = "resolve"

    enum class StepKind { RETRY, SHRINK, RESOLVE }

    /** 복구 한 단계. label 은 로그의 `step=` 값(retry/512k/256k/128k/resolve). */
    data class Step(val label: String, val chunkSize: Long, val kind: StepKind)

    /** 한 번의 시도 결과(시도 람다가 돌려줌). code <= 0 은 연결 오류. v1.47 err = 예외 클래스 짧은 태그. */
    data class AttemptResult(
        val ok: Boolean,
        val code: Int,
        val hostTag: String,
        val err: String = ""
    )

    /** 실제 시도 기록(로그용). */
    data class Attempt(
        val number: Int,
        val step: Step,
        val ok: Boolean,
        val code: Int,
        val hostTag: String,
        val ms: Long,
        val backoffMs: Long = 0L,
        val err: String = ""
    )

    /** 3단계 URL 재해석 요청(같은 영상·트랙·itag 의 새 URL 을 요청). */
    data class ResolveRequest(val videoId: String, val track: String, val itag: String, val pos: Long)

    /** 3단계 URL 재해석 결과. url 은 재생에만 쓰며 로그·진단에 절대 남기지 않습니다. */
    data class ResolveResult(
        val ok: Boolean,
        val url: String? = null,
        val ms: Long = 0L,
        val matchedBy: String = "none",
        val status: String = "",
        /** v1.47: 이 URL 을 재해석한 InnerTube 클라이언트(짧은 태그). */
        val client: String = ""
    )

    /** [RNG_RESOLVE] 로그용 안전 요약(URL·서명 원문 없음). */
    data class ResolveInfo(
        val ok: Boolean,
        val ms: Long,
        val newHost: Boolean,
        val newSig: Boolean,
        val matchedBy: String,
        val status: String,
        val client: String = ""
    )

    /** 복구 파이프라인 실행 결과. ok=false 면 winningStep=null. */
    data class Outcome(
        val ok: Boolean,
        val winningStep: Step?,
        val winningChunkSize: Long,
        val winningUrl: String?,
        val attempts: List<Attempt>,
        val resolve: ResolveInfo?,
        val totalMs: Long,
        val lastCode: Int
    )

    // ------------------------------------------------------------ URL 안전 헬퍼

    /**
     * v1.47: 예외의 짧은 클래스명만 로그용으로 돌려줍니다(최대 24자).
     * 메시지·URL·IP 는 절대 포함하지 않습니다: 예) SocketTimeoutException, UnknownHostException.
     */
    fun errorTagOf(e: Throwable?): String {
        if (e == null) return ""
        val raw = e.javaClass.simpleName.takeIf { it.isNotBlank() }
            ?: e.javaClass.name.substringAfterLast('.')
        val safe = raw.filter { it.isLetterOrDigit() || it == '_' }.take(24)
        return safe.ifBlank { "Unknown" }
    }

    /** URL 의 호스트(소문자). 파싱 실패·빈 값은 "". 원본 IP 는 다루지 않습니다. */
    fun hostOf(url: String?): String {
        val u = url?.trim().orEmpty()
        if (u.isEmpty()) return ""
        return try {
            URI(u).host.orEmpty().lowercase(Locale.ROOT)
        } catch (_: Exception) {
            ""
        }
    }

    /** URL 쿼리의 itag(숫자만). 없으면 "?". */
    fun itagOf(url: String?): String {
        val u = url?.trim().orEmpty()
        val q = u.substringAfter('?', "")
        if (q.isEmpty()) return "?"
        for (part in q.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).equals("itag", ignoreCase = true)) {
                val digits = part.substring(eq + 1).filter { it.isDigit() }.take(6)
                if (digits.isNotEmpty()) return digits
            }
        }
        return "?"
    }

    /** sig/signature/lsig 값(비교 전용 — 로그·진단에 절대 남기지 않음). 없으면 null. */
    internal fun sigTokenOf(url: String?): String? {
        val u = url?.trim().orEmpty()
        val q = u.substringAfter('?', "")
        if (q.isEmpty()) return null
        for (part in q.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).lowercase(Locale.ROOT)
            if (k == "sig" || k == "signature" || k == "lsig") {
                val v = part.substring(eq + 1)
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    fun hasSig(url: String?): Boolean = !sigTokenOf(url).isNullOrEmpty()

    /** 새 URL 의 서명이 기존과 다른지(기존에 없던 서명이 새로 붙었는지 포함). */
    fun isNewSig(oldUrl: String?, newUrl: String?): Boolean {
        val fresh = sigTokenOf(newUrl) ?: return false
        return fresh != sigTokenOf(oldUrl)
    }

    // ------------------------------------------------------------ 복구 계획

    /** 2단계 청크 축소 사다리: 현재 크기보다 작은 반토막 단계만(512KB → 256KB → 128KB). */
    fun planChunkShrink(currentChunkSize: Long): List<Step> {
        val out = ArrayList<Step>(3)
        val ladder = listOf(
            "512k" to RETRY_512K,
            "256k" to RETRY_256K,
            "128k" to RETRY_128K
        )
        for ((label, size) in ladder) {
            if (size < currentChunkSize) out.add(Step(label, size, StepKind.SHRINK))
        }
        return out
    }

    /** 재해석 뒤 시도할 청크 크기: 사다리의 마지막(가장 작은) 크기, 사다리가 비면 현재 크기. */
    fun lastShrinkSize(currentChunkSize: Long): Long =
        planChunkShrink(currentChunkSize).lastOrNull()?.chunkSize ?: currentChunkSize

    /** 전체 복구 단계 계획(로그·테스트용): retry → 축소 사다리 → (가능하면) resolve. */
    fun recoveryPlan(currentChunkSize: Long, canResolve: Boolean): List<Step> {
        val steps = ArrayList<Step>(5)
        steps.add(Step(STEP_RETRY, currentChunkSize, StepKind.RETRY))
        steps.addAll(planChunkShrink(currentChunkSize))
        if (canResolve) steps.add(Step(STEP_RESOLVE, lastShrinkSize(currentChunkSize), StepKind.RESOLVE))
        return steps
    }

    /** 1단계 백오프(ms) = 200 + 지터(0~200 클램프) → 200~400ms. */
    fun backoffDelayMs(jitter: Long): Long =
        BACKOFF_MIN_MS + jitter.coerceIn(0L, BACKOFF_JITTER_SPAN_MS)

    /** 기본 지터(0~200ms). 테스트에서는 주입으로 대체합니다. */
    fun defaultJitterMs(): Long =
        ThreadLocalRandom.current().nextLong(0L, BACKOFF_JITTER_SPAN_MS + 1)

    /** 기본 슬립. 테스트에서는 주입으로 대체합니다. */
    fun defaultSleep(ms: Long) {
        if (ms <= 0L) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ------------------------------------------------------------ 3단계: 새 URL 매칭

    data class ResolvedTrackUrl(val url: String, val matchedBy: String, val itag: String)

    /**
     * 재해석된 선택지에서 이번 트랙/ itag 에 이어받을 URL 을 고릅니다.
     * 1) 같은 itag 이 있으면 그것(matchedBy="itag"),
     * 2) 없으면 같은 트랙(audio→audioUrl, video→videoUrl, progressive→url)으로 대체(matchedBy="track").
     * 선택지가 WebFallback 이거나 URL 이 없으면 null.
     */
    fun pickResolvedUrl(selection: StreamSelection?, track: String, requestItag: String): ResolvedTrackUrl? {
        if (selection == null) return null
        val candidates = ArrayList<Pair<String, String>>(2)
        when (selection) {
            is StreamSelection.Merged -> {
                if (selection.videoUrl.isNotBlank()) candidates.add("video" to selection.videoUrl)
                if (selection.audioUrl.isNotBlank()) candidates.add("audio" to selection.audioUrl)
            }
            is StreamSelection.Progressive -> {
                if (selection.url.isNotBlank()) candidates.add("progressive" to selection.url)
            }
            else -> return null
        }
        val want = requestItag.trim()
        if (want.isNotEmpty() && want != "?") {
            candidates.firstOrNull { itagOf(it.second) == want }?.let {
                return ResolvedTrackUrl(it.second, "itag", itagOf(it.second))
            }
        }
        val kind = when (track) {
            "audio" -> "audio"
            "video" -> "video"
            "progressive" -> "progressive"
            else -> "video"
        }
        candidates.firstOrNull { it.first == kind }?.let {
            return ResolvedTrackUrl(it.second, "track", itagOf(it.second))
        }
        // progressive 하나뿐인 선택지면서 요청이 video 면 그 URL 로 이어받습니다.
        candidates.firstOrNull()?.let {
            return ResolvedTrackUrl(it.second, "track", itagOf(it.second))
        }
        return null
    }

    // ------------------------------------------------------------ 복구 실행

    /**
     * 403 복구 파이프라인을 실행합니다.
     * - 1단계: 지터 포함 200~400ms 백오프 후 같은 청크 크기로 1회 재시도([attempt]).
     * - 2단계: 현재 크기보다 작은 반토막 청크(512k→256k→128k)로 순서대로 재시도.
     * - 3단계: [canResolve] 가 참이면 [resolve] 를 한 번 호출해 새 URL 로 같은 pos 를 1회 시도.
     *   재해석이 실패하거나 새 URL 도 403 이면 그대로 종료합니다(최종 예외는 호출자가 ExoPlayer 로 전달).
     * - [attempt] 의 두 번째 인자는 URL 강제 지정(재해석된 새 URL)이며, 일반 단계에서는 null 입니다.
     * - 403 이 아닌 코드(500·연결 오류 등)는 더 시도하지 않고 즉시 종료합니다.
     * - 시도 횟수 [maxAttempts], 시도·백오프 누적 시간 [maxTotalMs] 상한(재해석 시간은 별도)을 지킵니다.
     */
    fun run(
        videoId: String,
        track: String,
        pos: Long,
        currentChunkSize: Long,
        currentUrl: String,
        canResolve: Boolean,
        clockMs: () -> Long,
        jitterMs: () -> Long = { defaultJitterMs() },
        sleepMs: (Long) -> Unit = { ms -> defaultSleep(ms) },
        attempt: (Step, String?) -> AttemptResult,
        resolve: (ResolveRequest) -> ResolveResult = { ResolveResult(false, status = "NO_HOOK") },
        totalResolv: () -> Int = { 0 },
        log: (String, String) -> Unit = { tag, msg -> PlaybackDebugLog.add(tag, msg) },
        maxTotalMs: Long = MAX_RECOVERY_TOTAL_MS,
        maxAttempts: Int = MAX_RECOVERY_ATTEMPTS,
        /** v1.47: 현재 URL 을 해석한 InnerTube 클라이언트 짧은 태그([PHONE_RECOVER] c=). */
        clientTag: String = ""
    ): Outcome {
        val startMs = clockMs()
        val itag = itagOf(currentUrl)
        val attempts = ArrayList<Attempt>(5)
        var lastCode = 403
        var lastStep: Step? = null
        var resolveInfo: ResolveInfo? = null
        // 재해석 소요 시간은 시도·백오프 누적 상한에서 제외합니다(별도 계측: resolvMs / Outcome.totalMs).
        var resolveSpentMs = 0L

        fun wallElapsed(): Long = (clockMs() - startMs).coerceAtLeast(0L)
        fun attemptElapsed(): Long = (wallElapsed() - resolveSpentMs).coerceAtLeast(0L)
        fun canContinue(): Boolean = attempts.size < maxAttempts && attemptElapsed() <= maxTotalMs

        fun finish(ok: Boolean, winning: Step?, winningUrl: String?): Outcome {
            val stepLabel = when {
                ok -> winning?.label ?: STEP_RETRY
                resolveInfo != null -> STEP_RESOLVE
                else -> lastStep?.label ?: "none"
            }
            val out = Outcome(
                ok = ok,
                winningStep = if (ok) winning else null,
                winningChunkSize = if (ok) (winning?.chunkSize ?: currentChunkSize) else lastShrinkSize(currentChunkSize),
                winningUrl = if (ok) winningUrl else null,
                attempts = attempts.toList(),
                resolve = resolveInfo,
                totalMs = wallElapsed(),
                lastCode = lastCode
            )
            log(
                "PHONE_RECOVER",
                recoverSummaryMessage(
                    track, itag, pos, stepLabel, ok, out.totalMs,
                    totalResolv(), resolveInfo?.ms ?: 0L,
                    (resolveInfo?.client?.ifBlank { clientTag } ?: clientTag).ifBlank { "none" }
                )
            )
            return out
        }

        fun doAttempt(step: Step, urlOverride: String?, backoffMs: Long = 0L): AttemptResult {
            val t0 = clockMs()
            val r = attempt(step, urlOverride)
            val ms = (clockMs() - t0).coerceAtLeast(0L)
            val a = Attempt(attempts.size + 1, step, r.ok, r.code, r.hostTag, ms, backoffMs, r.err)
            attempts.add(a)
            lastCode = r.code
            lastStep = step
            log("RNG", attemptLogMessage(a, track, itag, pos))
            return r
        }

        // 1단계: 백오프(200~400ms + 지터) 후 같은 청크 크기로 1회 재시도
        val retryStep = Step(STEP_RETRY, currentChunkSize, StepKind.RETRY)
        if (canContinue()) {
            val delay = backoffDelayMs(jitterMs())
            log("RNG", backoffLogMessage(track, itag, pos, currentChunkSize, delay))
            sleepMs(delay)
            val r = doAttempt(retryStep, null, delay)
            if (r.ok) return finish(true, retryStep, null)
            if (r.code != 403) return finish(false, null, null)
        }

        // 2단계: 청크 축소 사다리(현재 크기보다 작은 반토막 단계만)
        for (step in planChunkShrink(currentChunkSize)) {
            if (!canContinue()) break
            val r = doAttempt(step, null)
            if (r.ok) return finish(true, step, null)
            if (r.code != 403) return finish(false, null, null)
        }

        // 3단계: URL 재해석 폴백 — 이번 호출에서 최대 1회(예산은 호출자가 제한)
        if (canResolve && canContinue()) {
            val req = ResolveRequest(videoId, track, itag, pos)
            val t0 = clockMs()
            val res = try {
                resolve(req)
            } catch (_: Exception) {
                ResolveResult(false, ms = 0L, status = "ERR")
            }
            val resMs = if (res.ms > 0L) res.ms else (clockMs() - t0).coerceAtLeast(0L)
            resolveSpentMs += resMs.coerceAtLeast(0L)
            val newUrl = res.url?.trim().orEmpty()
            val okUrl = res.ok && newUrl.isNotEmpty()
            val newHost = okUrl && hostOf(newUrl).isNotEmpty() && hostOf(newUrl) != hostOf(currentUrl)
            val newSig = okUrl && isNewSig(currentUrl, newUrl)
            val info = ResolveInfo(
                ok = okUrl,
                ms = resMs,
                newHost = newHost,
                newSig = newSig,
                matchedBy = res.matchedBy.ifBlank { "none" },
                status = res.status.ifBlank { if (okUrl) "OK" else "FAIL" },
                client = res.client
            )
            resolveInfo = info
            log("RNG_RESOLVE", resolveLogMessage(info, track, itag))
            if (!okUrl) return finish(false, null, null)
            // 재해석 성공 → 같은 pos, 마지막 축소 크기(사다리가 없으면 현재 크기)로 새 URL 1회 시도
            val size = lastShrinkSize(currentChunkSize)
            val step = Step(STEP_RESOLVE, size, StepKind.RESOLVE)
            if (canContinue()) {
                val r = doAttempt(step, newUrl)
                if (r.ok) return finish(true, step, newUrl)
                return finish(false, null, null)
            }
            return finish(false, null, null)
        }
        return finish(false, null, null)
    }

    // ------------------------------------------------------------ 로그 문구

    /** 1단계 백오프 대기 한 줄. */
    fun backoffLogMessage(track: String, itag: String, pos: Long, len: Long, ms: Long): String =
        "backoff track=$track itag=$itag pos=$pos len=$len ms=$ms"

    /** 복구 시도 한 줄([RNG] 태그와 함께 기록). */
    fun attemptLogMessage(a: Attempt, track: String, itag: String, pos: Long): String {
        val sb = StringBuilder()
        sb.append("403recover n=").append(a.number)
            .append(" step=").append(a.step.label)
            .append(" track=").append(track)
            .append(" itag=").append(itag)
            .append(" pos=").append(pos)
            .append(" len=").append(a.step.chunkSize)
        if (a.backoffMs > 0L) sb.append(" backoffMs=").append(a.backoffMs)
        sb.append(" code=").append(a.code)
        if (a.err.isNotBlank()) sb.append(" err=").append(a.err.take(24))
        sb.append(" host=").append(a.hostTag)
            .append(" ms=").append(a.ms)
            .append(" ok=").append(if (a.ok) 1 else 0)
        return sb.toString()
    }

    /** [RNG_RESOLVE] 한 줄: 새 호스트/새 서명 여부(0/1)·소요 ms·성공 여부만. URL·서명 원문 금지. */
    fun resolveLogMessage(info: ResolveInfo, track: String, itag: String): String =
        "track=$track itag=$itag ok=${if (info.ok) 1 else 0} ms=${info.ms} " +
            "newHost=${if (info.newHost) 1 else 0} newSig=${if (info.newSig) 1 else 0} " +
            "match=${info.matchedBy.ifBlank { "none" }} status=${info.status.ifBlank { "none" }} " +
            "c=${info.client.ifBlank { "none" }}"

    /** [PHONE_RECOVER] 한 줄 요약. */
    fun recoverSummaryMessage(
        track: String,
        itag: String,
        pos: Long,
        step: String,
        ok: Boolean,
        ms: Long,
        totalResolv: Int,
        resolvMs: Long,
        clientTag: String = ""
    ): String =
        "track=$track itag=$itag pos=$pos step=$step ok=${if (ok) 1 else 0} " +
            "ms=$ms totalResolv=$totalResolv resolvMs=$resolvMs c=${clientTag.ifBlank { "none" }}"

    /** [PROBE_1M] 프로브 실행 여부. 비활성이면 어떤 조건에서도 실행하지 않습니다. */
    fun shouldRunProbe1M(enabled: Boolean, track: String, url: String, videoId: String): Boolean {
        if (!enabled) return false
        if (track != "video") return false
        if (url.contains("/private-proxy?")) return false
        if (videoId.isBlank()) return false
        return true
    }
}

/**
 * v1.46: PHONE 403 URL 재해석 예산 — 영상당 최대 [maxPerVideo]회(기본 2회).
 * 한 번의 openChunk 호출(복구 1회) 안에서는 파이프라인이 resolve 를 최대 1회만 호출합니다.
 */
class PhoneResolveBudget(private val maxPerVideo: Int = RangeRetryRules.MAX_RESOLVE_PER_VIDEO) {
    private val used = AtomicInteger(0)

    fun canResolve(): Boolean = used.get() < maxPerVideo

    /** 남은 예산이 있으면 1회 차감하고 true. 없으면 false. */
    fun consumeResolve(): Boolean {
        while (true) {
            val cur = used.get()
            if (cur >= maxPerVideo) return false
            if (used.compareAndSet(cur, cur + 1)) return true
        }
    }

    fun resolveCount(): Int = used.get()

    fun remaining(): Int = (maxPerVideo - used.get()).coerceAtLeast(0)
}

/**
 * v1.46: PHONE 403 내부 복구 훅(활동이 주입 — 순수 Kotlin 데이터).
 * [budget] 은 영상당 재해석 예산, [resolveUrl] 은 같은 영상/트랙/itag 의 새 URL 을 구하는 콜백,
 * [on403] 은 403 이 관찰될 때마다 호출(phoneStable 즉시 해제용).
 * 재해석으로 성공한 URL 은 트랙별로 [stickyUrl] 에 고정되어 같은 선택의 이후 청크·재오픈에서도
 * 새 URL 로 이어갑니다(URL 원문은 로그·진단에 남기지 않습니다).
 */
class PhoneRecoveryHooks(
    val budget: PhoneResolveBudget = PhoneResolveBudget(),
    val resolveUrl: (RangeRetryRules.ResolveRequest) -> RangeRetryRules.ResolveResult = {
        RangeRetryRules.ResolveResult(false, status = "NO_HOOK")
    },
    val on403: ((track: String, itag: String, pos: Long, stage: String) -> Unit)? = null
) {
    private val stickyUrls = ConcurrentHashMap<String, String>()
    private val stickyClients = ConcurrentHashMap<String, String>()
    /** v1.47: 이 영상에서 이미 스트림 403을 낸(재해석에서 제외할) 클라이언트 이름들. */
    private val usedClients = ConcurrentHashMap.newKeySet<String>()

    fun stickyUrl(track: String): String? = stickyUrls[track]?.takeIf { it.isNotBlank() }

    fun putStickyUrl(track: String, url: String) {
        if (url.isNotBlank()) stickyUrls[track] = url
    }

    /** v1.47: 그 트랙의 현재 URL 을 재해석한 클라이언트 태그(회전 후 RNG_OPEN 로그용). */
    fun stickyClient(track: String): String? = stickyClients[track]?.takeIf { it.isNotBlank() }

    fun putStickyClient(track: String, client: String) {
        if (client.isNotBlank()) stickyClients[track] = client
    }

    /** v1.47: 써 본 클라이언트를 기록합니다(초기 선택 + 성공한 재해석 클라이언트). */
    fun markClientUsed(client: String) {
        val c = client.trim()
        if (c.isNotEmpty()) usedClients.add(c)
    }

    /** v1.47: 재해석 시 제외할 이미 써 본 클라이언트 집합. */
    fun usedClientSet(): Set<String> = usedClients.toSet()

    fun clearStickyUrls() {
        stickyUrls.clear()
        stickyClients.clear()
        usedClients.clear()
    }
}
