package com.dsa.test05

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class TvHotspotProxyService : Service() {
    companion object {
        const val ACTION_START = "com.dsa.test05.TV_PROXY_START"
        const val ACTION_STOP = "com.dsa.test05.TV_PROXY_STOP"
        fun startService(ctx: Context) {
            val i = Intent(ctx, TvHotspotProxyService::class.java).setAction(ACTION_START)
            try { ContextCompat.startForegroundService(ctx, i) } catch (_: Exception) { try { ctx.startService(i) } catch (_: Exception) {} }
        }
        fun stopService(ctx: Context) { try { ctx.stopService(Intent(ctx, TvHotspotProxyService::class.java)) } catch (_: Exception) {} }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            TvHotspotStore(this).save(TvHotspotStore(this).load().copy(enabled = false))
            TvDlnaServer.stop()
            stopSelf(); return START_NOT_STICKY
        }
        TvHotspotProxyServer.init(applicationContext)
        val cfg = TvHotspotStore(this).load()
        PhoneNetworkProvider.applyConfig(cfg)
        TvHotspotProxyServer.start(cfg.port)
        // TV 서버가 켜져 있을 때만 가벼운 DLNA/UPnP SSDP 응답기 시작(실패해도 HTTP 서버는 정상).
        if (TvHotspotProxyServer.isRunning()) TvDlnaServer.start(applicationContext, TvHotspotProxyServer.currentPort())
        if (cfg.shareMyInternetHotspot) LocalHotspotController.stop() else LocalHotspotController.start(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel("tv_hotspot_proxy", "TV 연결 서버", NotificationManager.IMPORTANCE_LOW)
            )
        }
        try {
            val n = buildNotif(cfg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(18080, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(18080, n)
        } catch (_: Exception) {}
        if (wakeLock?.isHeld != true) {
            try {
                wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "test05:tv_proxy").apply { setReferenceCounted(false); acquire(12L * 3600_000L) }
            } catch (_: Exception) {}
        }
        return START_STICKY
    }

    override fun onDestroy() {
        TvDlnaServer.stop()
        TvHotspotProxyServer.stop(); LocalHotspotController.stop()
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null; super.onDestroy()
    }

    private fun buildNotif(cfg: TvHotspotConfig): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TvHotspotProxyService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "tv_hotspot_proxy")
            .setSmallIcon(R.drawable.ic_play_arrow)
            .setContentTitle("TV 연결 서버 (${if (cfg.shareMyInternetHotspot) "MyInternet 공유" else "단독 핫스팟"})")
            .setContentText(TvHotspotProxyServer.detectLanUrls().first())
            .setOngoing(true).setContentIntent(open).addAction(0, "중지", stop).build()
    }
}
