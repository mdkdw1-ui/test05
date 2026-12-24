package com.dsa.test05

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

object LocalHotspotController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    @Volatile private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var starting = false
    @Volatile private var stopRequested = false
    @Volatile var ssid = ""; private set
    @Volatile var passphrase = ""; private set
    @Volatile var statusText = "꺼짐"; private set
    @Volatile var lastError = ""; private set

    fun isActive() = reservation != null
    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners.remove(l) } }
    private fun notifyChanged() {
        val copy = synchronized(listeners) { listeners.toList() }
        mainHandler.post { copy.forEach { try { it() } catch (_: Exception) {} } }
    }

    fun requiredPermission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    fun hasPermission(ctx: Context) = ContextCompat.checkSelfPermission(ctx, requiredPermission()) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            lastError = "Android 8.0 이상 필요"; statusText = "미지원"; notifyChanged(); return
        }
        if (reservation != null || starting) return
        if (!hasPermission(ctx)) {
            lastError = if (Build.VERSION.SDK_INT >= 33) "근처 기기 권한 필요" else "위치 권한 필요"
            statusText = "권한 필요"; notifyChanged(); return
        }
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        starting = true; stopRequested = false; lastError = ""; statusText = "핫스팟 켜는 중…"; notifyChanged()
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    starting = false
                    if (stopRequested) { try { res.close() } catch (_: Exception) {}; return }
                    reservation = res
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            ssid = res.softApConfiguration.ssid.orEmpty().trim('"')
                            passphrase = res.softApConfiguration.passphrase.orEmpty()
                        } else {
                            ssid = res.wifiConfiguration?.SSID.orEmpty().trim('"')
                            passphrase = res.wifiConfiguration?.preSharedKey.orEmpty().trim('"')
                        }
                    } catch (_: Exception) { ssid = ""; passphrase = "" }
                    lastError = ""; statusText = "켜짐 (자동)"
                    PlaybackDebugLog.add("AP", "local_hotspot_started")
                    notifyChanged()
                }
                override fun onStopped() {
                    starting = false; reservation = null; ssid = ""; passphrase = ""; statusText = "꺼짐"
                    PlaybackDebugLog.add("AP", "local_hotspot_stopped"); notifyChanged()
                }
                override fun onFailed(reason: Int) {
                    starting = false; reservation = null; ssid = ""; passphrase = ""; statusText = "실패"
                    lastError = when (reason) {
                        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "사용 가능 Wi-Fi 채널 없음"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "기존 핫스팟과 충돌(공유 모드 사용)"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "기기 정책상 차단"
                        else -> "실패 코드 $reason (Android 12 이하 위치 ON 확인)"
                    }
                    PlaybackDebugLog.add("AP", "local_hotspot_fail=$reason"); notifyChanged()
                }
            }, mainHandler)
        } catch (e: Exception) {
            starting = false; lastError = "시작 오류: ${e.javaClass.simpleName}"; statusText = "실패"; notifyChanged()
        }
    }

    fun stop() {
        stopRequested = true; starting = false
        val r = reservation; reservation = null; ssid = ""; passphrase = ""; statusText = "꺼짐"
        if (r != null) { try { r.close() } catch (_: Exception) {}; PlaybackDebugLog.add("AP", "local_hotspot_closed") }
        notifyChanged()
    }
}
