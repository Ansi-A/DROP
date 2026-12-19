package dev.drop.discovery

enum class DiscoveryBackend(val label: String) {
    WIFI_AWARE("Wi-Fi Aware"),
    WIFI_DIRECT("Wi-Fi Direct"),
    LAN_NSD("Local LAN"),
    QR_BOOTSTRAP("QR / Direct IP"),
}

data class DeviceCapabilities(
    val sdkInt: Int,
    val hasWifiAwareFeature: Boolean,
    val isWifiAwareAvailable: Boolean,
    val hasWifiDirectFeature: Boolean,
    val hasDiscoveryPermission: Boolean,
    val localIpv4Address: String?,
)

data class DiscoveredPeer(
    val id: String,
    val deviceName: String,
    val host: String,
    val port: Int,
    val backend: DiscoveryBackend,
    val fingerprintPrefix: String = "",
    val hotspotSsid: String = "",
    val hotspotPassword: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
)

data class HotspotInfo(
    val ssid: String,
    val passphrase: String,
    val host: String,
    val is5GhzDirect: Boolean = false,
    val frequencyMhz: Int = 0,
) {
    val bandLabel: String
        get() = when {
            frequencyMhz >= 5900 -> "6 GHz (${frequencyMhz}MHz)"
            frequencyMhz >= 4900 -> "5 GHz (${frequencyMhz}MHz)"
            frequencyMhz in 2400..2500 -> "2.4 GHz (${frequencyMhz}MHz)"
            is5GhzDirect -> "5 GHz Direct"
            else -> "Direct Hotspot"
        }
}

data class DiscoveryState(
    val isActive: Boolean = false,
    val activeBackend: DiscoveryBackend = DiscoveryBackend.QR_BOOTSTRAP,
    val fallbackChain: List<DiscoveryBackend> = listOf(DiscoveryBackend.QR_BOOTSTRAP),
    val fallbackReason: String = "",
    val peers: List<DiscoveredPeer> = emptyList(),
    val bootstrapUri: String? = null,
    val localHost: String? = null,
    val localPort: Int = 0,
    val hotspot: HotspotInfo? = null,
)

/**
 * Deterministic capability fallback resolver:
 *   Wi-Fi Aware (API 29+ data-path & hardware available)
 *     -> Wi-Fi Direct (hardware + permission)
 *     -> LAN NSD (active local IPv4)
 *     -> QR / Direct IP out-of-band bootstrap (always available)
 */
object DiscoveryPolicy {

    data class Resolution(
        val chain: List<DiscoveryBackend>,
        val fallbackReason: String,
    ) {
        val primary: DiscoveryBackend get() = chain.first()
    }

    fun resolve(caps: DeviceCapabilities): Resolution {
        val chain = mutableListOf<DiscoveryBackend>()
        val reasons = mutableListOf<String>()

        if (caps.hasWifiAwareFeature && caps.isWifiAwareAvailable && caps.hasDiscoveryPermission && caps.sdkInt >= 29) {
            chain += DiscoveryBackend.WIFI_AWARE
        } else {
            reasons += when {
                !caps.hasWifiAwareFeature -> "Wi-Fi Aware hardware unsupported"
                caps.sdkInt < 29 -> "Wi-Fi Aware data-path requires Android 10+"
                !caps.hasDiscoveryPermission -> "Nearby Wi-Fi permission not granted"
                else -> "Wi-Fi Aware radio currently unavailable"
            }
        }

        if (caps.hasWifiDirectFeature && caps.hasDiscoveryPermission) {
            chain += DiscoveryBackend.WIFI_DIRECT
        } else if (chain.isEmpty()) {
            reasons += if (!caps.hasWifiDirectFeature) {
                "Wi-Fi Direct unsupported"
            } else {
                "Wi-Fi Direct permission not granted"
            }
        }

        if (!caps.localIpv4Address.isNullOrBlank()) {
            chain += DiscoveryBackend.LAN_NSD
        } else if (chain.isEmpty()) {
            reasons += "No active local LAN IPv4 address"
        }

        chain += DiscoveryBackend.QR_BOOTSTRAP

        return Resolution(
            chain = chain,
            fallbackReason = if (chain.first() == DiscoveryBackend.WIFI_AWARE) "" else reasons.joinToString("; "),
        )
    }
}
