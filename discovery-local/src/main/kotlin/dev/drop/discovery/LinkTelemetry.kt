package dev.drop.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager

data class RadioLinkTelemetry(
    val modeLabel: String,
    val bandLabel: String,
    val frequencyMhz: Int,
    val linkSpeedMbps: Int,
    val targetHost: String,
    val hint: String = "",
) {
    fun formatCompact(lanes: Int, tlsProtocol: String): String = buildString {
        append(modeLabel)
        if (bandLabel.isNotBlank()) append(" · ").append(bandLabel)
        if (linkSpeedMbps > 0) append(" · ").append(linkSpeedMbps).append("Mbps PHY")
        if (targetHost.isNotBlank()) append(" · ").append(targetHost)
        append(" · ").append(lanes).append("L ").append(tlsProtocol)
    }
}

object LinkTelemetryInspector {

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun inspect(
        context: Context,
        modeLabel: String,
        targetHost: String,
        knownFrequencyMhz: Int = 0,
    ): RadioLinkTelemetry {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        val freq = if (knownFrequencyMhz > 0) knownFrequencyMhz else (info?.frequency ?: 0)
        val linkMbps = (info?.linkSpeed ?: 0).coerceAtLeast(0)

        val band = when {
            freq >= 5900 -> "6GHz"
            freq >= 4900 -> "5GHz"
            freq in 2400..2500 -> "2.4GHz"
            else -> ""
        }
        val hint = if (freq in 2400..2500) {
            "2.4GHz radio cap (~15 MB/s) — disconnect 2.4GHz router Wi-Fi for 5GHz speed"
        } else {
            ""
        }
        return RadioLinkTelemetry(
            modeLabel = modeLabel,
            bandLabel = band,
            frequencyMhz = freq,
            linkSpeedMbps = linkMbps,
            targetHost = targetHost,
            hint = hint,
        )
    }
}
