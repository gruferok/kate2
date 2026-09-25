package com.katplus.app.sync

import android.content.Context
import android.net.wifi.WifiManager
import com.katplus.app.data.log.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class DiscoveredDevice(
    val deviceId: String,
    val name: String,
    val platform: String,
    val host: String,
    val tcpPort: Int,
    val lastSeenMs: Long
)

/**
 * UDP beacon sender/listener (docs section 2). Runs only between [start] and
 * [stop]; the manager calls those around foreground/session transitions so an
 * idle phone never wakes for broadcasts.
 */
class LanDiscovery(
    private val context: Context,
    private val logger: AppLogger,
    private val scope: CoroutineScope,
    private val selfId: () -> String,
    private val beaconFactory: (probe: Boolean) -> BeaconMsg,
    private val onBeacon: (DiscoveredDevice, probe: Boolean) -> Unit
) {
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var sendJob: Job? = null
    private var recvJob: Job? = null

    val isRunning: Boolean get() = socket != null

    @Synchronized
    fun start() {
        if (socket != null) return
        val s = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1_000
                bind(InetSocketAddress(SyncProtocol.DISCOVERY_PORT))
            }
        } catch (e: Exception) {
            logger.w(TAG, "bind ${SyncProtocol.DISCOVERY_PORT} failed, send-only: ${e.message}")
            try {
                DatagramSocket().apply { broadcast = true; soTimeout = 1_000 }
            } catch (e2: Exception) {
                logger.w(TAG, "discovery socket failed", e2)
                return
            }
        }
        socket = s
        // Many Wi-Fi drivers filter broadcast frames while the lock isn't held.
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("emo-lan-sync").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { logger.w(TAG, "multicast lock failed: ${it.message}") }

        recvJob = scope.launch(Dispatchers.IO) { receiveLoop(s) }
        sendJob = scope.launch(Dispatchers.IO) {
            var probe = true
            while (isActive) {
                sendBeacon(s, probe, null)
                probe = false
                delay(SyncProtocol.BEACON_INTERVAL_MS)
            }
        }
        logger.i(TAG, "discovery started")
    }

    @Synchronized
    fun stop() {
        sendJob?.cancel(); sendJob = null
        recvJob?.cancel(); recvJob = null
        runCatching { socket?.close() }
        socket = null
        runCatching { multicastLock?.let { if (it.isHeld) it.release() } }
        multicastLock = null
        logger.i(TAG, "discovery stopped")
    }

    private fun receiveLoop(s: DatagramSocket) {
        val buf = ByteArray(SyncProtocol.MAX_DATAGRAM_BYTES + 1)
        while (!s.isClosed) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                s.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            if (pkt.length > SyncProtocol.MAX_DATAGRAM_BYTES) continue
            val obj = SyncProtocol.parseObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8)) ?: continue
            try {
                if (obj.get("t")?.asString != "beacon") continue
                if (obj.get("app")?.asString != SyncProtocol.APP_TAG) continue
                if (obj.get("v")?.asInt != SyncProtocol.VERSION) continue
                val id = obj.get("deviceId")?.asString ?: continue
                if (id == selfId() || id.isBlank() || id.length > 64) continue
                val port = obj.get("tcpPort")?.asInt ?: SyncProtocol.TCP_PORT
                val probe = obj.get("probe")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                val dev = DiscoveredDevice(
                    deviceId = id,
                    name = obj.get("name")?.asString?.take(64) ?: "Устройство",
                    platform = obj.get("platform")?.asString ?: "",
                    host = pkt.address.hostAddress ?: continue,
                    tcpPort = port,
                    lastSeenMs = SyncClock.now()
                )
                onBeacon(dev, probe)
                if (probe) sendBeacon(s, false, pkt.address)
            } catch (_: Exception) {
                // Malformed field types from a foreign sender — ignore the datagram.
            }
        }
    }

    private fun sendBeacon(s: DatagramSocket, probe: Boolean, unicast: InetAddress?) {
        val bytes = SyncProtocol.toJson(beaconFactory(probe)).toByteArray(Charsets.UTF_8)
        val targets = if (unicast != null) listOf(unicast) else broadcastTargets()
        for (addr in targets) {
            runCatching { s.send(DatagramPacket(bytes, bytes.size, addr, SyncProtocol.DISCOVERY_PORT)) }
        }
    }

    /** Some routers drop 255.255.255.255, so also hit each subnet's directed broadcast. */
    private fun broadcastTargets(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (!ni.isUp || ni.isLoopback) return@forEach
                ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { out.add(it) } }
            }
        }
        return out.toList()
    }

    private companion object {
        const val TAG = "LanDiscovery"
    }
}
