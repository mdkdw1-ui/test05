package com.dsa.test05

import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 재생·복호화·ExoPlayer 오류를 시간순으로 저장하는 순수 Kotlin 링버퍼.
 * 쿠키·SAPISID·Authorization·원본 sig/n·전체 URL·IP 주소는 절대 기록하지 않습니다.
 */
object PlaybackDebugLog {
    private const val MAX_ENTRIES = 140
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val secretParamRegex = Regex(
        "(?i)\\b(cookie|authorization|sapisid|signature|lsig|key|token)=([^&\\s]+)"
    )

    fun add(tag: String, message: String) {
        val safeTag = tag.replace(Regex("[^A-Za-z0-9_\\-]"), "").take(16).ifBlank { "LOG" }
        val safeMsg = sanitize(message).take(320)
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
