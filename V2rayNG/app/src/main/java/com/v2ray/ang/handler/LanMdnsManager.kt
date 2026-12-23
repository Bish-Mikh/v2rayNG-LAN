package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Zero-configuration RFC 6762 mDNS + Hotspot-safe UDP responder (Host) and resolver (Client)
 * for LAN/Hotspot proxy sharing.
 *
 * Host mode:
 * - Listens on standard mDNS UDP 5353 (224.0.0.251) for cross-platform LAN clients (iOS/macOS/Windows/Linux).
 * - Also listens on dedicated UDP 10853 so Android Hotspot unicast queries never collide with
 *   Android's built-in system mdnsd daemon on port 5353.
 *
 * Client mode:
 * - Runs off the calling thread to avoid NetworkOnMainThreadException.
 * - Queries 224.0.0.251:5353, <gateway>:10853, and <gateway>:5353 simultaneously so resolution
 *   succeeds in milliseconds even when an Android Hotspot drops multicast and mdnsd owns :5353.
 */
object LanMdnsManager {
    private const val MDNS_GROUP = "224.0.0.251"
    private const val MDNS_PORT = 5353
    private const val UNICAST_DISCOVERY_PORT = 10853
    private const val DNS_TYPE_A = 1
    private const val DNS_TYPE_ANY = 255
    private const val DNS_CLASS_IN = 1
    private const val DNS_CLASS_IN_FLUSH = 0x8001
    private const val DNS_CLASS_IN_QU = 0x8001
    private const val MDNS_TTL_SECONDS = 60

    private val running = AtomicBoolean(false)
    @Volatile
    private var mdnsThread: Thread? = null
    @Volatile
    private var unicastThread: Thread? = null
    @Volatile
    private var multicastSocket: MulticastSocket? = null
    @Volatile
    private var unicastSocket: DatagramSocket? = null
    @Volatile
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile
    private var activeHostname: String = AppConfig.DEFAULT_LAN_MDNS_HOSTNAME

    fun isLocalMdnsDomain(host: String?): Boolean {
        val cleaned = host?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        return cleaned.endsWith(".local") && cleaned.length > ".local".length
    }

    fun normalizeHostname(raw: String?): String {
        val cleaned = raw?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        if (cleaned.isBlank()) {
            return AppConfig.DEFAULT_LAN_MDNS_HOSTNAME
        }
        return if (cleaned.endsWith(".local")) cleaned else "$cleaned.local"
    }

    @Synchronized
    fun startResponder(context: Context, rawHostname: String?) {
        val hostname = normalizeHostname(rawHostname)
        if (running.get() && activeHostname == hostname) {
            return
        }
        stopResponder()

        activeHostname = hostname
        running.set(true)

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("v2rayNG-LAN:mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "LanMdns: Could not acquire MulticastLock: ${e.message}")
        }

        mdnsThread = Thread({
            runMdnsResponderLoop(hostname)
        }, "v2rayNG-LAN-mDNS").apply {
            isDaemon = true
            start()
        }

        unicastThread = Thread({
            runUnicastResponderLoop(hostname)
        }, "v2rayNG-LAN-UDP").apply {
            isDaemon = true
            start()
        }

        LogUtil.i(AppConfig.TAG, "LanMdns: Started responders (UDP $MDNS_PORT + $UNICAST_DISCOVERY_PORT) for $hostname")
    }

    @Synchronized
    fun stopResponder() {
        running.set(false)
        try {
            multicastSocket?.close()
        } catch (_: Exception) {
        }
        multicastSocket = null

        try {
            unicastSocket?.close()
        } catch (_: Exception) {
        }
        unicastSocket = null

        try {
            mdnsThread?.interrupt()
        } catch (_: Exception) {
        }
        mdnsThread = null

        try {
            unicastThread?.interrupt()
        } catch (_: Exception) {
        }
        unicastThread = null

        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
        LogUtil.i(AppConfig.TAG, "LanMdns: Stopped responders")
    }

