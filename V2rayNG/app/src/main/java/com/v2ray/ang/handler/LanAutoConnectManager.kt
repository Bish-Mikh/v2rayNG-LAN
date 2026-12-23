package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.util.LogUtil
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches Wi-Fi connectivity and automatically starts v2rayNG-LAN when the selected `.local`
 * proxy host is discovered on the connected Wi-Fi/Hotspot network (no Location permission needed).
 * Automatically disconnects if the Wi-Fi/Hotspot network is lost after an auto-connect.
 */
object LanAutoConnectManager {
    private const val PROBE_INTERVAL_MS = 3000L
    private const val MAX_PROBE_ATTEMPTS = 30 // 90 seconds window for host to come online

    private val initialized = AtomicBoolean(false)
    private val autoConnectedByLan = AtomicBoolean(false)
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var probeThread: Thread? = null
    @Volatile
    private var activeWifiNetwork: Network? = null

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        appContext = ctx

        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()

            // Register a standard Wi-Fi network callback
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()

            cm.registerNetworkCallback(wifiRequest, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeWifiNetwork = network
                    if (!isAutoConnectEnabled()) return
                    startProbeForSelectedLocalProfile(ctx, network)
                }

                override fun onLost(network: Network) {
                    if (activeWifiNetwork == network) {
                        activeWifiNetwork = null
                        cancelProbe()
                        if (autoConnectedByLan.compareAndSet(true, false) && CoreServiceManager.isRunning()) {
                            LogUtil.i(AppConfig.TAG, "LanAutoConnect: Wi-Fi lost, stopping auto-connected VPN")
                            try {
                                LauncherManager.stopService(ctx)
                            } catch (e: Exception) {
                                LogUtil.w(AppConfig.TAG, "LanAutoConnect: Failed to stop service: ${e.message}")
                            }
                        }
                    }
                }
            })
            LogUtil.i(AppConfig.TAG, "LanAutoConnect: Initialized Wi-Fi monitor")
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "LanAutoConnect: Could not register Wi-Fi callback: ${e.message}")
        }
    }

    private fun isAutoConnectEnabled(): Boolean {
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false)
    }

    private fun cancelProbe() {
        try {
            probeThread?.interrupt()
        } catch (_: Exception) {
        }
        probeThread = null
    }

    private fun startProbeForSelectedLocalProfile(ctx: Context, network: Network) {
        cancelProbe()

        val guid = MmkvManager.getSelectServer() ?: return
        val profile = MmkvManager.decodeServerConfig(guid) ?: return
        val server = profile.server.orEmpty().trim()
        if (!LanMdnsManager.isLocalMdnsDomain(server)) {
            return
        }
        if (CoreServiceManager.isRunning()) {
            return
        }

        val thread = Thread({
            LogUtil.i(AppConfig.TAG, "LanAutoConnect: Wi-Fi connected; probing for $server")
            for (attempt in 1..MAX_PROBE_ATTEMPTS) {
                if (Thread.currentThread().isInterrupted) return@Thread
                if (activeWifiNetwork != network) return@Thread
                if (!isAutoConnectEnabled()) return@Thread
                if (CoreServiceManager.isRunning()) return@Thread

                val resolved = LanMdnsManager.probeHostname(ctx, server, timeoutMs = 1000)
                if (!resolved.isNullOrBlank()) {
                    LogUtil.i(AppConfig.TAG, "LanAutoConnect: Found $server at $resolved on attempt $attempt; starting VPN")
                    autoConnectedByLan.set(true)
                    try {
                        LauncherManager.startServiceFromToggle(ctx)
                    } catch (e: Exception) {
                        autoConnectedByLan.set(false)
                        LogUtil.w(AppConfig.TAG, "LanAutoConnect: Failed to start VPN: ${e.message}")
                    }
                    return@Thread
                }

                try {
                    Thread.sleep(PROBE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            LogUtil.i(AppConfig.TAG, "LanAutoConnect: Host $server not found on this Wi-Fi after $MAX_PROBE_ATTEMPTS probes")
        }, "v2rayNG-LAN-AutoConnect").apply {
            isDaemon = true
            start()
        }
        probeThread = thread
    }
}
