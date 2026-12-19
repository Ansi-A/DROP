package dev.drop.protocol

import java.security.MessageDigest

/**
 * Per-chunk SHA-256 hashing and constant-time digest verification.
 */
object ChunkHasher {

    fun sha256(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid slice: offset=$offset length=$length size=${data.size}"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(data, offset, length)
        return digest.digest()
    }

    fun verifySha256(
        data: ByteArray,
        offset: Int,
        length: Int,
        expectedSha256: ByteArray,
    ): Boolean {
        if (expectedSha256.size != ProtocolConstants.SHA256_BYTES) return false
        val actual = sha256(data, offset, length)
        return MessageDigest.isEqual(actual, expectedSha256)
    }

    fun toHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        val result = ByteArray(hex.length / 2)
        for (i in result.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character in '$hex'" }
            result[i] = ((hi shl 4) or lo).toByte()
        }
        return result
    }
}
