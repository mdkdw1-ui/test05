package com.dsa.test05

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale

object TvHotspotDialog {
    fun show(activity: Activity, onChanged: (() -> Unit)? = null) {
        val store = TvHotspotStore(activity)
        val init = store.load()
        val pad = dp(activity, 18)
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(activity, 12), pad, dp(activity, 8)) }
        val swOn = MaterialSwitch(activity).apply { text = "TV 연결 서버 사용 (0.0.0.0:${init.port})"; isChecked = init.enabled; textSize = 15f }
        val swMi = MaterialSwitch(activity).apply { text = "MyInternet 켜져 있음 (핫스팟 공유)"; isChecked = init.shareMyInternetHotspot; textSize = 15f }
        val swProg = MaterialSwitch(activity).apply { text = "TV 단일 MP4 우선 (소리·싱크 안정, 기본 ON)"; isChecked = init.preferProgressiveForTv; textSize = 15f }
        val hint = TextView(activity).apply { textSize = 12f; setTextColor(Color.parseColor("#6B7280")); setPadding(0, dp(activity, 2), 0, dp(activity, 8)) }
        val box = TextView(activity).apply {
            typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#E5E7EB")); setBackgroundResource(R.drawable.bg_dialog_status)
            val bp = dp(activity, 12); setPadding(bp, bp, bp, bp); setTextIsSelectable(true)
            setLineSpacing(0f, 1.1f)
        }
        // v1.42: 경고(DLNA 꺼짐·최근 오류)를 눈에 띄게 보여 주는 한 줄
        val warn = TextView(activity).apply { textSize = 12f; setTextColor(Color.parseColor("#FCD34D")); setPadding(0, dp(activity, 6), 0, 0) }
        val guide = TextView(activity).apply { textSize = 13f; setPadding(0, dp(activity, 10), 0, 0); setLineSpacing(0f, 1.25f) }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(activity, 8), 0, 0) }
        val row2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(activity, 4), 0, 0) }
        val row3 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(activity, 4), 0, 0) }
        val btnCopy = Button(activity).apply { text = "TV 주소 복사" }
        val btnBat = Button(activity).apply { text = "배터리 제외" }
        val btnCopyM3u = Button(activity).apply { text = "M3U 주소 복사" }
        val btnCopyStatus = Button(activity).apply { text = "상태 복사" }
        val btnDlnaRestart = Button(activity).apply { text = "DLNA 다시 시작" }
        val btnSys = Button(activity).apply { text = "폰 기본 핫스팟 설정 (보조)" }
        row.addView(btnCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btnBat, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btnCopyM3u, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(btnCopyStatus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row3.addView(btnDlnaRestart, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        fun snapshot(): TvStatusSnapshot {
            val running = TvHotspotProxyServer.isRunning()
            return TvStatusSnapshot(
                running = running,
                port = TvHotspotProxyServer.currentPort(),
                lanUrls = if (running) TvHotspotProxyServer.detectLanUrls() else emptyList(),
                dlnaRunning = TvDlnaServer.isRunning(),
                dlnaError = TvDlnaServer.lastError,
                activeClients = TvHotspotProxyServer.activeCount(),
                servedMb = TvHotspotProxyServer.servedMegabytes(),
                currentTitle = TvHotspotProxyServer.currentVideoTitle(),
                lastError = TvHotspotProxyServer.lastErrorMessage(),
                shareMode = swMi.isChecked,
                preferProgressive = swProg.isChecked
            )
        }

        fun isBatOff() = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || (activity.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(activity.packageName)
        fun refresh() {
            val mi = swMi.isChecked
            hint.text = if (mi) "ON: MyInternet 핫스팟 공유(충돌 방지·권한 불필요)" else "OFF: 앱이 임시 핫스팟을 자동 켜고 이름·비번 표시"
            val s = snapshot()
            val url = TvHotspotProxyServer.detectLanUrls().first()
            val m3u = "${url}playlist.m3u"
            box.text = buildString {
                TvStatusRules.dialogLines(s, PhoneNetworkProvider.routeLabel()).forEach { appendLine(it) }
                if (!mi) {
                    appendLine("자동 핫스팟: ${LocalHotspotController.statusText}")
                    if (LocalHotspotController.ssid.isNotBlank()) appendLine("Wi-Fi 이름: ${LocalHotspotController.ssid}")
                    if (LocalHotspotController.passphrase.isNotBlank()) appendLine("비밀번호: ${LocalHotspotController.passphrase}")
                }
                append("배터리: ${if (isBatOff()) "제외됨" else "제한 가능"}")
                if (!mi && LocalHotspotController.lastError.isNotBlank()) append("\n안내: ${LocalHotspotController.lastError}")
            }
            val warnings = TvStatusRules.warnings(s) + listOfNotNull(
                (!mi && LocalHotspotController.lastError.isNotBlank()).let { if (it) LocalHotspotController.lastError else null }
            )
            warn.text = warnings.joinToString("\n") { "⚠ $it" }
            warn.visibility = if (warnings.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            val ssid = if (mi) "MyInternet 핫스팟 이름" else LocalHotspotController.ssid.ifBlank { "위 Wi-Fi 이름(핫스팟 켜진 뒤 표시)" }
            guide.text = buildString {
                appendLine("TV에서 할 일 (순서대로)")
                appendLine("1. TV 설정 > 네트워크 및 인터넷 맨 위 Wi-Fi 목록에서 [$ssid] 선택")
                appendLine("2. 비밀번호 입력 (위 비밀번호 그대로). IP 설정은 DHCP(자동), 프록시는 없음 그대로 두세요.")
                appendLine("3. IP 설정·프록시 설정·WoW·WoL은 건드리지 마세요. '이더넷 연결되지 않음'은 Wi-Fi 사용 시 정상입니다.")
                appendLine("4. 브라우저 없이: TV 기본 미디어 앱(DLNA)에서 '여행 동영상 TV' 선택 → 동영상 선택")
                appendLine("5. VLC/Kodi 등: 네트워크 스트림에 M3U 주소($m3u) 추가")
                append("6. 브라우저 폴백: TV 브라우저 주소창에 $url 입력")
            }
            btnBat.text = if (isBatOff()) "배터리 제외됨" else "배터리 제외"
            btnDlnaRestart.isEnabled = s.running
            btnDlnaRestart.alpha = if (s.running) 1f else 0.4f
        }

        val l: () -> Unit = { refresh() }
        LocalHotspotController.addListener(l)
        swMi.setOnCheckedChangeListener { _, _ -> refresh() }
        btnCopy.setOnClickListener {
            val url = TvHotspotProxyServer.detectLanUrls().first()
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("TV 주소", url))
            Toast.makeText(activity, "복사됨: $url", Toast.LENGTH_SHORT).show()
        }
        btnCopyM3u.setOnClickListener {
            val m3u = "${TvHotspotProxyServer.detectLanUrls().first()}playlist.m3u"
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("M3U 주소", m3u))
            Toast.makeText(activity, "복사됨: $m3u", Toast.LENGTH_SHORT).show()
        }
        btnCopyStatus.setOnClickListener {
            val text = TvStatusRules.copyText(snapshot(), PhoneNetworkProvider.routeLabel())
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("TV 중계 상태", text))
            Toast.makeText(activity, "TV 중계 상태를 복사했습니다", Toast.LENGTH_SHORT).show()
        }
        btnDlnaRestart.setOnClickListener {
            if (TvHotspotProxyServer.isRunning()) {
                TvDlnaServer.stop()
                TvDlnaServer.start(activity.applicationContext, TvHotspotProxyServer.currentPort())
                Toast.makeText(
                    activity,
                    if (TvDlnaServer.isRunning()) "DLNA를 다시 시작했습니다" else "DLNA 시작 실패: ${TvDlnaServer.lastError.ifBlank { "알 수 없음" }}",
                    Toast.LENGTH_SHORT
                ).show()
                refresh()
            }
        }
        btnBat.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try { activity.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:${activity.packageName}") }) }
                catch (_: Exception) { try { activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {} }
            }
        }
        btnSys.setOnClickListener {
            for (i in listOf(Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")), Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))) {
                try { activity.startActivity(i); return@setOnClickListener } catch (_: Exception) {}
            }
        }

        root.addView(swOn); root.addView(swMi); root.addView(swProg); root.addView(hint); root.addView(box); root.addView(warn); root.addView(guide); root.addView(row); root.addView(row2); root.addView(row3); root.addView(btnSys)
        refresh()
        val handler = Handler(Looper.getMainLooper())
        lateinit var ticker: Runnable
        ticker = Runnable { refresh(); handler.postDelayed(ticker, 2000) }
        val d = AlertDialog.Builder(activity).setTitle("TV 연결 서버").setView(ScrollView(activity).apply { addView(root) }).setPositiveButton("적용", null).setNegativeButton("닫기", null).create()
        d.setOnDismissListener { LocalHotspotController.removeListener(l); handler.removeCallbacks(ticker) }
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cfg = TvHotspotConfig(swOn.isChecked, swMi.isChecked, init.port, swProg.isChecked)
                store.save(cfg); PhoneNetworkProvider.applyConfig(cfg)
                if (cfg.enabled) {
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 18081)
                    }
                    if (!cfg.shareMyInternetHotspot && !LocalHotspotController.hasPermission(activity)) {
                        ActivityCompat.requestPermissions(activity, arrayOf(LocalHotspotController.requiredPermission()), 18082)
                        Toast.makeText(activity, "권한 허용 후 [적용]을 다시 눌러주세요", Toast.LENGTH_LONG).show()
                    }
                    TvHotspotProxyService.startService(activity)
                } else {
                    TvDlnaServer.stop()
                    TvHotspotProxyService.stopService(activity); TvHotspotProxyServer.stop(); LocalHotspotController.stop()
                }
                refresh(); onChanged?.invoke()
            }
        }
        d.show(); handler.postDelayed(ticker, 2000)
    }
    private fun dp(c: Context, v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics).toInt()
}
