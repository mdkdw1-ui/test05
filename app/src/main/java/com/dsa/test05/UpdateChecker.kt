package com.dsa.test05

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 자동 업데이트 설명
 * - 앱을 켤 때(12시간에 한 번) GitHub 릴리스에서 최신 버전을 확인합니다.
 * - 새 버전이 있으면 알림창으로 알려주고, "지금 업데이트"를 누르면 APK를
 *   내려받아 설치 화면을 띄웁니다. 기존 앱 위에 덮어쓰기 설치되며
 *   여행 폴더·동영상 목록 데이터는 그대로 유지됩니다.
 * - 다운로드 중에는 진행률(%)과 용량을 표시하고, 취소 버튼으로 중단할 수 있습니다.
 * - 처음 한 번은 안드로이드가 "알 수 없는 앱 설치 허용"을 물어볼 수 있습니다.
 *   허용해 주시면 다음부터는 바로 설치 화면으로 넘어갑니다.
 * - 헤더의 "업데이트 확인" 버튼으로 언제든 직접 확인할 수도 있습니다.
 */
object UpdateChecker {
    private const val RELEASES_API =
        "https://api.github.com/repos/mdkdw1-ui/test05/releases/latest"
    private const val RELEASES_PAGE =
        "https://github.com/mdkdw1-ui/test05/releases"
    private const val CHECK_INTERVAL_MS = 12L * 60 * 60 * 1000

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isDownloading = false

    private data class ReleaseInfo(
        val version: String,
        val apkUrl: String,
        val notes: String
    )

