package dev.drop.app.transfer

import java.util.concurrent.ConcurrentHashMap

/**
 * VAL-NEW-01: Identity-bound peer approval policy.
 *
 * Trust decisions are strictly bound to the peer's authenticated TLS X.509 SHA-256 fingerprint —
 * NEVER to IP addresses such as `127.0.0.1` or `::1`.
 */
class PeerTrustPolicy {

    private val approvedFingerprints = ConcurrentHashMap.newKeySet<String>()

    fun isTrusted(peerFingerprintHex: String, autoAcceptEnabled: Boolean): Boolean {
        if (autoAcceptEnabled) return true
        val clean = peerFingerprintHex.trim().lowercase()
        return clean.length == 64 && clean in approvedFingerprints
    }

    fun approvePeer(peerFingerprintHex: String) {
        val clean = peerFingerprintHex.trim().lowercase()
        if (clean.length == 64) {
            approvedFingerprints += clean
        }
    }

    fun revokePeer(peerFingerprintHex: String) {
        approvedFingerprints.remove(peerFingerprintHex.trim().lowercase())
    }

    fun clearAll() {
        approvedFingerprints.clear()
    }
}
