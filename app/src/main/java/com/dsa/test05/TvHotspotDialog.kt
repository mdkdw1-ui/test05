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
        val hint = TextView(activity).apply { textSize = 12f; setTextColor(Color.parseColor("#6B7280")); setPadding(0, dp(activity, 2), 0, dp(activity, 8)) }
        val box = TextView(activity).apply {
            typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#E5E7EB")); setBackgroundColor(Color.parseColor("#111827"))
            val bp = dp(activity, 12); setPadding(bp, bp, bp, bp); setTextIsSelectable(true)
        }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(activity, 8), 0, 0) }
        val btnCopy = Button(activity).apply { text = "TV 주소 복사" }
        val btnBat = Button(activity).apply { text = "배터리 제외" }
        val btnSys = Button(activity).apply { text = "폰 기본 핫스팟 설정 (보조)" }
        row.addView(btnCopy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btnBat, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        fun isBatOff() = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || (activity.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(activity.packageName)
        fun refresh() {
            val mi = swMi.isChecked
            hint.text = if (mi) "ON: MyInternet 핫스팟 공유(충돌 방지·권한 불필요)" else "OFF: 앱이 임시 핫스팟을 자동 켜고 이름·비번 표시"
            val url = TvHotspotProxyServer.detectLanUrls().first()
            val mb = String.format(Locale.US, "%.1f", TvHotspotProxyServer.servedMegabytes())
            box.text = buildString {
                appendLine("서버: ${if (TvHotspotProxyServer.isRunning()) "실행 중 (0.0.0.0:${TvHotspotProxyServer.currentPort()})" else "꺼짐"}")
                appendLine("경로: ${PhoneNetworkProvider.routeLabel()}")
                if (mi) appendLine("모드: MyInternet 공유")
                else {
                    appendLine("자동 핫스팟: ${LocalHotspotController.statusText}")
                    if (LocalHotspotController.ssid.isNotBlank()) appendLine("Wi-Fi 이름: ${LocalHotspotController.ssid}")
                    if (LocalHotspotController.passphrase.isNotBlank()) appendLine("비밀번호: ${LocalHotspotController.passphrase}")
                }
                appendLine("TV 주소: $url")
                appendLine("연결: ${TvHotspotProxyServer.activeCount()} · 전송: ${mb}MB · 배터리: ${if (isBatOff()) "제외됨" else "제한 가능"}")
                append("현재 영상: ${TvHotspotProxyServer.currentVideoTitle().ifBlank { "없음" }}")
                if (!mi && LocalHotspotController.lastError.isNotBlank()) append("\n안내: ${LocalHotspotController.lastError}")
                if (TvHotspotProxyServer.lastErrorMessage().isNotBlank()) append("\n오류: ${TvHotspotProxyServer.lastErrorMessage()}")
            }
            btnBat.text = if (isBatOff()) "배터리 제외됨" else "배터리 제외"
        }

        val l: () -> Unit = { refresh() }
        LocalHotspotController.addListener(l)
        swMi.setOnCheckedChangeListener { _, _ -> refresh() }
        btnCopy.setOnClickListener {
            val url = TvHotspotProxyServer.detectLanUrls().first()
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("TV 주소", url))
            Toast.makeText(activity, "복사됨: $url", Toast.LENGTH_SHORT).show()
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

        root.addView(swOn); root.addView(swMi); root.addView(hint); root.addView(box); root.addView(row); root.addView(btnSys)
        refresh()
        val d = AlertDialog.Builder(activity).setTitle("TV 연결 서버").setView(ScrollView(activity).apply { addView(root) }).setPositiveButton("적용", null).setNegativeButton("닫기", null).create()
        d.setOnDismissListener { LocalHotspotController.removeListener(l) }
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cfg = TvHotspotConfig(swOn.isChecked, swMi.isChecked, init.port)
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
                    TvHotspotProxyService.stopService(activity); TvHotspotProxyServer.stop(); LocalHotspotController.stop()
                }
                refresh(); onChanged?.invoke()
            }
        }
        d.show()
    }
    private fun dp(c: Context, v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics).toInt()
}
