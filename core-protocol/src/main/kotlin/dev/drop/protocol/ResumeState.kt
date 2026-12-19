package dev.drop.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Compact bitset tracking verified chunk indices for a single file.
 */
class ChunkBitmap private constructor(
    val totalChunks: Int,
    private val bits: ByteArray,
) {
    init {
        require(totalChunks >= 0) { "totalChunks must be >= 0" }
        val expectedBytes = requiredByteCount(totalChunks)
        require(bits.size == expectedBytes) {
            "Expected $expectedBytes bitmap bytes for $totalChunks chunks, got ${bits.size}"
        }
    }

    fun isChunkVerified(chunkIndex: Int): Boolean {
        if (chunkIndex < 0 || chunkIndex >= totalChunks) return false
        val byteIdx = chunkIndex ushr 3
        val mask = 1 shl (chunkIndex and 7)
        return (bits[byteIdx].toInt() and mask) != 0
    }

    fun markVerified(chunkIndex: Int) {
        require(chunkIndex in 0 until totalChunks) {
            "chunkIndex=$chunkIndex out of range 0..<$totalChunks"
        }
        val byteIdx = chunkIndex ushr 3
        val mask = 1 shl (chunkIndex and 7)
        bits[byteIdx] = (bits[byteIdx].toInt() or mask).toByte()
    }

    fun clearVerified(chunkIndex: Int) {
        if (chunkIndex !in 0 until totalChunks) return
        val byteIdx = chunkIndex ushr 3
        val mask = 1 shl (chunkIndex and 7)
        bits[byteIdx] = (bits[byteIdx].toInt() and mask.inv()).toByte()
    }

    fun verifiedCount(): Int {
        var count = 0
        for (i in 0 until totalChunks) {
            if (isChunkVerified(i)) count++
        }
        return count
    }

    fun isComplete(): Boolean = verifiedCount() == totalChunks

    fun nextMissingChunk(fromIndex: Int = 0): Int {
        val start = fromIndex.coerceAtLeast(0)
        for (i in start until totalChunks) {
            if (!isChunkVerified(i)) return i
        }
        return -1
    }

    fun missingChunkIndices(): List<Int> {
        val missing = ArrayList<Int>()
        for (i in 0 until totalChunks) {
            if (!isChunkVerified(i)) missing.add(i)
        }
        return missing
    }

    fun verifiedByteCount(fileSizeBytes: Long, chunkSizeBytes: Int): Long {
        if (totalChunks == 0 || fileSizeBytes == 0L) return 0L
        var bytes = 0L
        for (i in 0 until totalChunks) {
            if (isChunkVerified(i)) {
                val offset = i.toLong() * chunkSizeBytes.toLong()
                val remaining = (fileSizeBytes - offset).coerceAtLeast(0L)
                bytes += remaining.coerceAtMost(chunkSizeBytes.toLong())
            }
        }
        return bytes
    }

    fun copyBytes(): ByteArray = bits.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChunkBitmap) return false
        return totalChunks == other.totalChunks && bits.contentEquals(other.bits)
    }

    override fun hashCode(): Int = 31 * totalChunks + bits.contentHashCode()

    companion object {
        fun requiredByteCount(totalChunks: Int): Int =
            if (totalChunks <= 0) 0 else (totalChunks + 7) ushr 3

        fun empty(totalChunks: Int): ChunkBitmap =
            ChunkBitmap(totalChunks, ByteArray(requiredByteCount(totalChunks)))

        fun fromBytes(totalChunks: Int, bytes: ByteArray): ChunkBitmap {
            val copy = bytes.copyOf()
            // Clear any trailing unused bits in the final byte for canonical equality
            val rem = totalChunks and 7
            if (rem != 0 && copy.isNotEmpty()) {
                val validMask = (1 shl rem) - 1
                copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() and validMask).toByte()
            }
            return ChunkBitmap(totalChunks, copy)
        }
    }
}

/**
 * Multi-file transfer resume state mapping each file index to its verified [ChunkBitmap].
 */
