package com.dsa.test05

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.URL

object PhoneNetworkProvider {
    @Volatile private var appContext: Context? = null
    @Volatile private var config = TvHotspotConfig()
    @Volatile private var cellularNetwork: Network? = null
    private var registered = false
    private val lock = Any()

    private val cb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { cellularNetwork = network; PlaybackDebugLog.add("NET", "cellular=OK") }
        override fun onLost(network: Network) { if (cellularNetwork == network) cellularNetwork = null; PlaybackDebugLog.add("NET", "cellular=LOST") }
    }

    fun init(context: Context) { appContext = context.applicationContext; applyConfig(TvHotspotStore(context).load()) }
    fun currentConfig() = config
    fun applyConfig(newCfg: TvHotspotConfig) { config = newCfg; requestCellular() }
    fun routeLabel() = if (cellularNetwork != null) "LTE/5G 직결" else "기본 네트워크"

    fun openHttpConnection(url: URL): HttpURLConnection {
        val cell = cellularNetwork
        if (cell != null) return try { cell.openConnection(url) as HttpURLConnection } catch (_: Exception) { url.openConnection() as HttpURLConnection }
        return url.openConnection() as HttpURLConnection
    }

    private fun requestCellular() {
        val ctx = appContext ?: return
        synchronized(lock) {
            if (registered) return
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build()
            try { cm.requestNetwork(req, cb); registered = true } catch (_: Exception) { registered = false }
        }
    }
}
