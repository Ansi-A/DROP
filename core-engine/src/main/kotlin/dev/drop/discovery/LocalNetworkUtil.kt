package dev.drop.discovery

import java.net.Inet4Address
import java.net.NetworkInterface

object LocalNetworkUtil {

    /**
     * Finds the best active non-loopback IPv4 address on local Wi-Fi / P2P / LAN interfaces.
     */
    fun findLocalIpv4Address(): String? = findBestIpv4(preferHotspot = false)

    /**
     * Prefers Android Local-Only Hotspot interfaces (`swlan*`, `ap*`, `softap*`, `wlan1/2`)
     * which receive a randomized subnet on Android 11+ (e.g. 192.168.x.1 or 10.x.x.1).
     */
    fun findHotspotIpv4Address(): String? = findBestIpv4(preferHotspot = true)

    private fun findBestIpv4(preferHotspot: Boolean): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                // Skip cellular interfaces (rmnet*, ccmni*, pdp*) so we never advertise a 4G/5G IP
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") || name.startsWith("tun")) {
                    continue
                }
                val priority = if (preferHotspot) {
                    when {
                        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
                        name == "wlan1" || name == "wlan2" || name.startsWith("p2p") -> 1
                        name.startsWith("wlan") -> 2
                        else -> 3
                    }
                } else {
                    when {
                        name.startsWith("p2p") || name.startsWith("aware") || name.startsWith("swlan") -> 0
                        name.startsWith("wlan") || name.startsWith("ap") -> 1
                        name.startsWith("eth") || name.startsWith("en") -> 2
                        else -> 3
                    }
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let { candidates += priority to it }
                    }
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }
}
