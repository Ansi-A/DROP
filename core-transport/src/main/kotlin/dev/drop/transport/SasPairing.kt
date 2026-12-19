package dev.drop.transport

import dev.drop.protocol.ChunkHasher
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Human-verifiable Short Authentication String (SAS) derived symmetrically from both peers'
 * ephemeral TLS X.509 certificate SHA-256 fingerprints.
 */
data class SasCode(
    val numeric: String,
    val words: List<String>,
    val digestHex: String,
) {
    val formattedWords: String get() = words.joinToString(" · ")
}

object SasPairing {

    private val DOMAIN_TAG = "DROP-v1-TLS-SAS".toByteArray(StandardCharsets.UTF_8)

    // 64 crisp, phonetically distinct words (6 bits per word -> 24 bits across 4 words + 20-bit numeric)
    private val WORDLIST = arrayOf(
        "acorn", "amber", "anchor", "apple", "atlas", "badge", "basil", "beacon",
        "birch", "bison", "bloom", "breeze", "brook", "cabin", "canyon", "cedar",
        "cider", "cloud", "cobalt", "comet", "coral", "crane", "crest", "cypress",
        "delta", "dune", "eagle", "ember", "falcon", "fern", "fjord", "flint",
        "forest", "frost", "glacier", "granite", "harbor", "hazel", "horizon", "ivory",
        "jasper", "juniper", "kelp", "lagoon", "lantern", "larch", "laurel", "lotus",
        "maple", "meadow", "meteor", "moss", "nebula", "nectar", "oak", "obsidian",
        "olive", "onyx", "orchid", "osprey", "pebble", "pine", "quartz", "summit",
    )

    /**
     * Order-independent SAS derivation: derive(A, B) == derive(B, A).
     */
    fun derive(fingerprintA: ByteArray, fingerprintB: ByteArray): SasCode {
        require(fingerprintA.size == 32 && fingerprintB.size == 32) {
            "SHA-256 fingerprints must be 32 bytes"
        }
        val (first, second) = if (compareUnsigned(fingerprintA, fingerprintB) <= 0) {
            fingerprintA to fingerprintB
        } else {
            fingerprintB to fingerprintA
        }

        val md = MessageDigest.getInstance("SHA-256")
        md.update(DOMAIN_TAG)
        md.update(first)
        md.update(second)
        val hash = md.digest()

        // 6-digit numeric code (000-000 .. 999-999) from first 4 bytes
        val rawInt = ((hash[0].toInt() and 0xFF) shl 24) or
            ((hash[1].toInt() and 0xFF) shl 16) or
            ((hash[2].toInt() and 0xFF) shl 8) or
            (hash[3].toInt() and 0xFF)
        val sixDigits = (rawInt.toLong() and 0xFFFFFFFFL) % 1_000_000L
        val formattedNumeric = String.format("%03d-%03d", sixDigits / 1000L, sixDigits % 1000L)

        // 4 distinct-sounding words from bytes 4..7
        val words = listOf(
            WORDLIST[(hash[4].toInt() and 0xFF) % WORDLIST.size],
            WORDLIST[(hash[5].toInt() and 0xFF) % WORDLIST.size],
            WORDLIST[(hash[6].toInt() and 0xFF) % WORDLIST.size],
            WORDLIST[(hash[7].toInt() and 0xFF) % WORDLIST.size],
        )

        return SasCode(
            numeric = formattedNumeric,
            words = words,
            digestHex = ChunkHasher.toHex(hash).substring(0, 16),
        )
    }

    /**
     * Checks whether a peer certificate fingerprint matches an expected hex prefix
     * (e.g., conveyed out-of-band via QR code bootstrap).
     */
    fun matchesFingerprintPrefix(expectedHexPrefix: String, actualPeerFingerprint: ByteArray): Boolean {
        val clean = expectedHexPrefix.trim().lowercase()
        if (clean.isEmpty() || clean.length > 64) return false
        return ChunkHasher.toHex(actualPeerFingerprint).startsWith(clean)
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val ai = a[i].toInt() and 0xFF
            val bi = b[i].toInt() and 0xFF
            if (ai != bi) return ai - bi
        }
        return 0
    }
}
