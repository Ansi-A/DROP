package dev.drop.app.transfer

import dev.drop.protocol.CompressionMode
import dev.drop.protocol.ProtocolConstants

/**
 * Streaming configuration for DROP transfers.
 * Defaults: 1 MiB reusable chunks, full-duplex pipelined window (8 chunks in flight),
 * 2 pooled buffers (2 MiB bounded RAM), no compression.
 */
data class TransferConfig(
    val chunkSizeBytes: Int = 1024 * 1024,
    val bufferPoolSlots: Int = 2,
    val compression: CompressionMode = CompressionMode.NONE,
    val maxChunkRetries: Int = 3,
    val checkpointIntervalChunks: Int = 8,
    val pipelineWindowChunks: Int = 12,
    val ackFlushIntervalChunks: Int = 4,
) {
    init {
        require(chunkSizeBytes in ProtocolConstants.MIN_CHUNK_SIZE..ProtocolConstants.MAX_CHUNK_SIZE) {
            "chunkSizeBytes must be in ${ProtocolConstants.MIN_CHUNK_SIZE}..${ProtocolConstants.MAX_CHUNK_SIZE}"
        }
        require(bufferPoolSlots in 1..8) { "bufferPoolSlots must be in 1..8" }
        require(maxChunkRetries in 0..10) { "maxChunkRetries must be in 0..10" }
        require(pipelineWindowChunks in 1..32) { "pipelineWindowChunks must be in 1..32" }
        require(ackFlushIntervalChunks in 1..16) { "ackFlushIntervalChunks must be in 1..16" }
    }
}
