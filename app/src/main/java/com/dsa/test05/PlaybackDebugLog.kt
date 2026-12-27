package com.dsa.test05

import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 재생·복호화·ExoPlayer 오류를 시간순으로 저장하는 순수 Kotlin 링버퍼.
 * 쿠키·SAPISID·Authorization·원본 sig/n·전체 URL·IP 주소는 절대 기록하지 않습니다.
 *
 * v1.44:
 * - 링버퍼 140 → 600건, 한 줄 320 → 600자: 전체 내보내기(.txt 공유·전체 복사)에서 세션 로그를 덜 버립니다.
 * - [buildCoreLog]: 1,500자 이내 핵심 요약 + 핵심 이벤트만 압축한 "핵심 로그 복사"용 문자열.
 * - [exportFileName]: cacheDir/debug_logs/test05-log-<videoId>-<yyyyMMdd-HHmmss>.txt 파일명.
 * v1.46: 핵심 로그 필터에 [RNG_RESOLVE], [PHONE_RECOVER] 태그 추가(403 재해석·복구 요약).
 * v1.48: [PHONE_FAST](360p 즉시 재생·403 폴백), [UPGRADE](360->720 교체) 태그를 핵심 로그에 추가.
 */
object PlaybackDebugLog {
    private const val MAX_ENTRIES = 600
    private const val MAX_MESSAGE_LEN = 600

    /** v1.44: 채팅 붙여넣기 한도(약 2,000자) 안에 넉넉히 들어오는 핵심 로그 최대 길이. */
    const val CORE_LOG_MAX_CHARS = 1500

    /** v1.44: 핵심 로그에 우선 보존할 이벤트 태그. */
    val CORE_TAGS = listOf(
        "LOAD", "EJS", "ITUBE_EARLY", "PHONE_OK", "PHONE_FAST", "UPGRADE", "APPLY", "PREP",
        "RNG_OPEN", "RNG", "RNG_RESOLVE", "PHONE_RECOVER", "PROBE_1M",
        "PHONE_STABLE", "ROUTE", "SRV", "RETRY"
    )

    private val CORE_403_REGEX = Regex("(?<![0-9])403(?![0-9])")
    private val LINE_REGEX = Regex("""^(\d{1,2}:\d{2}:\d{2})(?:\.\d+)?\s+\[([A-Za-z0-9_\-]+)]\s?(.*)$""")
    private val VIDEO_ID_REGEX = Regex("""(?:^|\s)id=([A-Za-z0-9_\-]{1,16})(?=\s|$)""")
    private val NON_FILENAME_REGEX = Regex("""[^0-9\-]""")

    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val secretParamRegex = Regex(
        "(?i)\\b(cookie|authorization|sapisid|signature|lsig|key|token)=([^&\\s]+)"
    )

    data class LogStats(val lines: Int, val chars: Int)

