package dev.drop.discovery

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Compact out-of-band bootstrap payload for QR code & deep-link pairing:
 *   drop://v1?h=192.168.1.42&p=49152&n=Pixel-8&fp=0123456789abcdef
 *
 * Also accepts direct `host:port` input for manual LAN fallback.
 */
data class BootstrapPayload(
    val host: String,
    val port: Int,
    val deviceName: String,
    val fingerprintPrefix: String = "",
    val hotspotSsid: String = "",
    val hotspotPassword: String = "",
    val secondaryHost: String = "",
    val secondaryPort: Int = 0,
) {
    init {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port out of range: $port" }
    }

    fun toUriString(): String {
        val encName = URLEncoder.encode(deviceName.take(32), StandardCharsets.UTF_8.name())
        val sb = StringBuilder("drop://v1?h=$host&p=$port&n=$encName")
        if (fingerprintPrefix.isNotBlank()) {
            sb.append("&fp=").append(fingerprintPrefix.take(16).lowercase())
        }
        if (hotspotSsid.isNotBlank()) {
            sb.append("&w=").append(URLEncoder.encode(hotspotSsid, StandardCharsets.UTF_8.name()))
        }
        if (hotspotPassword.isNotBlank()) {
            sb.append("&k=").append(URLEncoder.encode(hotspotPassword, StandardCharsets.UTF_8.name()))
        }
        if (secondaryHost.isNotBlank() && secondaryPort in 1..65535) {
            sb.append("&h2=").append(URLEncoder.encode(secondaryHost, StandardCharsets.UTF_8.name()))
            sb.append("&p2=").append(secondaryPort)
        }
        return sb.toString()
    }

    fun toDiscoveredPeer(backend: DiscoveryBackend = DiscoveryBackend.QR_BOOTSTRAP): DiscoveredPeer =
        DiscoveredPeer(
            id = "$host:$port",
            deviceName = deviceName.ifBlank { host },
            host = host,
            port = port,
            backend = backend,
            fingerprintPrefix = fingerprintPrefix.lowercase(),
            hotspotSsid = hotspotSsid,
            hotspotPassword = hotspotPassword,
        )

    companion object {
        private const val PREFIX = "drop://v1?"

        fun parse(raw: String): BootstrapPayload? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            if (trimmed.startsWith(PREFIX, ignoreCase = true)) {
                val query = trimmed.substring(PREFIX.length)
                val params = HashMap<String, String>()
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val key = pair.substring(0, eq)
                    val value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                    params[key] = value
                }
                val host = params["h"]?.trim().orEmpty()
                val port = params["p"]?.toIntOrNull() ?: return null
                if (host.isEmpty() || host == "127.0.0.1" || host == "localhost" || port !in 1..65535) return null
                val name = params["n"]?.takeIf { it.isNotBlank() } ?: host
                val fp = params["fp"]?.trim()?.lowercase().orEmpty()
                if (fp.isNotEmpty() && !fp.matches(Regex("[0-9a-f]{4,64}"))) return null
                val ssid = params["w"]?.trim().orEmpty()
                val pass = params["k"]?.trim().orEmpty()
                val h2 = params["h2"]?.trim().orEmpty()
                val p2 = params["p2"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
                return BootstrapPayload(host, port, name, fp, ssid, pass, h2, if (h2.isNotBlank()) p2 else 0)
            }

            // Fallback: accept direct "host:port" manual entry
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0 && colonIdx < trimmed.lastIndex) {
                val host = trimmed.substring(0, colonIdx).trim()
                val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull() ?: return null
                if (host.isNotEmpty() && port in 1..65535 && !host.contains("://")) {
                    return BootstrapPayload(host = host, port = port, deviceName = host)
                }
            }
            return null
        }
    }
}
