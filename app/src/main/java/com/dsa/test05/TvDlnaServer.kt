package com.dsa.test05

import android.content.Context
import android.net.wifi.WifiManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.41 가벼운 DLNA/UPnP MediaServer SSDP 응답기(단일 UDP 멀티캐스트 소켓).
 *
 * - TV 가 보내는 `M-SEARCH ssdp:discover` 에 유니캐스트로 응답하고, 시작 시 `NOTIFY ssdp:alive`,
 *   종료 시 `ssdp:byebye` 를 보냅니다. XML·SOAP·미디어는 기존 [TvHotspotProxyServer] HTTP 포트가 처리합니다.
 * - TV 서버(서비스)가 켜져 있을 때만 시작하고, 끄면 소켓·멀티캐스트 락을 정리합니다.
 * - 실패해도 예외를 밖으로 던지지 않습니다(실패해도 기존 HTTP 브라우저/VLC 재생은 정상 동작).
 * - 외부 라이브러리 없이 표준 `MulticastSocket`/`DatagramSocket` 만 사용합니다.
 */
object TvDlnaServer {
    private const val BOOT_ID = 1
    private val running = AtomicBoolean(false)
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var receiveThread: Thread? = null
    @Volatile private var baseUrl = ""
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile var lastError = ""
        private set

    fun isRunning() = running.get()
    fun currentLocation(): String = if (baseUrl.isBlank()) "" else TvMediaRules.deviceXmlUrl(baseUrl)
    fun currentBaseUrl(): String = baseUrl

    @Synchronized
    fun start(ctx: Context, httpPort: Int) {
        if (running.get()) return
        lastError = ""
        val ip = TvHotspotProxyServer.primaryLanIp() ?: run {
            lastError = "LAN IP 없음"
            PlaybackDebugLog.add("DLNA", "ssdp_skip=no_lan_ip")
            return
        }
        val base = "http://$ip:$httpPort"
        try {
            try {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wm?.createMulticastLock("test05-dlna")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {}
            val ms = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(TvMediaRules.SSDP_PORT))
            }
            try {
                val nif = NetworkInterface.getByInetAddress(InetAddress.getByName(ip))
                val group = InetAddress.getByName(TvMediaRules.SSDP_GROUP)
                val addr = InetSocketAddress(group, TvMediaRules.SSDP_PORT)
                if (nif != null) ms.joinGroup(addr, nif) else ms.joinGroup(group)
            } catch (_: Exception) {}
            socket = ms
            baseUrl = base
            running.set(true)
            receiveThread = Thread({ receiveLoop(ms) }, "tv-dlna-ssdp").apply {
                isDaemon = true
                start()
            }
            Thread({ sendNotifyAll(ms, true) }, "tv-dlna-notify").apply {
                isDaemon = true
                start()
            }
            PlaybackDebugLog.add("DLNA", "ssdp started port=${TvMediaRules.SSDP_PORT}")
        } catch (e: Exception) {
            lastError = "SSDP 시작 실패: ${e.javaClass.simpleName}"
            PlaybackDebugLog.add("DLNA", "ssdp_fail=${e.javaClass.simpleName}")
            cleanup()
        }
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        val ms = socket
        if (wasRunning && ms != null && baseUrl.isNotBlank()) {
            try { sendNotifyAll(ms, false) } catch (_: Exception) {}
        }
        cleanup()
        if (wasRunning) PlaybackDebugLog.add("DLNA", "ssdp stopped")
    }

    private fun cleanup() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        try { receiveThread?.interrupt() } catch (_: Exception) {}
        receiveThread = null
        try { multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null
        baseUrl = ""
    }

    private fun receiveLoop(ms: MulticastSocket) {
        val buf = ByteArray(4096)
        while (running.get() && !ms.isClosed) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                ms.receive(pkt)
                val text = String(pkt.data, pkt.offset, pkt.length, Charsets.ISO_8859_1)
                val replies = TvMediaRules.ssdpSearchResponses(text, baseUrl, BOOT_ID)
                if (replies.isNotEmpty()) {
                    val addr = pkt.address
                    val prt = pkt.port
                    for (reply in replies) {
                        val data = reply.toByteArray(Charsets.ISO_8859_1)
                        try { ms.send(DatagramPacket(data, data.size, addr, prt)) } catch (_: Exception) {}
                    }
                    PlaybackDebugLog.add("DLNA", "msearch reply=${replies.size}")
                }
            } catch (_: IOException) {
                if (!running.get() || ms.isClosed) break
            } catch (_: Exception) {
            }
        }
    }

    private fun sendNotifyAll(ms: MulticastSocket, alive: Boolean) {
        val group = InetAddress.getByName(TvMediaRules.SSDP_GROUP)
        val targets = TvMediaRules.ssdpTargets()
        // UDP 유실 대비 살아있음 알림은 두 번 보냅니다(byebye 는 한 번).
        val rounds = if (alive) 2 else 1
        for (round in 0 until rounds) {
            for (target in targets) {
                try {
                    val msg = TvMediaRules.ssdpNotify(alive, target, baseUrl, BOOT_ID)
                    val data = msg.toByteArray(Charsets.ISO_8859_1)
                    ms.send(DatagramPacket(data, data.size, group, TvMediaRules.SSDP_PORT))
                } catch (_: Exception) {}
            }
            if (alive && round == 0) {
                try { Thread.sleep(300) } catch (_: InterruptedException) { return }
            }
        }
    }
}