data class ResumeState(
    val transferId: ByteArray,
    val chunkSizeBytes: Int,
    val fileBitmaps: Map<Int, ChunkBitmap>,
) {
    init {
        require(transferId.size == ProtocolConstants.TRANSFER_ID_BYTES) {
            "transferId must be ${ProtocolConstants.TRANSFER_ID_BYTES} bytes"
        }
        require(chunkSizeBytes in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
            "chunkSizeBytes out of bounds: $chunkSizeBytes"
        }
    }

    fun isFileComplete(fileIndex: Int): Boolean =
        fileBitmaps[fileIndex]?.isComplete() == true

    fun isTransferComplete(): Boolean =
        fileBitmaps.values.all { it.isComplete() }

    fun totalVerifiedChunks(): Int =
        fileBitmaps.values.sumOf { it.verifiedCount() }

    fun totalChunks(): Int =
        fileBitmaps.values.sumOf { it.totalChunks }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResumeState) return false
        return transferId.contentEquals(other.transferId) &&
            chunkSizeBytes == other.chunkSizeBytes &&
            fileBitmaps == other.fileBitmaps
    }

    override fun hashCode(): Int {
        var result = transferId.contentHashCode()
        result = 31 * result + chunkSizeBytes
        result = 31 * result + fileBitmaps.hashCode()
        return result
    }

    companion object {
        fun emptyForManifest(manifest: DropFrame.Manifest): ResumeState =
            ResumeState(
                transferId = manifest.transferId.copyOf(),
                chunkSizeBytes = manifest.chunkSizeBytes,
                fileBitmaps = manifest.files.associate { entry ->
                    entry.fileIndex to ChunkBitmap.empty(entry.chunkCount)
                },
            )
    }
}

/**
 * Portable binary codec for [ResumeState] used both over the wire in MANIFEST_ACK
 * and for lightweight on-disk resume checkpoints (zero database/ORM required).
 */
object ResumeStateCodec {

    fun encode(state: ResumeState): ByteArray {
        val baos = ByteArrayOutputStream()
        writeTo(state, DataOutputStream(baos))
        return baos.toByteArray()
    }

    fun decode(bytes: ByteArray): ResumeState =
        readFrom(DataInputStream(ByteArrayInputStream(bytes)))

    fun writeTo(state: ResumeState, out: DataOutputStream) {
        out.writeInt(ProtocolConstants.RESUME_MAGIC)
        out.writeByte(ProtocolConstants.RESUME_CODEC_VERSION.toInt())
        out.write(state.transferId)
        out.writeInt(state.chunkSizeBytes)
        val sortedEntries = state.fileBitmaps.entries.sortedBy { it.key }
        out.writeInt(sortedEntries.size)
        for ((fileIndex, bitmap) in sortedEntries) {
            out.writeInt(fileIndex)
            out.writeInt(bitmap.totalChunks)
            val raw = bitmap.copyBytes()
            out.writeInt(raw.size)
            out.write(raw)
        }
    }

    fun readFrom(input: DataInputStream): ResumeState {
        val magic = input.readInt()
        if (magic != ProtocolConstants.RESUME_MAGIC) {
            throw ProtocolException("Invalid resume state magic: 0x${magic.toUInt().toString(16)}")
        }
        val version = input.readByte()
        if (version != ProtocolConstants.RESUME_CODEC_VERSION) {
            throw ProtocolException("Unsupported resume codec version: $version")
        }
        val transferId = ByteArray(ProtocolConstants.TRANSFER_ID_BYTES)
        input.readFully(transferId)
        val chunkSizeBytes = input.readInt()
        if (chunkSizeBytes !in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
            throw ProtocolException("Invalid resume chunk size: $chunkSizeBytes")
        }
        val fileCount = input.readInt()
        if (fileCount < 0 || fileCount > 100_000) {
            throw ProtocolException("Invalid resume file count: $fileCount")
        }
        val bitmaps = LinkedHashMap<Int, ChunkBitmap>(fileCount)
        repeat(fileCount) {
            val fileIndex = input.readInt()
            val totalChunks = input.readInt()
            val rawLen = input.readInt()
            val expectedLen = ChunkBitmap.requiredByteCount(totalChunks)
            if (rawLen != expectedLen) {
                throw ProtocolException("Bitmap byte length mismatch for file $fileIndex: got $rawLen expected $expectedLen")
            }
            val raw = ByteArray(rawLen)
            input.readFully(raw)
            bitmaps[fileIndex] = ChunkBitmap.fromBytes(totalChunks, raw)
        }
        return ResumeState(transferId, chunkSizeBytes, bitmaps)
    }
}
