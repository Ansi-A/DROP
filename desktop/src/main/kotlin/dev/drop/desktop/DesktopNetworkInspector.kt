package dev.drop.desktop

import dev.drop.discovery.LocalNetworkUtil
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Zero-dependency cross-platform Wi-Fi / Hotspot inspector for Linux, Windows, and macOS.
 * Detects active SSID, 5 GHz vs 2.4 GHz band, PHY link rate, and whether the PC is on a
 * fast direct Phone Hotspot vs a slower shared 2.4 GHz router.
 */
object DesktopNetworkInspector {

    data class NetworkSnapshot(
        val ip: String?,
        val ssid: String?,
        val bandLabel: String,
        val speedMbps: Int?,
        val isLikelyHotspot: Boolean,
        val isOffline: Boolean,
        val pcSupports5Ghz: Boolean = true,
    ) {
        fun headline(): String {
            if (isOffline || ip == null) return "OFFLINE · No Wi-Fi or Hotspot"
            val name = ssid?.takeIf { it.isNotBlank() } ?: "LAN / Ethernet"
            val extras = buildList {
                if (bandLabel.isNotBlank()) add(bandLabel)
                if (speedMbps != null && speedMbps > 0) add("${speedMbps} Mbps")
            }.joinToString(" · ")
            val tag = if (isLikelyHotspot) "HOTSPOT" else "WI-FI"
            return if (extras.isNotBlank()) "$tag: $name ($extras)" else "$tag: $name"
        }

        fun advice(): String {
            if (isOffline || ip == null) {
                return "Connect PC to your phone's Mobile Hotspot (5 GHz if available), or use USB-C cable for max speed."
            }
            if (!pcSupports5Ghz && !bandLabel.contains("5 GHz") && !bandLabel.contains("6 GHz")) {
                return "This PC's Wi-Fi is 2.4 GHz only — use USB-C cable for max speed (35–40+ MB/s)."
            }
            if (isLikelyHotspot && (bandLabel.contains("5 GHz") || bandLabel.contains("6 GHz"))) {
                return "5 GHz Phone Hotspot active (max wireless speed) · USB-C cable also available."
            }
            if (isLikelyHotspot) {
                return "2.4 GHz Hotspot active — switch phone Hotspot to 5 GHz if available, or use USB-C cable for max speed."
            }
            return "Connect PC to your phone's Mobile Hotspot (5 GHz if available) — or use USB-C cable for max speed."
        }
    }

    @Volatile
    private var cachedPc5GhzSupport: Boolean? = null

    private fun detectPc5GhzSupport(os: String): Boolean {
        cachedPc5GhzSupport?.let { return it }
        val supported = when {
            os.contains("linux") -> {
                val iw = runQuick("iw", "list")
                if (iw != null) {
                    iw.contains("5180 MHz") || iw.contains("5200 MHz") || iw.contains("Band 2:")
                } else {
                    true
                }
            }
            os.contains("win") -> {
                val out = runQuick("netsh", "wlan", "show", "drivers")
                if (out != null) {
                    out.contains("802.11a", ignoreCase = true) ||
                        out.contains("802.11ac", ignoreCase = true) ||
                        out.contains("802.11ax", ignoreCase = true)
                } else {
                    true
                }
            }
            else -> true
        }
        cachedPc5GhzSupport = supported
        return supported
    }

    fun inspect(): NetworkSnapshot {
        val ip = LocalNetworkUtil.findLocalIpv4Address()
        if (ip == null) {
            return NetworkSnapshot(
                ip = null,
                ssid = null,
                bandLabel = "",
                speedMbps = null,
                isLikelyHotspot = false,
                isOffline = true,
            )
        }

        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.US)
        val pc5Ghz = detectPc5GhzSupport(os)
        val (ssid, band, rate) = when {
            os.contains("linux") -> inspectLinux()
            os.contains("win") -> inspectWindows()
            os.contains("mac") -> inspectMac()
            else -> Triple(null, "", null)
        }