    private fun runUnicastResponderLoop(hostname: String) {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(UNICAST_DISCOVERY_PORT))
                soTimeout = 1500
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "LanMdns: Failed to bind unicast UDP $UNICAST_DISCOVERY_PORT", e)
            return
        }
        unicastSocket = socket

        val buffer = ByteArray(1536)
        while (running.get() && !socket.isClosed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                if (packet.length < 12) continue

                val data = packet.data.copyOf(packet.length)
                if (matchesQueryForHostname(data, hostname)) {
                    val replyIp = resolveBestLocalIpv4(packet.address) ?: continue
                    val response = buildMdnsResponse(hostname, replyIp)
                    try {
                        socket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                    } catch (_: Exception) {
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running.get()) {
                    LogUtil.w(AppConfig.TAG, "LanMdns: Unicast loop error: ${e.message}")
                }
            }
        }

        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun runMdnsResponderLoop(hostname: String) {
        val group = try {
            InetAddress.getByName(MDNS_GROUP)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "LanMdns: Failed to resolve mDNS group", e)
            return
        }

        val socket = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(MDNS_PORT))
                soTimeout = 1500
                timeToLive = 255
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "LanMdns: Could not bind UDP $MDNS_PORT (unicast $UNICAST_DISCOVERY_PORT still active): ${e.message}")
            return
        }
        multicastSocket = socket

        val joinedInterfaces = mutableSetOf<String>()
        joinLocalInterfaces(socket, group, joinedInterfaces)

        repeat(2) { idx ->
            if (!running.get()) return@repeat
            val ip = resolveBestLocalIpv4(null)
            if (ip != null) {
                val announce = buildMdnsResponse(hostname, ip)
                sendMulticast(socket, group, announce)
            }
            if (idx == 0) {
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        val buffer = ByteArray(2048)
        var lastRefreshMs = System.currentTimeMillis()

        while (running.get() && !socket.isClosed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                if (packet.length < 12) continue

                val data = packet.data.copyOf(packet.length)
                if (matchesQueryForHostname(data, hostname)) {
                    val replyIp = resolveBestLocalIpv4(packet.address) ?: continue
                    val response = buildMdnsResponse(hostname, replyIp)

                    try {
                        socket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                    } catch (_: Exception) {
                    }

                    if (packet.port == MDNS_PORT) {
                        sendMulticast(socket, group, response)
                    }
                }
            } catch (_: SocketTimeoutException) {
                val now = System.currentTimeMillis()
                if (now - lastRefreshMs >= 4000) {
                    lastRefreshMs = now
                    joinLocalInterfaces(socket, group, joinedInterfaces)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    LogUtil.w(AppConfig.TAG, "LanMdns: Receive loop error: ${e.message}")
                }
            }
        }

        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun joinLocalInterfaces(
        socket: MulticastSocket,
        group: InetAddress,
        joinedInterfaces: MutableSet<String>
    ) {
        val groupSockAddr = InetSocketAddress(group, MDNS_PORT)
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!isEligibleLocalInterface(iface)) continue
                if (joinedInterfaces.contains(iface.name)) continue
                try {
                    socket.joinGroup(groupSockAddr, iface)
                    joinedInterfaces.add(iface.name)
                    LogUtil.i(AppConfig.TAG, "LanMdns: Joined multicast on ${iface.name}")
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }

        if (joinedInterfaces.isEmpty()) {
            try {
                @Suppress("DEPRECATION")
                socket.joinGroup(group)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendMulticast(socket: MulticastSocket, group: InetAddress, payload: ByteArray) {
        try {
            socket.send(DatagramPacket(payload, payload.size, group, MDNS_PORT))
        } catch (_: Exception) {
        }
    }

    /**
     * Resolves a `.local` hostname to an IPv4 address on a dedicated worker thread (safe even if
     * invoked from the Android main thread).
     */
    fun probeHostname(context: Context, rawHostname: String, timeoutMs: Int = 1000): String? {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            result.set(resolveHostnameBlocking(context, rawHostname, timeoutMs, allowGatewayFallback = false))
        }, "v2rayNG-LAN-Probe")
        worker.start()
        try {
            worker.join((timeoutMs + 300).toLong())
        } catch (_: InterruptedException) {
        }
        return result.get()
    }

    fun resolveHostname(context: Context, rawHostname: String, timeoutMs: Int = 1500): String? {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            result.set(resolveHostnameBlocking(context, rawHostname, timeoutMs, allowGatewayFallback = true))
        }, "v2rayNG-LAN-Resolve")
        worker.start()
        try {
            worker.join((timeoutMs + 300).toLong())
        } catch (_: InterruptedException) {
        }
        return result.get()
    }

    private fun resolveHostnameBlocking(context: Context, rawHostname: String, timeoutMs: Int, allowGatewayFallback: Boolean): String? {
        val hostname = normalizeHostname(rawHostname)
        val queryId = Random.nextInt(1, 0xFFFF)
        val queryPacket = buildMdnsQuery(queryId, hostname)

        val targets = mutableListOf<Pair<InetAddress, Int>>()
        val gateway = getActiveLanGateway(context)
        if (gateway != null) {
            targets.add(gateway to UNICAST_DISCOVERY_PORT)
            targets.add(gateway to MDNS_PORT)
        }
        try {
            targets.add(InetAddress.getByName(MDNS_GROUP) to MDNS_PORT)
        } catch (_: Exception) {
        }

        if (targets.isEmpty()) return null

        val wifiNetwork = findPhysicalLanNetwork(context)
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                soTimeout = 300
            }
            if (wifiNetwork != null) {
                try {
                    wifiNetwork.bindSocket(socket)
                } catch (_: Exception) {
                }
            }

            fun sendQueries() {
                for ((addr, port) in targets) {
                    try {
                        socket.send(DatagramPacket(queryPacket, queryPacket.size, addr, port))
                    } catch (_: Exception) {
                    }
                }
            }

            sendQueries()
            val deadline = System.currentTimeMillis() + timeoutMs
            var resent = false
            val buf = ByteArray(1536)

            while (System.currentTimeMillis() < deadline) {
                try {
                    val reply = DatagramPacket(buf, buf.size)
                    socket.receive(reply)
                    val data = reply.data.copyOf(reply.length)
                    val ip = extractARecordFromResponse(data, hostname)
                    if (ip != null) {
                        LogUtil.i(AppConfig.TAG, "LanMdns: Resolved $hostname -> $ip (from ${reply.address.hostAddress}:${reply.port})")
                        return ip
                    }
                } catch (_: SocketTimeoutException) {
                    if (!resent && System.currentTimeMillis() + 300 < deadline) {
                        resent = true
                        sendQueries()
                    }
                }
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "LanMdns: Failed to resolve $hostname: ${e.message}")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }

        if (allowGatewayFallback && gateway is Inet4Address && gateway.isSiteLocalAddress) {
            val gwIp = gateway.hostAddress
            LogUtil.i(AppConfig.TAG, "LanMdns: Host  not yet responding; falling back to LAN/Hotspot gateway ")
            return gwIp
        }
        LogUtil.w(AppConfig.TAG, "LanMdns: Timed out resolving $hostname (gateway=${gateway?.hostAddress})")
        return null
    }

    private fun findPhysicalLanNetwork(context: Context): Network? {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            networks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getActiveLanGateway(context: Context): InetAddress? {
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val lanNetwork = findPhysicalLanNetwork(context)
            if (cm != null && lanNetwork != null) {
                val linkProps = cm.getLinkProperties(lanNetwork)
                val gw = linkProps?.routes
                    ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                    ?.gateway
                if (gw != null && !gw.isAnyLocalAddress) {
                    return gw
                }
            }
        } catch (_: Exception) {
        }

        try {
            val file = File("/proc/net/route")
            if (file.canRead()) {
                file.readLines().drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 3) {
                        val iface = cols[0]
                        val dest = cols[1]
                        val gwHex = cols[2]
                        if ((iface.startsWith("wlan") || iface.startsWith("eth")) && dest == "00000000" && gwHex.length == 8) {
                            val b0 = gwHex.substring(6, 8).toInt(16).toByte()
                            val b1 = gwHex.substring(4, 6).toInt(16).toByte()
                            val b2 = gwHex.substring(2, 4).toInt(16).toByte()
                            val b3 = gwHex.substring(0, 2).toInt(16).toByte()
                            return InetAddress.getByAddress(byteArrayOf(b0, b1, b2, b3))
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return null
    }

    private fun isEligibleLocalInterface(iface: NetworkInterface): Boolean {
        return try {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) return false
            val name = iface.name.lowercase()
            if (name.startsWith("tun") ||
                name.startsWith("rmnet") ||
                name.startsWith("ccmni") ||
                name.startsWith("dummy") ||
                name.startsWith("p2p") ||
                name.startsWith("lo")
            ) {
                return false
            }
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveBestLocalIpv4(requester: InetAddress?): ByteArray? {
        val candidates = mutableListOf<Pair<String, Inet4Address>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!isEligibleLocalInterface(iface)) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        candidates.add(iface.name.lowercase() to addr)
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (candidates.isEmpty()) return null

        if (requester is Inet4Address) {
            val reqBytes = requester.address
            val sameSubnet = candidates.firstOrNull { (_, addr) ->
                val b = addr.address
                b[0] == reqBytes[0] && b[1] == reqBytes[1] && b[2] == reqBytes[2]
            }
            if (sameSubnet != null) {
                return sameSubnet.second.address
            }
        }

        val priority = candidates.minByOrNull { (name, _) ->
            when {
                name.startsWith("ap_br_") || name.startsWith("swlan") || name.startsWith("ap0") -> 0
                name.startsWith("rndis") || name.startsWith("usb") -> 1
                name.startsWith("wlan") -> 2
                name.startsWith("eth") -> 3
                else -> 4
            }
        }
        return priority?.second?.address
    }

    private fun buildMdnsQuery(queryId: Int, hostname: String): ByteArray {
        val out = ByteArrayOutputStream()
        writeShort(out, queryId)
        writeShort(out, 0x0000)
        writeShort(out, 1)
        writeShort(out, 0)
        writeShort(out, 0)
        writeShort(out, 0)

        writeDomainName(out, hostname)
        writeShort(out, DNS_TYPE_A)
        writeShort(out, DNS_CLASS_IN_QU)
        return out.toByteArray()
    }

    private fun buildMdnsResponse(hostname: String, ipv4: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeShort(out, 0x0000)
        writeShort(out, 0x8400)
        writeShort(out, 0)
        writeShort(out, 1)
        writeShort(out, 0)
        writeShort(out, 0)

        writeDomainName(out, hostname)
        writeShort(out, DNS_TYPE_A)
        writeShort(out, DNS_CLASS_IN_FLUSH)
        writeInt(out, MDNS_TTL_SECONDS)
        writeShort(out, 4)
        out.write(ipv4, 0, 4)
        return out.toByteArray()
    }

    private fun matchesQueryForHostname(packet: ByteArray, targetHostname: String): Boolean {
        if (packet.size < 12) return false
        val flags = readUShort(packet, 2)
        if ((flags and 0x8000) != 0) return false

        val qdCount = readUShort(packet, 4)
        if (qdCount <= 0) return false

        var offset = 12
        for (i in 0 until qdCount) {
            val (name, nextOffset) = readDomainName(packet, offset) ?: return false
            if (nextOffset + 4 > packet.size) return false
            val qType = readUShort(packet, nextOffset)
            offset = nextOffset + 4
            if ((qType == DNS_TYPE_A || qType == DNS_TYPE_ANY) &&
                name.equals(targetHostname, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun extractARecordFromResponse(packet: ByteArray, targetHostname: String): String? {
        if (packet.size < 12) return null
        val flags = readUShort(packet, 2)
        if ((flags and 0x8000) == 0) return null

        val qdCount = readUShort(packet, 4)
        val anCount = readUShort(packet, 6)
        val nsCount = readUShort(packet, 8)
        val arCount = readUShort(packet, 10)
        if (anCount + arCount <= 0) return null

        var offset = 12
        for (i in 0 until qdCount) {
            val (_, nextOffset) = readDomainName(packet, offset) ?: return null
            if (nextOffset + 4 > packet.size) return null
            offset = nextOffset + 4
        }

        val totalRecords = anCount + nsCount + arCount
        for (i in 0 until totalRecords) {
            val (name, nextOffset) = readDomainName(packet, offset) ?: return null
            if (nextOffset + 10 > packet.size) return null
            val rType = readUShort(packet, nextOffset)
            val rClass = readUShort(packet, nextOffset + 2) and 0x7FFF
            val rdLen = readUShort(packet, nextOffset + 8)
            val rdataStart = nextOffset + 10
            if (rdataStart + rdLen > packet.size) return null

            if (rType == DNS_TYPE_A && rClass == DNS_CLASS_IN && rdLen == 4 &&
                name.equals(targetHostname, ignoreCase = true)
            ) {
                val ip = "${packet[rdataStart].toInt() and 0xFF}." +
                    "${packet[rdataStart + 1].toInt() and 0xFF}." +
                    "${packet[rdataStart + 2].toInt() and 0xFF}." +
                    "${packet[rdataStart + 3].toInt() and 0xFF}"
                return ip
            }
            offset = rdataStart + rdLen
        }
        return null
    }

    private fun writeDomainName(out: ByteArrayOutputStream, hostname: String) {
        val labels = hostname.trimEnd('.').split('.')
        for (label in labels) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size and 0x3F)
            out.write(bytes)
        }
        out.write(0)
    }

    private fun readDomainName(packet: ByteArray, startOffset: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var offset = startOffset
        var jumped = false
        var nextOffsetAfterName = startOffset
        var guard = 0

        while (offset < packet.size && guard++ < 64) {
            val len = packet[offset].toInt() and 0xFF
            if (len == 0) {
                if (!jumped) nextOffsetAfterName = offset + 1
                return labels.joinToString(".") to nextOffsetAfterName
            }
            if ((len and 0xC0) == 0xC0) {
                if (offset + 1 >= packet.size) return null
                val ptr = ((len and 0x3F) shl 8) or (packet[offset + 1].toInt() and 0xFF)
                if (!jumped) {
                    nextOffsetAfterName = offset + 2
                    jumped = true
                }
                offset = ptr
            } else {
                offset += 1
                if (offset + len > packet.size) return null
                labels.add(String(packet, offset, len, Charsets.UTF_8))
                offset += len
                if (!jumped) nextOffsetAfterName = offset
            }
        }
        return null
    }

    private fun writeShort(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeInt(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readUShort(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }
}
