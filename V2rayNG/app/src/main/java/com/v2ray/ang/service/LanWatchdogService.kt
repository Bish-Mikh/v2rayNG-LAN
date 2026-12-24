package com.v2ray.ang.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.LanMdnsManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.mobile.main.MainActivity
import com.v2ray.ang.util.LogUtil
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent low-overhead foreground monitor running in the :daemon process.
 *
 * Powers two zero-touch automation features even when the UI is closed or swiped away:
 * 1. Host mode (PREF_LAN_HOTSPOT_AUTOSTART / PREF_LAN_HOTSPOT_AUTOSTOP): Independently starts
 *    the last selected profile when Mobile Hotspot turns ON, and/or stops VPN when Hotspot turns OFF.
 * 2. Client mode (PREF_LAN_AUTOCONNECT_ENABLED): Watches Wi-Fi connectivity (no Location permission
 *    needed), probes for the configured `.local` LAN proxy host on UDP 10853/5353, waits briefly for
 *    Private DNS validation when active to avoid DoT race conditions, automatically connects when
 *    discovered, and disconnects when leaving the Hotspot/Wi-Fi.
 */
class LanWatchdogService : Service() {

    companion object {
        private const val CHANNEL_ID = "v2rayng_lan_watchdog"
        private const val PERMISSION_CHANNEL_ID = "v2rayng_lan_vpn_permission"
        private const val NOTIFICATION_ID = 24802
        const val VPN_PERMISSION_NOTIFICATION_ID = 24803

        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val WIFI_AP_STATE_DISABLED = 11
        private const val WIFI_AP_STATE_ENABLED = 13

        private const val PROBE_INTERVAL_MS = 2500L
        private const val MAX_PROBE_ATTEMPTS = 36 // 90 seconds window
        private const val PRIVATE_DNS_SETTLE_TIMEOUT_MS = 3000L
        private const val PRIVATE_DNS_POLL_MS = 150L

        fun isNeeded(): Boolean {
            return MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTART, false) ||
                MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTOP, false) ||
                MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false)
        }

        fun syncState(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, LanWatchdogService::class.java)
            try {
                if (isNeeded()) {
                    ContextCompat.startForegroundService(appCtx, intent)
                } else {
                    appCtx.stopService(intent)
                }
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "LanWatchdog: syncState error: ${e.message}")
            }
        }
    }

    private val autoStartedByHotspot = AtomicBoolean(false)
    private val autoConnectedByWifi = AtomicBoolean(false)
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private var hotspotReceiver: BroadcastReceiver? = null
    @Volatile
    private var activeWifiNetwork: Network? = null
    @Volatile
    private var wifiValidated: Boolean = false
    @Volatile
    private var wifiPrivateDnsActive: Boolean = false
    @Volatile
    private var probeThread: Thread? = null
    @Volatile
    private var lastHotspotUp: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        registerHotspotWatcher()
        registerWifiWatcher()
        LogUtil.i(AppConfig.TAG, "LanWatchdog: Service created in :daemon process")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isNeeded()) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNotification()

        // If Host auto-start is enabled and Hotspot is already UP right now, connect immediately.
        val hotspotStartEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTART, false)
        val hotspotStopEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTOP, false)
        if (hotspotStartEnabled || hotspotStopEnabled) {
            val up = isHotspotInterfaceUp()
            lastHotspotUp = up
            if (up && hotspotStartEnabled && !CoreServiceManager.isRunning() && !MmkvManager.getSelectServer().isNullOrEmpty()) {
                LogUtil.i(AppConfig.TAG, "LanWatchdog: Hotspot already active on start; launching VPN")
                tryAutoStartVpn("hotspot-already-on") { autoStartedByHotspot.set(true) }
            }
        }

        // If Client auto-connect is enabled and already on Wi-Fi, kick off a probe immediately.
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false)) {
            activeWifiNetwork?.let { startProbeForSelectedLocalProfile(it) }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        cancelProbe()
        cancelVpnPermissionNotification()
        unregisterHotspotWatcher()
        unregisterWifiWatcher()
        LogUtil.i(AppConfig.TAG, "LanWatchdog: Service destroyed")
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_lan_watchdog_title),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(this, MainActivity::class.java)
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(getString(R.string.notification_lan_watchdog_title))
            .setContentText(getString(R.string.notification_lan_watchdog_text))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showVpnPermissionNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PERMISSION_CHANNEL_ID,
                getString(R.string.notification_lan_vpn_permission_title),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setShowBadge(true)
            }
            nm.createNotificationChannel(channel)
        }

        val tapIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AppConfig.EXTRA_AUTO_CONNECT_VPN, true)
        }
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, VPN_PERMISSION_NOTIFICATION_ID, tapIntent, pendingFlags)

        val notification = NotificationCompat.Builder(this, PERMISSION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(getString(R.string.notification_lan_vpn_permission_title))
            .setContentText(getString(R.string.notification_lan_vpn_permission_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        nm.notify(VPN_PERMISSION_NOTIFICATION_ID, notification)
    }

    private fun cancelVpnPermissionNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(VPN_PERMISSION_NOTIFICATION_ID)
    }

    private fun tryAutoStartVpn(reason: String, onStarting: () -> Unit): Boolean {
        if (SettingsManager.isVpnMode()) {
            val prepareIntent = try {
                VpnService.prepare(this)
            } catch (e: Exception) {
                LogUtil.w(AppConfig.TAG, "LanWatchdog: VpnService.prepare check failed ($reason): ${e.message}")
                null
            }
            if (prepareIntent != null) {
                LogUtil.w(AppConfig.TAG, "LanWatchdog: VPN permission not granted ($reason); posting one-tap notification")
                showVpnPermissionNotification()
                return false
            }
        }

        cancelVpnPermissionNotification()
        onStarting()
        return try {
            val started = LauncherManager.startServiceFromToggle(this)
            if (!started) {
                autoStartedByHotspot.set(false)
                autoConnectedByWifi.set(false)
            }
            started
        } catch (e: Exception) {
            autoStartedByHotspot.set(false)
            autoConnectedByWifi.set(false)
            LogUtil.w(AppConfig.TAG, "LanWatchdog: Failed to auto-start VPN ($reason): ${e.message}")
            false
        }
    }

    private fun registerHotspotWatcher() {
        if (hotspotReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val hotspotStartEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTART, false)
                val hotspotStopEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTOP, false)
                if (!hotspotStartEnabled && !hotspotStopEnabled) {
                    return
                }
                val action = intent?.action ?: return
                if (action == ACTION_WIFI_AP_STATE_CHANGED) {
                    val state = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
                    if (state == WIFI_AP_STATE_ENABLED) {
                        handleHotspotStateChange(true)
                    } else if (state == WIFI_AP_STATE_DISABLED) {
                        handleHotspotStateChange(false)
                    }
                } else if (action == ACTION_TETHER_STATE_CHANGED) {
                    val up = isHotspotInterfaceUp()
                    if (up != lastHotspotUp) {
                        handleHotspotStateChange(up)
                    }
                }
            }
        }
        hotspotReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(ACTION_WIFI_AP_STATE_CHANGED)
            addAction(ACTION_TETHER_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    private fun unregisterHotspotWatcher() {
        hotspotReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        hotspotReceiver = null
    }

    private fun handleHotspotStateChange(enabled: Boolean) {
        lastHotspotUp = enabled
        val autoStartEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTART, false)
        val autoStopEnabled = MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_HOTSPOT_AUTOSTOP, false)

        if (enabled) {
            if (autoStartEnabled && !CoreServiceManager.isRunning() && !MmkvManager.getSelectServer().isNullOrEmpty()) {
                LogUtil.i(AppConfig.TAG, "LanWatchdog: Mobile Hotspot turned ON; auto-starting VPN")
                tryAutoStartVpn("hotspot-on") { autoStartedByHotspot.set(true) }
            }
        } else {
            autoStartedByHotspot.set(false)
            cancelVpnPermissionNotification()
            if (autoStopEnabled && CoreServiceManager.isRunning()) {
                LogUtil.i(AppConfig.TAG, "LanWatchdog: Mobile Hotspot turned OFF; auto-stopping VPN")
                try {
                    LauncherManager.stopService(this)
                } catch (e: Exception) {
                    LogUtil.w(AppConfig.TAG, "LanWatchdog: Failed to stop VPN on Hotspot OFF: ${e.message}")
                }
            }
        }
    }

    private fun isHotspotInterfaceUp(): Boolean {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("ap_br_") || name.startsWith("swlan") || name.startsWith("ap0")) {
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && addr.isSiteLocalAddress) {
                            return true
                        }
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun registerWifiWatcher() {
        if (wifiCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeWifiNetwork = network
                val caps = try { cm.getNetworkCapabilities(network) } catch (_: Exception) { null }
                val lp = try { cm.getLinkProperties(network) } catch (_: Exception) { null }
                wifiValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                wifiPrivateDnsActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    lp?.isPrivateDnsActive == true
                } else {
                    false
                }
                if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false)) return
                startProbeForSelectedLocalProfile(network)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (network == activeWifiNetwork) {
                    wifiValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (network != activeWifiNetwork) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    wifiPrivateDnsActive = linkProperties.isPrivateDnsActive
                }
                if (MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false) &&
                    !CoreServiceManager.isRunning() &&
                    probeThread?.isAlive != true
                ) {
                    startProbeForSelectedLocalProfile(network)
                }
            }

            override fun onLost(network: Network) {
                if (activeWifiNetwork == network) {
                    activeWifiNetwork = null
                    wifiValidated = false
                    wifiPrivateDnsActive = false
                    cancelProbe()
                    cancelVpnPermissionNotification()
                    if (autoConnectedByWifi.compareAndSet(true, false) && CoreServiceManager.isRunning()) {
                        LogUtil.i(AppConfig.TAG, "LanWatchdog: Wi-Fi lost; stopping auto-connected VPN")
                        try {
                            LauncherManager.stopService(this@LanWatchdogService)
                        } catch (e: Exception) {
                            LogUtil.w(AppConfig.TAG, "LanWatchdog: Failed to stop VPN on Wi-Fi lost: ${e.message}")
                        }
                    }
                }
            }
        }
        wifiCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "LanWatchdog: Could not register Wi-Fi callback: ${e.message}")
        }
    }

    private fun unregisterWifiWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        wifiCallback?.let {
            try {
                cm?.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        wifiCallback = null
    }

    private fun cancelProbe() {
        try {
            probeThread?.interrupt()
        } catch (_: Exception) {
        }
        probeThread = null
    }

    private fun startProbeForSelectedLocalProfile(network: Network) {
        cancelProbe()
        val guid = MmkvManager.getSelectServer() ?: return
        val profile = MmkvManager.decodeServerConfig(guid) ?: return
        val server = profile.server.orEmpty().trim()
        if (!LanMdnsManager.isLocalMdnsDomain(server)) return
        if (CoreServiceManager.isRunning()) return

        val thread = Thread({
            LogUtil.i(AppConfig.TAG, "LanWatchdog: Wi-Fi connected; probing for $server")
            for (attempt in 1..MAX_PROBE_ATTEMPTS) {
                if (Thread.currentThread().isInterrupted) return@Thread
                if (activeWifiNetwork != network) return@Thread
                if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_LAN_AUTOCONNECT_ENABLED, false)) return@Thread
                if (CoreServiceManager.isRunning()) return@Thread

                val resolved = LanMdnsManager.probeHostname(this@LanWatchdogService, server, timeoutMs = 1000)
                if (!resolved.isNullOrBlank()) {
                    LogUtil.i(AppConfig.TAG, "LanWatchdog: Discovered $server at $resolved (attempt $attempt)")

                    // Avoid racing Android's initial Private DNS (DoT port 853) validation on Wi-Fi join.
                    if (wifiPrivateDnsActive && !wifiValidated) {
                        LogUtil.i(AppConfig.TAG, "LanWatchdog: Private DNS active; waiting up to ${PRIVATE_DNS_SETTLE_TIMEOUT_MS}ms for network validation")
                        val deadline = System.currentTimeMillis() + PRIVATE_DNS_SETTLE_TIMEOUT_MS
                        while (!wifiValidated && System.currentTimeMillis() < deadline) {
                            if (Thread.currentThread().isInterrupted || activeWifiNetwork != network || CoreServiceManager.isRunning()) {
                                return@Thread
                            }
                            try {
                                Thread.sleep(PRIVATE_DNS_POLL_MS)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                        LogUtil.i(AppConfig.TAG, "LanWatchdog: Proceeding after Private DNS settle (validated=$wifiValidated)")
                    }

                    if (Thread.currentThread().isInterrupted || activeWifiNetwork != network || CoreServiceManager.isRunning()) {
                        return@Thread
                    }

                    LogUtil.i(AppConfig.TAG, "LanWatchdog: Auto-starting VPN for $server")
                    tryAutoStartVpn("wifi-lan-host") { autoConnectedByWifi.set(true) }
                    return@Thread
                }

                try {
                    Thread.sleep(PROBE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            LogUtil.i(AppConfig.TAG, "LanWatchdog: Host $server not found on this Wi-Fi")
        }, "v2rayNG-LAN-ProbeLoop").apply {
            isDaemon = true
            start()
        }
        probeThread = thread
    }
}
