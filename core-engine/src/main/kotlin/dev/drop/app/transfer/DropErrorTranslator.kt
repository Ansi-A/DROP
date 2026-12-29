package dev.drop.app.transfer

/**
 * Translates raw network, TLS, storage, and USB-C exceptions into plain-English
 * explanations with exact "what to do right now" recovery steps for both Android and Desktop.
 */
object DropErrorTranslator {

    data class FriendlyError(
        val title: String,
        val reason: String,
        val actionHint: String,
    ) {
        fun formatCompact(): String = "$title — $actionHint"
        fun formatMultiline(): String = "$reason\n\nWhat to do: $actionHint"
    }

    fun explain(rawMessage: String?, isUsbC: Boolean = false): FriendlyError {
        val msg = rawMessage.orEmpty().trim()
        val low = msg.lowercase()

        return when {
            low.contains("econnrefused") || low.contains("connection refused") -> {
                if (isUsbC || low.contains("127.0.0.1")) {
                    FriendlyError(
                        title = "USB-C tunnel not active on PC",
                        reason = "Your phone tried to reach your PC over USB-C, but the cable tunnel isn't started yet.",
                        actionHint = "On your PC, open DROP -> click USB-C CABLE -> click CONNECT 2-WAY USB-C, then tap Retry.",
                    )
                } else {
                    FriendlyError(
                        title = "Other device isn't listening",
                        reason = "The target device refused the connection because DROP isn't open/ready on that screen.",
                        actionHint = "Keep DROP open on the other device (on Receive / Connected Session), then tap Retry.",
                    )
                }
            }

            low.contains("ehostunreach") || low.contains("enetunreach") || low.contains("no route to host") || low.contains("network is unreachable") -> {
                FriendlyError(
                    title = "Devices are on different networks",
                    reason = "Your phone and PC cannot see each other on the current Wi-Fi or Hotspot.",
                    actionHint = "Turn on Mobile Hotspot on your phone, connect your PC to that exact Hotspot, wait 2 seconds for the QR to update, and scan again.",
                )
            }

            low.contains("timed out") || low.contains("timeout") || low.contains("after 10000ms") -> {
                val crossSubnet = low.contains("failed to connect to /") && low.contains("from /")
                FriendlyError(
                    title = if (crossSubnet) "Wi-Fi router is blocking device-to-device transfers" else "Connection timed out",
                    reason = if (crossSubnet) {
                        "Your university/hostel Wi-Fi has Client Isolation or placed these devices on different subnets."
                    } else {
                        "The other device took too long to respond (weak signal, firewall, or wrong Wi-Fi)."
                    },
                    actionHint = "On the receiver, make sure Location is ON and regular Mobile Hotspot is OFF, then use DROP's Direct Hotspot (or connect both devices to one phone's Hotspot).",
                )
            }

            low.contains("enospc") || low.contains("no space left") || low.contains("disk full") -> {
                FriendlyError(
                    title = "Storage is full",
                    reason = "The receiving device ran out of free disk space while saving the file.",
                    actionHint = "Free up storage on the receiving device, then tap Retry to resume from the exact chunk.",
                )
            }

            low.contains("broken pipe") || low.contains("connection reset") || low.contains("eof") || low.contains("econnaborted") -> {
                FriendlyError(
                    title = "Connection dropped mid-transfer",
                    reason = if (isUsbC) {
                        "The USB-C cable was bumped or unplugged during the transfer."
                    } else {
                        "The Wi-Fi / Hotspot link dropped or the other device closed DROP."
                    },
                    actionHint = "Reconnect and tap Retry — DROP saved your checkpoint and will resume without re-sending finished chunks.",
                )
            }

            low.contains("ssl") || low.contains("tls") || low.contains("handshake") || low.contains("fingerprint") -> {
                FriendlyError(
                    title = "Encrypted link interrupted",
                    reason = "The TLS 1.3 security handshake could not complete ($msg).",
                    actionHint = "Re-scan the latest QR code on the receiver (or reconnect USB-C) and try again.",
                )
            }

            low.contains("adb not found") -> {
                FriendlyError(
                    title = "USB-C driver tool (ADB) not found",
                    reason = "DROP needs Android Platform-Tools (`adb`) on your PC for USB-C Cable mode.",
                    actionHint = "Use Wi-Fi / Phone Hotspot instead, or install Android Platform-Tools on your PC.",
                )
            }

            low.contains("no devices") || low.contains("device not found") || low.contains("unauthorized") -> {
                FriendlyError(
                    title = "USB-C phone not authorized",
                    reason = "Your PC can't talk to the phone over USB-C yet.",
                    actionHint = "Enable USB Debugging in Android Developer Options, unlock your phone, tap 'Allow USB Debugging', then click Connect again.",
                )
            }

            low.contains("permission") || low.contains("eacces") || low.contains("securityexception") -> {
                FriendlyError(
                    title = "Permission needed",
                    reason = "The OS blocked access to a file or network feature.",
                    actionHint = "Grant the requested Storage / Wi-Fi / Nearby Devices permission and try again.",
                )
            }

            else -> FriendlyError(
                title = "Transfer interrupted",
                reason = msg.ifBlank { "An unexpected connection error occurred." },
                actionHint = "Check that both devices stay on the same Hotspot/Wi-Fi (or USB-C) and tap Retry to resume.",
            )
        }
    }
}
