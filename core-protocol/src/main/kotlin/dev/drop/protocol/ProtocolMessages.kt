package dev.drop.protocol

/**
 * Typed protocol frames for DROP v1 binary transport.
 */
sealed class DropFrame(val type: FrameType) {

    data class Hello(
        val protocolVersion: Int = ProtocolConstants.PROTOCOL_VERSION.toInt(),
        val deviceName: String,
        val capabilities: Int = ProtocolConstants.CAP_RESUME or ProtocolConstants.CAP_MULTI_FILE,
        val preferredChunkSize: Int = ProtocolConstants.DEFAULT_CHUNK_SIZE,
    ) : DropFrame(FrameType.HELLO)

    data class FileEntry(
        val fileIndex: Int,
        val relativePath: String,
        val sizeBytes: Long,
        val chunkCount: Int,
        val mimeType: String = "application/octet-stream",
    ) {
        init {
            require(fileIndex >= 0) { "fileIndex must be >= 0" }
            require(relativePath.isNotBlank()) { "relativePath must not be blank" }
            require(sizeBytes >= 0L) { "sizeBytes must be >= 0" }
            require(chunkCount >= 0) { "chunkCount must be >= 0" }
        }

        fun chunkOffset(chunkIndex: Int, chunkSizeBytes: Int): Long =
            chunkIndex.toLong() * chunkSizeBytes.toLong()

        fun chunkLength(chunkIndex: Int, chunkSizeBytes: Int): Int {
            val offset = chunkOffset(chunkIndex, chunkSizeBytes)
            val remaining = (sizeBytes - offset).coerceAtLeast(0L)
            return remaining.coerceAtMost(chunkSizeBytes.toLong()).toInt()
        }

        companion object {
            const val MAX_FILE_SIZE_BYTES: Long = 1L shl 40 // 1 TiB per file ceiling

            fun calculateChunkCount(sizeBytes: Long, chunkSizeBytes: Int): Int {
                require(sizeBytes in 0L..MAX_FILE_SIZE_BYTES) { "sizeBytes out of bounds: $sizeBytes" }
                require(chunkSizeBytes in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
                    "chunkSizeBytes out of bounds: $chunkSizeBytes"
                }
                if (sizeBytes <= 0L) return 0
                val count = (sizeBytes + chunkSizeBytes.toLong() - 1L) / chunkSizeBytes.toLong()
                require(count in 0L..Int.MAX_VALUE.toLong()) { "chunkCount overflow: $count" }
                return count.toInt()
            }
        }
    }

    data class Manifest(
        val transferId: ByteArray,
        val chunkSizeBytes: Int = ProtocolConstants.DEFAULT_CHUNK_SIZE,
        val compression: CompressionMode = CompressionMode.NONE,
        val files: List<FileEntry>,
    ) : DropFrame(FrameType.MANIFEST) {
        val totalBytes: Long get() = files.sumOf { it.sizeBytes }
        val totalChunks: Int get() = files.sumOf { it.chunkCount }

        init {
            require(transferId.size == ProtocolConstants.TRANSFER_ID_BYTES) {
                "transferId must be ${ProtocolConstants.TRANSFER_ID_BYTES} bytes"
            }
            require(chunkSizeBytes in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
                "chunkSizeBytes out of bounds: $chunkSizeBytes"
            }
            require(files.isNotEmpty() && files.size <= MAX_MANIFEST_FILES) {
                "Manifest file count out of bounds: ${files.size}"
            }
            val seenIndices = HashSet<Int>(files.size)
            for (f in files) {
                require(seenIndices.add(f.fileIndex)) { "Duplicate fileIndex in manifest: ${f.fileIndex}" }
                val expectedChunks = FileEntry.calculateChunkCount(f.sizeBytes, chunkSizeBytes)
                require(f.chunkCount == expectedChunks) {
                    "Chunk count mismatch for file ${f.fileIndex}: got ${f.chunkCount}, expected $expectedChunks"
                }
            }
        }

        companion object {
            const val MAX_MANIFEST_FILES: Int = 10_000
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Manifest) return false
            return transferId.contentEquals(other.transferId) &&
                chunkSizeBytes == other.chunkSizeBytes &&
                compression == other.compression &&
                files == other.files
        }

        override fun hashCode(): Int {
            var result = transferId.contentHashCode()
            result = 31 * result + chunkSizeBytes
            result = 31 * result + compression.hashCode()
            result = 31 * result + files.hashCode()
            return result
        }
    }

    data class ManifestAck(
        val accepted: Boolean,
        val rejectReason: String = "",
        val resumeState: ResumeState? = null,
    ) : DropFrame(FrameType.MANIFEST_ACK)

    data class ChunkHeader(
        val fileIndex: Int,
        val chunkIndex: Int,
        val offset: Long,
        val dataLength: Int,
        val sha256: ByteArray,
    ) {
        init {
            require(fileIndex >= 0) { "fileIndex must be >= 0" }
            require(chunkIndex >= 0) { "chunkIndex must be >= 0" }
            require(offset >= 0L) { "offset must be >= 0" }
            require(dataLength in 0..ProtocolConstants.MAX_CHUNK_SIZE) { "Invalid dataLength: $dataLength" }
            require(sha256.size == ProtocolConstants.SHA256_BYTES) { "sha256 must be 32 bytes" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ChunkHeader) return false
            return fileIndex == other.fileIndex &&
                chunkIndex == other.chunkIndex &&
                offset == other.offset &&
                dataLength == other.dataLength &&
                sha256.contentEquals(other.sha256)
        }

        override fun hashCode(): Int {
            var result = fileIndex
            result = 31 * result + chunkIndex
            result = 31 * result + offset.hashCode()
            result = 31 * result + dataLength
            result = 31 * result + sha256.contentHashCode()
            return result
        }
    }

    class ChunkData(
        val header: ChunkHeader,
        val buffer: ByteArray,
        val bufferOffset: Int = 0,
    ) : DropFrame(FrameType.CHUNK_DATA) {
        init {
            require(bufferOffset >= 0 && bufferOffset + header.dataLength <= buffer.size) {
                "ChunkData buffer too small: offset=$bufferOffset len=${header.dataLength} buf=${buffer.size}"
            }
        }

        fun verifyHash(): Boolean =
            ChunkHasher.verifySha256(buffer, bufferOffset, header.dataLength, header.sha256)

        fun copyData(): ByteArray =
            buffer.copyOfRange(bufferOffset, bufferOffset + header.dataLength)
    }

    data class ChunkAck(
        val fileIndex: Int,
        val chunkIndex: Int,
        val status: ChunkAckStatus,
    ) : DropFrame(FrameType.CHUNK_ACK)

    data class TransferComplete(
        val transferId: ByteArray,
        val totalFiles: Int,
        val totalBytes: Long,
    ) : DropFrame(FrameType.TRANSFER_COMPLETE) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is TransferComplete) return false
            return transferId.contentEquals(other.transferId) &&
                totalFiles == other.totalFiles &&
                totalBytes == other.totalBytes
        }

        override fun hashCode(): Int {
            var result = transferId.contentHashCode()
            result = 31 * result + totalFiles
            result = 31 * result + totalBytes.hashCode()
            return result
        }
    }

    data class Cancel(
        val code: Int = 0,
        val reason: String = "",
    ) : DropFrame(FrameType.CANCEL)

    data class ErrorFrame(
        val code: Int,
        val message: String,
    ) : DropFrame(FrameType.ERROR)
}
