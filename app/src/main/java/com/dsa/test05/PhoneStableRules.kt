package com.dsa.test05

/**
 * v1.46: phoneStable 보수 판정 규칙(순수 Kotlin, Android 의존 없음, JVM 단위 테스트 대상).
 *
 * 기존(v1.43~v1.45)은 `video` 트랙만 2MB 를 넘어도 phoneStable 로 보고 다음 탭부터 SERVER warm 을
 * 생략(`warm_skip_phone_stable`)했습니다. 그런데 audio 가 403 으로 막히면 다시 SERVER warm
 * (12~15초)을 기다리게 되는 문제가 있었습니다.
 *
 * v1.46 기준: 아래를 **모두** 만족해야 phoneStable(true) 이며 warm_skip 을 허용합니다.
 *  - audio 트랙이 실제로 흐른 bytes 가 있을 것(audioBytes > 0)
 *  - audio 를 포함한 전체 누적 바이트(video + audio) ≥ 2MB
 *  - 재생 READY 시각 이후 3초 이상 경과
 *  - 이번 재생에서 403 이 한 번도 없었을 것(saw403 = false)
 * 그리고 403 이 한 번이라도 나면 즉시 해제([PhoneStabilityMonitor.on403]) → 다음 탭부터 warm 다시 실행.
 */
object PhoneStableRules {

    /** audio 포함 전체 무-403 누적 임계값: 2MB. */
    const val TOTAL_BYTES = 2L * 1024L * 1024L

    /** READY 이후 무사고 유지 시간: 3초. */
    const val HOLD_AFTER_READY_MS = 3_000L

    /**
     * 순수 판정 함수.
     * @param videoBytes video(또는 progressive 단일 스트림) 누적 바이트
     * @param audioBytes audio 누적 바이트 — 0 이면 audio 가 흐르지 않은 것이므로 불허
     * @param readyAtMs 마지막 READY 시각(ms). 아직 READY 전이면 음수
     * @param nowMs 현재 시각(ms)
     * @param saw403 이번 재생에서 403 이 한 번이라도 났는지
     */
    fun judge(
        videoBytes: Long,
        audioBytes: Long,
        readyAtMs: Long,
        nowMs: Long,
        saw403: Boolean
    ): Boolean {
        if (saw403) return false
        if (videoBytes < 0L || audioBytes <= 0L) return false
        if (videoBytes + audioBytes < TOTAL_BYTES) return false
        if (readyAtMs < 0L) return false
        return nowMs - readyAtMs >= HOLD_AFTER_READY_MS
    }
}

/**
 * v1.46: PHONE 재생 1회(선택 1건) 동안 video/audio 두 DataSource 가 공유하는 phoneStable 상태.
 * - video/audio 로더 스레드에서 [onBytes]·[on403], 메인 스레드에서 [onReady]·[check] 호출.
 * - 판정이 참이 되면 1회만 [onStable] 을 호출하고 `[PHONE_STABLE]` 을 기록합니다.
 * - 403 을 만나면 [saw403] 이 되며 다시는 판정이 참이 되지 않고, [on403Release] 를 1회 통보합니다.
 */
class PhoneStabilityMonitor(
    private val videoId: String = "",
    /** true = 영상/오디오 분리(Merged). false = progressive 단일 스트림(같은 바이트를 video+audio 로 계산). */
    private val separateAudio: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onStable: () -> Unit = {},
    private val on403Release: (track: String, itag: String, pos: Long) -> Unit = { _, _, _ -> },
    private val log: (String, String) -> Unit = { tag, msg -> PlaybackDebugLog.add(tag, msg) }
) {
    private val lock = Any()
    private var videoBytes = 0L
    private var audioBytes = 0L
    private var readyAtMs = -1L
    private var saw403 = false
    private var stableNotified = false
    private var releaseNotified = false
    private var last403Track = "?"
    private var last403Itag = "?"
    private var last403Pos = 0L

    /** 트랙에서 읽은 바이트를 누적하고, 판정을 만족하면 한 번만 통보합니다. */
    fun onBytes(track: String, bytes: Long) {
        if (bytes <= 0L) return
        val fire: Pair<Boolean, String>
        synchronized(lock) {
            when (track) {
                "audio" -> audioBytes += bytes
                "progressive" -> {
                    videoBytes += bytes
                    audioBytes += bytes
                }
                else -> {
                    videoBytes += bytes
                    // progressive 단일 스트림은 audio 가 따로 없으므로 같은 바이트를 audio 포함으로 계산합니다.
                    if (!separateAudio) audioBytes += bytes
                }
            }
            fire = maybeStableLocked()
        }
        if (fire.first) {
            log("PHONE_STABLE", fire.second)
            try {
                onStable()
            } catch (_: Exception) {
            }
        }
    }

    /** READY(재생 준비 완료) 시각 기록. READY 가 다시 오면 그 시각부터 3초를 다시 셉니다. */
    fun onReady() {
        synchronized(lock) { readyAtMs = clockMs() }
    }

    /** READY 후 3초 시점 등에 호출하는 재판정. */
    fun check() {
        val fire: Pair<Boolean, String>
        synchronized(lock) { fire = maybeStableLocked() }
        if (fire.first) {
            log("PHONE_STABLE", fire.second)
            try {
                onStable()
            } catch (_: Exception) {
            }
        }
    }

    private fun maybeStableLocked(): Pair<Boolean, String> {
        if (stableNotified) return false to ""
        val now = clockMs()
        if (!PhoneStableRules.judge(videoBytes, audioBytes, readyAtMs, now, saw403)) return false to ""
        stableNotified = true
        val readyAgo = if (readyAtMs >= 0L) (now - readyAtMs).coerceAtLeast(0L) else 0L
        val msg = "track=both bytes=${videoBytes + audioBytes} video=$videoBytes audio=$audioBytes " +
            "readyAgoMs=$readyAgo saw403=0 id=${videoId.take(11)}"
        return true to msg
    }

    /** 403 관찰 → 즉시 해제(saw403). 해제 통보는 재생 1회당 1번만 보냅니다. */
    fun on403(track: String, itag: String, pos: Long) {
        val release: Boolean
        synchronized(lock) {
            saw403 = true
            stableNotified = false
            last403Track = track
            last403Itag = itag
            last403Pos = pos
            release = !releaseNotified
            releaseNotified = true
        }
        if (release) {
            try {
                on403Release(track, itag, pos)
            } catch (_: Exception) {
            }
        }
    }

    fun isStableNow(): Boolean = synchronized(lock) {
        PhoneStableRules.judge(videoBytes, audioBytes, readyAtMs, clockMs(), saw403)
    }

    fun has403(): Boolean = synchronized(lock) { saw403 }

    fun hasNotified(): Boolean = synchronized(lock) { stableNotified }

    fun videoBytes(): Long = synchronized(lock) { videoBytes }

    fun audioBytes(): Long = synchronized(lock) { audioBytes }

    fun last403Info(): Triple<String, String, Long> = synchronized(lock) {
        Triple(last403Track, last403Itag, last403Pos)
    }
}
