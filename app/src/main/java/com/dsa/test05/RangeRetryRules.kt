package com.dsa.test05

import java.net.URI
import java.util.Locale

/**
 * v1.45: PhoneRangeDataSource 재생 보조 규칙(Android 의존 없는 순수 Kotlin, JVM 단위 테스트 대상).
 *
 * - [PROBE_1M_ENABLED] = false: 첫 206 직후 백그라운드에서 같은 서명 URL 로 별도 연결을 열던
 *   [PROBE_1M] 프로브를 기본 OFF 합니다(실기기 로그에서 프로브 직후 100~200ms 안에 메인 요청 403).
 * - 다음 청크(isFirst=false) 403 재시도 사다리:
 *   같은 URL 512KB → 같은 URL 256KB → 대체 호스트(가용한 대체 URL 이 있을 때만).
 *   시도 횟수 최대 [MAX_403_ATTEMPTS]회, 누적 [MAX_403_TOTAL_MS] 상한으로
 *   무한 루프·과도한 지연을 막고, 최종 실패 시에만 ExoPlayer 로 에러를 넘깁니다.
 */
object RangeRetryRules {

    /** v1.45: [PROBE_1M] 프로브 기본 OFF. */
    const val PROBE_1M_ENABLED: Boolean = false

    /** 403 재시도 1단계 청크 크기. */
    const val RETRY_512K = 512L * 1024L

    /** 403 재시도 2단계 청크 크기(대체 호스트 단계도 이 크기 사용). */
    const val RETRY_256K = 256L * 1024L

    /** 403 재시도 시도 상한(512k · 256k · althost). */
    const val MAX_403_ATTEMPTS = 3

    /** 403 재시도 누적 소요 상한(ms). 초과하면 다음 재시도를 건너뜁니다. */
    const val MAX_403_TOTAL_MS = 8_000L

    /** 재시도 한 단계. */
    data class Step(val label: String, val chunkSize: Long, val altHost: Boolean)

    /** 한 번의 재시도 결과(시도 람다가 돌려줌). code <= 0 은 연결 오류. */
    data class AttemptResult(val ok: Boolean, val code: Int, val hostTag: String)

    /** 실제 시도 기록(로그용). */
    data class Attempt(
        val number: Int,
        val step: Step,
        val ok: Boolean,
        val code: Int,
        val hostTag: String,
        val ms: Long
    )

    /** 사다리 실행 결과. ok=false 면 winningStep=null. */
    data class Outcome(val ok: Boolean, val winningStep: Step?, val attempts: List<Attempt>)

    /** 403 재시도 단계 목록. 대체 호스트 URL 이 없으면 512KB → 256KB 두 단계만 둡니다. */
    fun plan(hasAltUrl: Boolean): List<Step> {
        val steps = ArrayList<Step>(MAX_403_ATTEMPTS)
        steps.add(Step("512k", RETRY_512K, altHost = false))
        steps.add(Step("256k", RETRY_256K, altHost = false))
        if (hasAltUrl && steps.size < MAX_403_ATTEMPTS) {
            steps.add(Step("althost", RETRY_256K, altHost = true))
        }
        return steps
    }

    /** [PROBE_1M] 프로브 실행 여부. 비활성이면 어떤 조건에서도 실행하지 않습니다. */
    fun shouldRunProbe1M(enabled: Boolean, track: String, url: String, videoId: String): Boolean {
        if (!enabled) return false
        if (track != "video") return false
        if (url.contains("/private-proxy?")) return false
        if (videoId.isBlank()) return false
        return true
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

    /**
     * 대체 호스트 URL 선택.
     * 1) 명시 대체 URL 이 있고 실패한 호스트와 다르면 그것,
     * 2) 아니면 직전까지 206 을 받던 최종 URL(리다이렉트 결과)이 실패한 호스트와 다르면 그것,
     * 3) 없으면 null.
     */
    fun pickAltUrl(explicitAltUrl: String?, lastGoodUrl: String?, failedFinalUrl: String?): String? {
        val failedHost = hostOf(failedFinalUrl)
        val explicit = explicitAltUrl?.trim().orEmpty()
        val explicitHost = hostOf(explicit)
        if (explicit.isNotEmpty() && explicitHost.isNotEmpty() && explicitHost != failedHost) return explicit
        val good = lastGoodUrl?.trim().orEmpty()
        val goodHost = hostOf(good)
        if (good.isNotEmpty() && goodHost.isNotEmpty() && goodHost != failedHost) return good
        return null
    }

    /**
     * 403 재시도 사다리를 순서대로 실행합니다.
     * - 성공(ok)하면 즉시 멈춥니다.
     * - 403 이 아닌 코드(예: 500, -2 연결 오류)가 나오면 더 시도하지 않습니다.
     * - 최대 [MAX_403_ATTEMPTS]회, 누적 [maxTotalMs] 초과 시 다음 시도를 건너뜁니다.
     */
    fun run(
        hasAltUrl: Boolean,
        maxTotalMs: Long = MAX_403_TOTAL_MS,
        clockMs: () -> Long,
        attempt: (Step) -> AttemptResult,
        onAttempt: (Attempt) -> Unit = {}
    ): Outcome {
        val steps = plan(hasAltUrl)
        val attempts = ArrayList<Attempt>(steps.size)
        val startMs = clockMs()
        for (step in steps) {
            if (attempts.size >= MAX_403_ATTEMPTS) break
            if (attempts.isNotEmpty() && clockMs() - startMs > maxTotalMs) break
            val t0 = clockMs()
            val result = attempt(step)
            val elapsed = (clockMs() - t0).coerceAtLeast(0L)
            val a = Attempt(attempts.size + 1, step, result.ok, result.code, result.hostTag, elapsed)
            attempts.add(a)
            onAttempt(a)
            if (result.ok) return Outcome(true, step, attempts)
            if (result.code != 403) break
        }
        return Outcome(false, null, attempts)
    }

    /** 재시도 시도·결과 한 줄 로그([RNG] 태그와 함께 기록). */
    fun attemptLogMessage(a: Attempt, track: String, pos: Long): String =
        "retry403 n=${a.number} step=${a.step.label} track=$track pos=$pos len=${a.step.chunkSize} " +
            "code=${a.code} host=${a.hostTag} ms=${a.ms} ok=${if (a.ok) 1 else 0}"
}