    fun add(tag: String, message: String) {
        val safeTag = tag.replace(Regex("[^A-Za-z0-9_\\-]"), "").take(16).ifBlank { "LOG" }
        val safeMsg = sanitize(message).take(MAX_MESSAGE_LEN)
        val ts = synchronized(lock) {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        }
        val line = "$ts [$safeTag] $safeMsg"
        synchronized(lock) {
            while (entries.size >= MAX_ENTRIES) entries.removeFirst()
            entries.addLast(line)
        }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    /** 전체 로그(요약 + 상세 전부). 글자 수·줄 수 제한 없이 링버퍼의 모든 줄을 담습니다. */
    fun dump(summary: String, appVersion: String = ""): String {
        val lines = snapshot()
        return buildString {
            appendLine("=== 요약 ===")
            appendLine(summary.ifBlank { "진단 정보가 없습니다" })
            if (appVersion.isNotBlank()) appendLine("app=$appVersion")
            appendLine()
            appendLine("=== 상세 로그 (${lines.size}건) ===")
            if (lines.isEmpty()) {
                appendLine("(아직 기록된 로그가 없습니다)")
            } else {
                for (l in lines) appendLine(l)
            }
        }.trimEnd()
    }

    /** v1.44: 복사 토스트용 "N줄 / M자" 통계. */
    fun statsOf(text: String): LogStats {
        val t = text.trimEnd('\n')
        if (t.isEmpty()) return LogStats(0, 0)
        return LogStats(t.count { it == '\n' } + 1, t.length)
    }

    /** v1.44: 핵심 로그에 넣을 이벤트인지 판별합니다(지정 태그 + 403 + ERROR). */
    fun isCoreEvent(line: String): Boolean {
        if (line.contains("ERROR") || CORE_403_REGEX.containsMatchIn(line)) return true
        return CORE_TAGS.any { line.contains("[$it]") }
    }

    private fun isErrorLine(line: String): Boolean =
        line.contains("ERROR") || CORE_403_REGEX.containsMatchIn(line)

    private data class CoreLine(val index: Int, val ts: String, val tag: String, val message: String, val raw: String)

    private fun parseLine(index: Int, raw: String): CoreLine {
        val trimmed = raw.trim()
        val m = LINE_REGEX.matchEntire(trimmed)
        if (m != null) {
            return CoreLine(index, m.groupValues[1], m.groupValues[2], m.groupValues[3].trim(), trimmed)
        }
        return CoreLine(index, "", "", trimmed, trimmed)
    }

    private fun renderLine(l: CoreLine, maxLen: Int): String {
        val full = if (l.ts.isNotEmpty()) "${l.ts} [${l.tag}] ${l.message}".trimEnd() else l.raw
        if (full.length <= maxLen) return full
        if (maxLen <= 1) return full.take(maxLen.coerceAtLeast(0))
        return full.take(maxLen - 1).trimEnd() + "…"
    }

    /** 현재 링버퍼 기준 핵심 로그(1,500자 이내). */
    fun coreExportText(summary: String, appVersion: String = "", maxChars: Int = CORE_LOG_MAX_CHARS): String =
        buildCoreLog(summary, snapshot(), appVersion, maxChars)

    /**
     * v1.44: "핵심 로그 복사"용 압축 문자열.
     * - 요약(최대 40%)을 그대로 담고, 지정 태그([CORE_TAGS])·403·ERROR 줄만 시간순으로 압축합니다.
     * - 각 핵심 태그는 최소 1줄(403/ERROR 줄이 있으면 그 줄)을 예약해 보존합니다.
     * - 결과는 항상 [maxChars] 이하입니다.
     */
    fun buildCoreLog(
        summary: String,
        entries: List<String>,
        appVersion: String = "",
        maxChars: Int = CORE_LOG_MAX_CHARS
    ): String {
        val limit = maxChars.coerceAtLeast(240)
        val header = "=== 핵심 로그 (압축) ==="
        val rawSummary = summary.trim().ifBlank { "진단 정보가 없습니다" }
        val summaryCap = (limit * 2 / 5).coerceAtLeast(120)
        val summaryText = if (rawSummary.length > summaryCap) {
            rawSummary.take(summaryCap - 1).trimEnd() + "…"
        } else {
            rawSummary
        }
        val summaryBlock = buildString {
            append(summaryText)
            if (appVersion.isNotBlank()) append("\napp=").append(appVersion)
        }
        val cleaned = entries.map { it.trim() }.filter { it.isNotEmpty() }
        val parsed = cleaned.mapIndexed { i, s -> parseLine(i, s) }
        val core = parsed.filter { isCoreEvent(it.raw) }
        if (core.isEmpty()) {
            val none = "$header\n$summaryBlock\n\n(핵심 이벤트 없음 · 전체 ${cleaned.size}줄)"
            return if (none.length <= limit) none else none.take(limit - 1).trimEnd() + "…"
        }

        // 1) 핵심 태그별 대표 1줄(403/ERROR 줄이 있으면 그 마지막 줄, 없으면 첫 줄).
        val coverage = ArrayList<Int>()
        for (tag in CORE_TAGS) {
            val tagLines = core.filter { it.tag == tag }
            if (tagLines.isEmpty()) continue
            val best = tagLines.lastOrNull { isErrorLine(it.raw) } ?: tagLines.first()
            if (!coverage.contains(best.index)) coverage.add(best.index)
        }
        coverage.sort()

        // 2) 나머지 403/ERROR 줄(태그별 처음·마지막 최대 2줄).
        val errorExtra = LinkedHashMap<Int, Int>()
        core.filter { isErrorLine(it.raw) && !coverage.contains(it.index) }
            .groupBy { it.tag }
            .forEach { (_, group) ->
                val pick = if (group.size <= 2) group else listOf(group.first(), group.last())
                for (l in pick) if (!coverage.contains(l.index)) errorExtra.putIfAbsent(l.index, 1)
            }

        // 3) 핵심 태그의 마지막 줄(대표와 다를 때).
        val lastExtra = LinkedHashMap<Int, Int>()
        for (tag in CORE_TAGS) {
            val last = core.lastOrNull { it.tag == tag } ?: continue
            if (!coverage.contains(last.index) && !errorExtra.containsKey(last.index)) {
                lastExtra.putIfAbsent(last.index, 2)
            }
        }

        // 4) 나머지 핵심 줄.
        val restExtra = LinkedHashMap<Int, Int>()
        core.forEach {
            if (!coverage.contains(it.index) && !errorExtra.containsKey(it.index) && !lastExtra.containsKey(it.index)) {
                restExtra.putIfAbsent(it.index, 3)
            }
        }

        val footerReserve = 44
        val baseLen = header.length + 1 + summaryBlock.length + 2
        val budget = (limit - baseLen - footerReserve).coerceAtLeast(24)

        val chosen = LinkedHashMap<Int, String>()
        // 대표 줄에 예산의 3/4를 균등 배정(태그 보존 우선, 줄마다 최소 40자 ~ 최대 140자).
        val coverageBudget = budget * 3 / 4
        val perCoverage = if (coverage.isNotEmpty()) (coverageBudget / coverage.size).coerceIn(40, 140) else 0
        var used = 0
        for (idx in coverage) {
            val rendered = renderLine(parsed[idx], perCoverage.coerceAtLeast(40))
            chosen[idx] = rendered
            used += rendered.length + 1
        }

        // 남은 예산으로 403/ERROR → 마지막 줄 → 나머지 순으로 추가.
        val extras = (errorExtra.entries.map { it.key to it.value } +
            lastExtra.entries.map { it.key to it.value } +
            restExtra.entries.map { it.key to it.value })
            .sortedWith(compareBy({ it.second }, { it.first }))
        var remaining = budget - used
        val minLineLen = 30
        for ((idx, _) in extras) {
            if (remaining - 1 < minLineLen) break
            val line = parsed[idx]
            val full = renderLine(line, 140)
            val cap = minOf(full.length, remaining - 1)
            val rendered = if (full.length <= cap) full else renderLine(line, cap)
            if (rendered.length > remaining - 1) break
            chosen[idx] = rendered
            remaining -= rendered.length + 1
        }

        fun compose(map: Map<Int, String>): String = buildString {
            val ordered = map.entries.sortedBy { it.key }.map { it.value }
            append(header).append('\n').append(summaryBlock).append("\n\n")
            append(ordered.joinToString("\n"))
            if (ordered.size < core.size) {
                append("\n… 핵심 ${ordered.size}/${core.size}줄 · 전체 ${cleaned.size}줄은 .txt 공유")
            }
        }

        var out = compose(chosen)
        // 안전장치: 혹시라도 한도를 넘으면 뒤쪽 추가 줄부터 덜어 냅니다(대표 줄부터 유지).
        while (out.length > limit && chosen.size > 1) {
            val dropIdx = chosen.keys.last()
            chosen.remove(dropIdx)
            out = compose(chosen)
        }
        if (out.length > limit) out = out.take(limit - 1).trimEnd() + "…"
        return out
    }

    /** v1.44: 요약 문자열에서 영상 id 토큰만 안전하게 뽑습니다(없으면 빈 문자열). */
    fun extractVideoId(summary: String): String {
        val m = VIDEO_ID_REGEX.find(summary) ?: return ""
        return CapturedStreamRules.sanitizeVideoId(m.groupValues[1])
    }

    /** v1.44: cacheDir/debug_logs/test05-log-<videoId>-<yyyyMMdd-HHmmss>.txt 파일명. */
    fun exportFileName(videoId: String, stamp: String): String {
        val safeId = CapturedStreamRules.sanitizeVideoId(videoId).ifBlank { "unknown" }
        val safeStamp = stamp.replace(NON_FILENAME_REGEX, "").ifBlank { "00000000-000000" }
        return "test05-log-$safeId-$safeStamp.txt"
    }

    fun hostTagOf(rawUrl: String?): String {
        val u = rawUrl?.trim().orEmpty()
        if (u.isEmpty()) return "none"
        return try {
            val host = URI(u).host.orEmpty().lowercase(Locale.ROOT)
            when {
                host.endsWith(".googlevideo.com") -> "gv:" + host.substringBefore(".googlevideo.com").take(3)
                host == "googlevideo.com" -> "gv"
                host.endsWith(".c.youtube.com") -> "cy:" + host.substringBefore(".c.youtube.com").take(3)
                host.endsWith(".youtube.com") -> "yt:" + host.substringBefore(".youtube.com").take(12)
                host.isBlank() -> "none"
                else -> host.take(20)
            }
        } catch (_: Exception) {
            "bad"
        }
    }

    /** 스트림 URL에서 안전한 디버그 메타(host 분류, ipFam, itag, c, 파라미터 유무)만 추출합니다. */
    fun summarizeUrl(rawUrl: String?): String {
        val u = rawUrl?.trim().orEmpty()
        if (u.isEmpty()) return "url=empty"
        return try {
            val uri = URI(u)
            val hostTag = hostTagOf(u)
            val params = HashMap<String, String>()
            val q = uri.rawQuery.orEmpty()
            if (q.isNotEmpty()) {
                for (part in q.split('&')) {
                    val eq = part.indexOf('=')
                    if (eq <= 0) continue
                    val k = part.substring(0, eq).lowercase(Locale.ROOT)
                    if (k in setOf("itag", "c", "sp", "pot", "expire", "sig", "signature", "lsig", "n", "mime", "sabr", "ip", "ipbypass", "txp")) {
                        val v = try {
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                        } catch (_: Exception) {
                            part.substring(eq + 1)
                        }
                        params[k] = v
                    }
                }
            }
            val itag = params["itag"]?.filter { it.isDigit() }?.take(6).orEmpty().ifBlank { "?" }
            val c = params["c"]?.replace(Regex("[^A-Za-z0-9_]"), "")?.take(16).orEmpty().ifBlank { "?" }
            val hasSig = params.containsKey("sig") || params.containsKey("signature") || params.containsKey("lsig")
            val sigLen = (params["sig"] ?: params["signature"] ?: params["lsig"])?.length ?: 0
            val nLen = params["n"]?.length ?: 0
            val hasPot = !params["pot"].isNullOrBlank()
            val hasExp = !params["expire"].isNullOrBlank()
            val hasSabr = !params["sabr"].isNullOrBlank()
            val ipRaw = params["ip"].orEmpty()
            val ipFam = when {
                ipRaw.isEmpty() -> "none"
                ipRaw.contains(':') -> "v6"
                else -> "v4"
            }
            val ipBypass = params["ipbypass"].orEmpty().take(6)
            val mime = params["mime"]?.replace(Regex("[^A-Za-z0-9/\\-]"), "")?.take(16).orEmpty()
            buildString {
                append("host=$hostTag itag=$itag c=$c ipFam=$ipFam")
                if (ipBypass.isNotEmpty()) append(" ipbp=$ipBypass")
                append(" hasSig=$hasSig($sigLen) nLen=$nLen pot=$hasPot exp=$hasExp sabr=$hasSabr")
                if (mime.isNotEmpty()) append(" mime=$mime")
            }
        } catch (_: Exception) {
            "url=parse_err"
        }
    }

    private fun sanitize(raw: String): String {
        var s = raw.replace('\n', ' ').replace('\r', ' ')
        s = secretParamRegex.replace(s) { m -> "${m.groupValues[1]}=<len:${m.groupValues[2].length}>" }
        return s
    }
}
