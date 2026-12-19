package dev.drop.protocol

/**
 * Wire constants for DROP v1 binary framing.
 * Pure Kotlin/JVM with zero Android dependencies for desktop/iOS portability.
 */
object ProtocolConstants {
    /** ASCII "DRP1" */
    const val MAGIC: Int = 0x44525031

    /** ASCII "DRPR" for binary ResumeState persistence */
    const val RESUME_MAGIC: Int = 0x44525052

    const val PROTOCOL_VERSION: Byte = 1
    const val RESUME_CODEC_VERSION: Byte = 1

    const val HEADER_BYTES: Int = 12
    const val TRANSFER_ID_BYTES: Int = 16
    const val SHA256_BYTES: Int = 32
    const val CHUNK_HEADER_BYTES: Int = 4 + 4 + 8 + 4 + SHA256_BYTES // 52 bytes

    /** Default chunk size: 256 KiB (configurable up to 4 MiB, no default compression) */
    const val DEFAULT_CHUNK_SIZE: Int = 256 * 1024
    const val MIN_CHUNK_SIZE: Int = 64 * 1024
    const val MAX_CHUNK_SIZE: Int = 4 * 1024 * 1024

    /** Maximum control frame payload size (2 MiB) */
    const val MAX_CONTROL_PAYLOAD_BYTES: Int = 2 * 1024 * 1024

    /** Capability bitflags for HELLO negotiation */
    const val CAP_RESUME: Int = 1 shl 0
    const val CAP_MULTI_FILE: Int = 1 shl 1
    const val CAP_MULTI_LANE: Int = 1 shl 2
}

enum class CompressionMode(val code: Byte) {
    NONE(0);

    companion object {
        fun fromCode(code: Byte): CompressionMode =
            entries.firstOrNull { it.code == code }
                ?: throw ProtocolException("Unsupported compression mode: $code")
    }
}

enum class FrameType(val code: Byte) {
    HELLO(0x01),
    MANIFEST(0x02),
    MANIFEST_ACK(0x03),
    CHUNK_DATA(0x04),
    CHUNK_ACK(0x05),
    TRANSFER_COMPLETE(0x06),
    CANCEL(0x07),
    ERROR(0x08);

    companion object {
        fun fromCode(code: Byte): FrameType =
            entries.firstOrNull { it.code == code }
                ?: throw ProtocolException("Unknown frame type: 0x${code.toUByte().toString(16)}")
    }
}

enum class ChunkAckStatus(val code: Byte) {
    OK(0x00),
    HASH_MISMATCH(0x01),
    OUT_OF_RANGE(0x02),
    IO_ERROR(0x03);

    companion object {
        fun fromCode(code: Byte): ChunkAckStatus =
            entries.firstOrNull { it.code == code }
                ?: throw ProtocolException("Unknown chunk ACK status: $code")
    }
}

class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)
