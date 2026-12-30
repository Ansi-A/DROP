package dev.drop.discovery

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Reachable local IPv4 interface selector for Android and Desktop (Linux, Windows, macOS).
 *
 * FOR-01: Excludes loopback, link-local, CGNAT (100.64.0.0/10), cellular (rmnet/ccmni/pdp),
 * VPN tunnels (tun/utun/tap/wg/tailscale/zt/ppp), and container/VM virtual bridges
 * (docker/br-/virbr/veth/cni/flannel/kube/podman/vboxnet/vmnet/lxc/lxdbr/wsl/hyper-v).
 */
object LocalNetworkUtil {

    data class NetworkInterfaceCandidate(
        val name: String,
        val address: String,
        val isUp: Boolean = true,
        val isLoopback: Boolean = false,
        val isVirtual: Boolean = false,
        val isPointToPoint: Boolean = false,
    )

    private val EXCLUDED_NAME_PREFIXES = listOf(
        "lo",
        "rmnet", "ccmni", "pdp", "clat", "v4-", "ims", "epdg", "wwan", "radio",
        "tun", "utun", "tap", "ppp", "wg", "tailscale", "zt", "nordlynx", "proton",
        "docker", "br-", "virbr", "veth", "cni", "flannel", "kube", "podman", "cali",
        "vboxnet", "vmnet", "lxc", "lxdbr", "ham", "npcap", "anpi", "awdl", "llw",
    )

    private val EXCLUDED_NAME_SUBSTRINGS = listOf(
        "docker", "vethernet", "hyper-v", "wsl", "virtualbox", "vmware", "tailscale", "zerotier", "wireguard", "loopback",
    )

    /**
     * Finds the best active non-loopback IPv4 address on local Wi-Fi / P2P / LAN interfaces.
     */
    fun findLocalIpv4Address(): String? = selectBestIpv4(enumerateCandidates(), preferHotspot = false)

    /**
     * Prefers Android Local-Only Hotspot interfaces (`swlan*`, `ap*`, `softap*`, `wlan1/2`)
     * which receive a randomized subnet on Android 11+ (e.g. 192.168.x.1 or 10.x.x.1).
     */
    fun findHotspotIpv4Address(): String? = selectBestIpv4(enumerateCandidates(), preferHotspot = true)

    /**
     * Returns an IPv4 address ONLY if an actual hotspot interface (`swlan*`, `ap*`, `softap*`, `wlan1/2`)
     * is currently up — never falls back to regular client `wlan0`.
     */
    fun findStrictHotspotIpv4Address(): String? {
        val strict = enumerateCandidates().filter { c ->
            val n = c.name.lowercase()
            n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("softap") || n == "wlan1" || n == "wlan2"
        }
        return selectBestIpv4(strict, preferHotspot = true)
    }

    /** Returns all eligible non-virtual IPv4 candidates ordered from best to worst. */
    fun listReachableIpv4Candidates(preferHotspot: Boolean = false): List<NetworkInterfaceCandidate> =
        rankCandidates(enumerateCandidates(), preferHotspot).map { it.second }

    fun isExcludedInterfaceName(rawName: String): Boolean {
        val name = rawName.trim().lowercase()
        if (name.isEmpty()) return true
        if (EXCLUDED_NAME_PREFIXES.any { name == it || name.startsWith(it) }) return true
        if (EXCLUDED_NAME_SUBSTRINGS.any { name.contains(it) }) return true
        return false
    }

    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return false
        val a = parts[0]
        val b = parts[1]
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    fun isCgnatIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return false
        return parts[0] == 100 && parts[1] in 64..127
    }

    fun isLoopbackOrLinkLocalIpv4(ip: String): Boolean {
        val parts = parseIpv4Octets(ip) ?: return true
        return parts[0] == 127 || (parts[0] == 169 && parts[1] == 254) || parts[0] == 0
    }

    /**
     * Pure, deterministic interface-selection algorithm used by both runtime discovery and unit tests.
     */
    fun selectBestIpv4(candidates: List<NetworkInterfaceCandidate>, preferHotspot: Boolean): String? =
        rankCandidates(candidates, preferHotspot).firstOrNull()?.second?.address

    private fun rankCandidates(
        candidates: List<NetworkInterfaceCandidate>,
        preferHotspot: Boolean,
    ): List<Pair<Int, NetworkInterfaceCandidate>> {
        val scored = mutableListOf<Pair<Int, NetworkInterfaceCandidate>>()
        for (c in candidates) {
            if (!c.isUp || c.isLoopback || c.isVirtual || c.isPointToPoint) continue
            if (isExcludedInterfaceName(c.name)) continue
            if (isLoopbackOrLinkLocalIpv4(c.address) || isCgnatIpv4(c.address)) continue

            val name = c.name.lowercase()
            val ifaceTier = if (preferHotspot) {
                when {
                    name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
                    name == "wlan1" || name == "wlan2" || name.startsWith("p2p") -> 1
                    name.startsWith("wlan") || name.startsWith("wlp") || name.startsWith("wlx") || name.startsWith("wifi") -> 2
                    name.startsWith("eth") || name.startsWith("en") || name.startsWith("usb") || name.startsWith("rndis") -> 3
                    else -> 4
                }
            } else {
                when {
                    name.startsWith("p2p") || name.startsWith("aware") || name.startsWith("swlan") -> 0
                    name.startsWith("wlan") || name.startsWith("wlp") || name.startsWith("wlx") ||
                        name.startsWith("wifi") || name.startsWith("ap") -> 1
                    name.startsWith("eth") || name.startsWith("en") -> 2
                    name.startsWith("usb") || name.startsWith("rndis") -> 3
                    else -> 4
                }
            }
            val subnetPenalty = if (isPrivateLanIpv4(c.address)) 0 else 10
            scored += (ifaceTier * 2 + subnetPenalty) to c
        }
        return scored.sortedBy { it.first }
    }

    private fun enumerateCandidates(): List<NetworkInterfaceCandidate> {
        val out = mutableListOf<NetworkInterfaceCandidate>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val isUp = runCatching { iface.isUp }.getOrDefault(false)
                val isLoopback = runCatching { iface.isLoopback }.getOrDefault(false)
                val isVirtual = runCatching { iface.isVirtual }.getOrDefault(false)
                val isP2p = runCatching { iface.isPointToPoint }.getOrDefault(false)
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val host = addr.hostAddress ?: continue
                        out += NetworkInterfaceCandidate(
                            name = iface.name.orEmpty(),
                            address = host,
                            isUp = isUp,
                            isLoopback = isLoopback || addr.isLoopbackAddress,
                            isVirtual = isVirtual,
                            isPointToPoint = isP2p,
                        )
                    }
                }
            }
        }
        return out
    }

    private fun parseIpv4Octets(ip: String): IntArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }
}
