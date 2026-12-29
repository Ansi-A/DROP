package dev.drop.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM UDP LAN Peer Radar for automatic PC-to-PC discovery on Wi-Fi, Ethernet, or Phone Hotspot.
 * Broadcasts lightweight `DROP-PC-V1|<name>|<port>|<fpPrefix16>` beacons and discovers nearby PCs
 * for 1-click pairing (still requiring explicit SAS verification on connection).
 */
class DesktopLanRadar(
    private val localDeviceName: String,
    private val localTcpPortProvider: () -> Int,
    private val localFingerprintPrefixProvider: () -> String,
    private val onPeersChanged: (List<LanPcPeer>) -> Unit = {},
    private val discoveryPort: Int = DEFAULT_RADAR_PORT,
) {
    data class LanPcPeer(
        val deviceName: String,
        val host: String,
        val port: Int,
        val fingerprintPrefix: String,
        val lastSeenMs: Long,
    )

    private val running = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, LanPcPeer>()
    private var listenerSocket: DatagramSocket? = null

    fun currentPeers(): List<LanPcPeer> =
        peers.values.sortedBy { it.deviceName.lowercase() }

    fun start() {
        if (running.getAndSet(true)) return

        // Listener thread
        Thread(
            {
                try {
                    val sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 2_000
                        bind(InetSocketAddress(discoveryPort))
                    }
                    listenerSocket = sock
                    val buf = ByteArray(512)
                    while (running.get()) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(pkt)
                            val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                            val parsed = parseBeacon(msg, pkt.address.hostAddress ?: "")
                            if (parsed != null && parsed.fingerprintPrefix != localFingerprintPrefixProvider()) {
                                val key = "${parsed.host}:${parsed.port}"
                                if (peers.containsKey(key) || peers.size < MAX_TRACKED_PEERS) {
                                    peers[key] = parsed
                                    onPeersChanged(currentPeers())
                                }
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            pruneStale()
                        } catch (_: Throwable) {
                            if (!running.get()) break
                        }
                    }
                } catch (_: Throwable) {
                    // Port busy or UDP unavailable — manual IP entry remains available
                }
            },
            "drop-lan-radar-rx",
        ).apply {
            isDaemon = true
            start()
        }

        // Broadcaster thread
        Thread(
            {
                DatagramSocket().use { tx ->
                    tx.broadcast = true
                    while (running.get()) {
                        val port = localTcpPortProvider()
                        val fp = localFingerprintPrefixProvider()
                        if (port > 0 && fp.isNotBlank()) {
                            val payload = buildBeacon(localDeviceName, port, fp)
                                .toByteArray(StandardCharsets.UTF_8)
                            for (target in broadcastTargets()) {
                                runCatching {
                                    tx.send(DatagramPacket(payload, payload.size, target, discoveryPort))
                                }
                            }
                        }
                        pruneStale()
                        try {
                            Thread.sleep(2_500L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            },
            "drop-lan-radar-tx",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { listenerSocket?.close() }
        listenerSocket = null
        peers.clear()
    }

    private fun pruneStale() {
        val cutoff = System.currentTimeMillis() - 10_000L
        var removed = false
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.lastSeenMs < cutoff) {
                it.remove()
                removed = true
            }
        }
        if (removed) onPeersChanged(currentPeers())
    }

    private fun broadcastTargets(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        runCatching { out += InetAddress.getByName("255.255.255.255") }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                nif.interfaceAddresses.forEach { ia ->
                    ia.broadcast?.let { out += it }
                }
            }
        }
        return out.toList()
    }

    companion object {
        const val DEFAULT_RADAR_PORT = 44592
        private const val MAX_TRACKED_PEERS = 64
        private const val BEACON_HEADER = "DROP-PC-V1"

        fun buildBeacon(deviceName: String, tcpPort: Int, fingerprintPrefix: String): String {
            val safeName = deviceName.replace('|', '_').take(32)
            return "$BEACON_HEADER|$safeName|$tcpPort|${fingerprintPrefix.take(16)}"
        }

        fun parseBeacon(raw: String, sourceIp: String, nowMs: Long = System.currentTimeMillis()): LanPcPeer? {
            if (sourceIp.isBlank()) return null
            val parts = raw.split('|')
            if (parts.size < 4 || parts[0] != BEACON_HEADER) return null
            val name = parts[1].trim().ifEmpty { "DROP Desktop" }
            val port = parts[2].toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val fp = parts[3].trim().lowercase()
            if (fp.length < 8) return null
            return LanPcPeer(
                deviceName = name,
                host = sourceIp,
                port = port,
                fingerprintPrefix = fp,
                lastSeenMs = nowMs,
            )
        }
    }
}