    fun currentVersion(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (_: Exception) {
        "0"
    }

    /** "1.07" 같은 버전 문자열을 숫자 단위로 비교합니다. a가 크면 양수. */
    fun compareVersions(a: String, b: String): Int = VersionUtils.compareVersions(a, b)

    fun check(activity: Activity, manual: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val prefs = activity.applicationContext.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("last_check", 0L) < CHECK_INTERVAL_MS) return
        prefs.edit().putLong("last_check", now).apply()
        if (manual) {
            Toast.makeText(activity, "업데이트 확인 중…", Toast.LENGTH_SHORT).show()
        }

        val appContext = activity.applicationContext
        executor.execute {
            val release = try {
                fetchLatestRelease()
            } catch (_: Exception) {
                null
            }
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val current = currentVersion(activity)
                when {
                    release == null -> {
                        if (manual) showCheckFailed(activity)
                    }
                    compareVersions(release.version, current) > 0 -> {
                        val dismissed = prefs.getString("dismissed_version", "")
                        if (manual || dismissed != release.version) {
                            showUpdateDialog(activity, current, release)
                        }
                    }
                    manual -> Toast.makeText(
                        appContext, "최신 버전입니다 (현재 $current)", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "test05-android")
            }
            if (conn.responseCode != 200) return null
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(raw)
            val version = root.optString("tag_name").removePrefix("v").removePrefix("V").trim()
            if (version.isBlank()) return null
            val assets = root.optJSONArray("assets")
            var apkUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        val url = asset.optString("browser_download_url")
                        if (url.startsWith("https://")) {
                            apkUrl = url
                            break
                        }
                    }
                }
            }
            if (apkUrl.isBlank()) return null
            ReleaseInfo(version, apkUrl, root.optString("body").trim())
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun showCheckFailed(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            AlertDialog.Builder(activity)
                .setTitle("업데이트 확인 실패")
                .setMessage(
                    "최신 버전을 확인하지 못했습니다. 인터넷 연결을 확인해 주세요.\n\n" +
                        "자동 업데이트는 앱을 켤 때 새 버전을 확인해 알려드리고, " +
                        "동의하시면 APK를 내려받아 설치 화면을 띄우는 방식입니다. " +
                        "기존 데이터는 덮어쓰기 설치로 그대로 유지됩니다."
                )
                .setPositiveButton("릴리스 페이지 열기") { _, _ ->
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)))
                    } catch (_: Exception) {
                        Toast.makeText(activity, "브라우저를 열 수 없습니다", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("닫기", null)
                .show()
        } catch (_: Exception) {
            Toast.makeText(activity.applicationContext, "업데이트 확인에 실패했습니다", Toast.LENGTH_LONG).show()
        }
    }

    private fun showUpdateDialog(activity: Activity, current: String, release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed) return
        val notes = release.notes.take(500)
        val message = buildString {
            append("새 버전 ${release.version}이 나왔습니다. (현재 $current)\n")
            if (notes.isNotBlank()) append("\n$notes\n")
            append(
                "\n[자동 업데이트 설명]\n" +
                    "• \"지금 업데이트\"를 누르면 새 APK를 내려받아 설치 화면이 뜹니다.\n" +
                    "• 다운로드 중 진행률이 표시되고 취소할 수 있습니다.\n" +
                    "• 기존 앱 위에 덮어쓰기 설치되어 여행 폴더·동영상 목록은 그대로 유지됩니다.\n" +
                    "• 처음 한 번은 \"알 수 없는 앱 설치 허용\"을 켜 달라는 안내가 나올 수 있습니다.\n" +
                    "• \"나중에\"를 누르면 이 버전은 다시 알리지 않습니다. 헤더의 업데이트 확인 버튼으로 언제든 다시 확인할 수 있습니다."
            )
        }
        try {
            AlertDialog.Builder(activity)
                .setTitle("⬆ 새 버전 업데이트")
                .setMessage(message)
                .setPositiveButton("지금 업데이트") { _, _ -> downloadAndInstall(activity, release) }
                .setNegativeButton("나중에") { _, _ ->
                    activity.applicationContext.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)
                        .edit().putString("dismissed_version", release.version).apply()
                }
                .show()
        } catch (_: Exception) {
            Toast.makeText(activity.applicationContext, "업데이트 안내를 표시할 수 없습니다", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showInstallPermissionDialog(activity: Activity) {
        try {
            AlertDialog.Builder(activity)
                .setTitle("설치 허용이 필요합니다")
                .setMessage(
                    "자동 업데이트로 받은 APK를 설치하려면 이 앱에 \"알 수 없는 앱 설치\" 허용이 필요합니다.\n\n" +
                        "설정 화면에서 허용한 뒤, 헤더의 \"업데이트 확인\" 버튼을 다시 눌러 주세요."
                )
                .setPositiveButton("설정 열기") { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}")
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(activity, "설정을 열 수 없습니다", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("취소", null)
                .show()
        } catch (_: Exception) {
        }
    }

    private fun downloadAndInstall(activity: Activity, release: ReleaseInfo) {
        if (isDownloading) {
            Toast.makeText(activity, "이미 업데이트를 내려받는 중입니다", Toast.LENGTH_SHORT).show()
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        if (!activity.packageManager.canRequestPackageInstalls()) {
            showInstallPermissionDialog(activity)
            return
        }

        isDownloading = true
        val appContext = activity.applicationContext
        val versionLabel = release.version
        val cancelled = AtomicBoolean(false)
        val connRef = AtomicReference<HttpURLConnection?>()

        @Suppress("DEPRECATION")
        val progress = ProgressDialog(activity).apply {
            setMessage("새 버전 $versionLabel 내려받는 중…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            progress = 0
            setCancelable(true)
            setCanceledOnTouchOutside(false)
            setButton(DialogInterface.BUTTON_NEGATIVE, "취소") { d, _ -> d.cancel() }
            setOnCancelListener {
                cancelled.set(true)
                try {
                    connRef.get()?.disconnect()
                } catch (_: Exception) {
                }
            }
            show()
        }

        executor.execute {
            var error: String? = null
            var apkFile: File? = null
            var lastPercent = -2
            var downloaded = 0L
            var totalBytes = -1L
            var sizeReported = 0L
            try {
                val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
                dir.listFiles()?.forEach { old -> if (old.isFile) old.delete() }
                val safeVersion = versionLabel.replace(Regex("[^0-9A-Za-z._-]"), "_")
                val target = File(dir, "test05-$safeVersion.apk")

                val conn = openFollowingRedirects(release.apkUrl, 15000, 30000) { connRef.set(it) }
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("다운로드 실패 (HTTP ${conn.responseCode})")
                }
                totalBytes = try {
                    conn.contentLengthLong
                } catch (_: Exception) {
                    -1L
                }
                conn.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelled.get()) throw CancellationException("취소되었습니다")
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val percent = if (totalBytes > 0) {
                                ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            } else -1
                            if (percent != lastPercent || downloaded - sizeReported > 512 * 1024) {
                                lastPercent = percent
                                sizeReported = downloaded
                                val dNow = downloaded
                                val tNow = totalBytes
                                mainHandler.post {
                                    if (progress.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                                        if (percent >= 0) {
                                            progress.progress = percent
                                            progress.setMessage(
                                                "새 버전 $versionLabel 내려받는 중… $percent% " +
                                                    "(${formatMb(dNow)} / ${formatMb(tNow)})"
                                            )
                                        } else {
                                            progress.setMessage(
                                                "새 버전 $versionLabel 내려받는 중… ${formatMb(dNow)}"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (cancelled.get()) throw CancellationException("취소되었습니다")
                if (target.length() < 100_000) throw IllegalStateException("받은 파일이 너무 작습니다")
                if (!looksLikeZip(target)) throw IllegalStateException("받은 파일이 올바른 APK가 아닙니다")
                apkFile = target
            } catch (e: Exception) {
                error = if (cancelled.get()) "취소되었습니다" else (e.message ?: "다운로드 실패")
            } finally {
                try {
                    connRef.get()?.disconnect()
                } catch (_: Exception) {
                }
            }

            mainHandler.post {
                isDownloading = false
                try {
                    if (progress.isShowing) progress.dismiss()
                } catch (_: Exception) {
                }
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (cancelled.get()) {
                    apkFile?.delete()
                    Toast.makeText(appContext, "업데이트를 취소했습니다", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val file = apkFile
                if (file == null) {
                    Toast.makeText(appContext, "업데이트 실패: $error", Toast.LENGTH_LONG).show()
                    return@post
                }
                try {
                    val uri = FileProvider.getUriForFile(
                        activity, "${activity.packageName}.fileprovider", file
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(appContext, "설치 화면을 열 수 없습니다: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** GitHub 자산 다운로드의 302/307/308 리다이렉트를 안전하게 따라갑니다. */
    private fun openFollowingRedirects(
        urlStr: String,
        connectTimeout: Int,
        readTimeout: Int,
        onOpen: (HttpURLConnection) -> Unit = {}
    ): HttpURLConnection {
        var current = URL(urlStr)
        for (hop in 0..5) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                this.connectTimeout = connectTimeout
                this.readTimeout = readTimeout
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "test05-android")
                setRequestProperty("Accept", "application/octet-stream")
            }
            onOpen(conn)
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                try {
                    conn.disconnect()
                } catch (_: Exception) {
                }
                if (location.isNullOrBlank()) throw IllegalStateException("리다이렉트 주소가 없습니다")
                current = URL(current, location)
                continue
            }
            return conn
        }
        throw IllegalStateException("리다이렉트가 너무 많습니다")
    }

    private fun looksLikeZip(file: File): Boolean = try {
        file.inputStream().use { input ->
            val head = ByteArray(2)
            input.read(head) == 2 &&
                head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        }
    } catch (_: Exception) {
        false
    }

    private fun formatMb(bytes: Long): String {
        if (bytes <= 0L) return "0.0 MB"
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