        val hotspotIp = ip.startsWith("192.168.43.") ||
            ip.startsWith("192.168.49.") ||
            ip.startsWith("192.168.137.") ||
            ip.startsWith("172.20.10.")
        val hotspotName = ssid?.lowercase(Locale.US)?.let { n ->
            n.contains("galaxy") || n.contains("pixel") || n.contains("iphone") ||
                n.contains("android") || n.contains("redmi") || n.contains("poco") ||
                n.contains("oneplus") || n.contains("samsung") || n.contains("realme") ||
                n.contains("xiaomi") || n.contains("hotspot") || n.contains("drop-") ||
                n.contains("direct-")
        } == true

        return NetworkSnapshot(
            ip = ip,
            ssid = ssid,
            bandLabel = band,
            speedMbps = rate,
            isLikelyHotspot = hotspotIp || hotspotName,
            isOffline = false,
            pcSupports5Ghz = pc5Ghz,
        )
    }

    private fun inspectLinux(): Triple<String?, String, Int?> {
        // Primary: nmcli (Pop!_OS, Ubuntu, Fedora, Debian, Arch with NetworkManager)
        val nmOut = runQuick("nmcli", "-t", "-f", "ACTIVE,SSID,FREQ,RATE", "dev", "wifi")
        if (nmOut != null) {
            for (line in nmOut.lines()) {
                if (!line.startsWith("yes:")) continue
                // Format: yes:MySSID:5180 MHz:433 Mbit/s (colons in SSID are escaped as \:)
                val parts = splitEscapedColons(line)
                if (parts.size >= 4) {
                    val ssid = parts[1].ifBlank { null }
                    val freqMhz = parts[2].filter { it.isDigit() }.toIntOrNull()
                    val band = freqToBand(freqMhz)
                    val rate = parts[3].filter { it.isDigit() }.toIntOrNull()
                    return Triple(ssid, band, rate)
                }
            }
        }
        // Fallback: iwgetid
        val ssidFallback = runQuick("iwgetid", "-r")?.trim()?.ifBlank { null }
        return Triple(ssidFallback, "", null)
    }

    private fun inspectWindows(): Triple<String?, String, Int?> {
        val out = runQuick("netsh", "wlan", "show", "interfaces") ?: return Triple(null, "", null)
        var ssid: String? = null
        var band = ""
        var rate: Int? = null
        for (raw in out.lines()) {
            val line = raw.trim()
            if (line.startsWith("SSID", ignoreCase = true) && !line.startsWith("BSSID", ignoreCase = true)) {
                ssid = line.substringAfter(':').trim().ifBlank { null }
            } else if (line.startsWith("Radio type", ignoreCase = true)) {
                val r = line.substringAfter(':').trim()
                band = when {
                    r.contains("802.11ax", true) || r.contains("802.11ac", true) || r.contains("802.11a", true) -> "5 GHz"
                    r.contains("802.11n", true) || r.contains("802.11g", true) -> "2.4 GHz"
                    else -> r
                }
            } else if (line.startsWith("Transmit rate", ignoreCase = true) || line.startsWith("Receive rate", ignoreCase = true)) {
                rate = line.substringAfter(':').trim().substringBefore('.').filter { it.isDigit() }.toIntOrNull()
            }
        }
        return Triple(ssid, band, rate)
    }

    private fun inspectMac(): Triple<String?, String, Int?> {
        val out = runQuick("networksetup", "-getairportnetwork", "en0")
        val ssid = out?.substringAfter(": ", "")?.trim()?.ifBlank { null }
        return Triple(ssid, "", null)
    }

    private fun freqToBand(freqMhz: Int?): String = when {
        freqMhz == null -> ""
        freqMhz >= 5925 -> "6 GHz"
        freqMhz >= 4900 -> "5 GHz"
        freqMhz in 2400..2500 -> "2.4 GHz"
        else -> "${freqMhz} MHz"
    }

    internal fun splitEscapedColons(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length && line[i + 1] == ':') {
                sb.append(':')
                i += 2
            } else if (c == ':') {
                out += sb.toString()
                sb.setLength(0)
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        out += sb.toString()
        return out
    }

    private fun runQuick(vararg cmd: String): String? = runCatching {
        val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val done = proc.waitFor(2, TimeUnit.SECONDS)
        if (!done) {
            proc.destroyForcibly()
            return null
        }
        proc.inputStream.bufferedReader().use { it.readText() }
    }.getOrNull()
}
