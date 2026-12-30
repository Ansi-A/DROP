package dev.drop.app.transfer

import dev.drop.protocol.ChunkAckStatus
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.FrameCodec
import dev.drop.protocol.ProtocolConstants
import dev.drop.protocol.ResumeState
import dev.drop.transport.SasCode
import dev.drop.transport.TransportConnection
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class TransferProgress(
    val bytesTransferred: Long,
    val totalBytes: Long,
    val resumedBytes: Long,
    val currentFileName: String,
    val currentFileIndex: Int,
    val totalFiles: Int,
    val verifiedChunks: Int,
    val totalChunks: Int,
    val speedBytesPerSec: Long,
    val elapsedMs: Long,
    val wiredBytesPerSec: Long = 0L,
    val wirelessBytesPerSec: Long = 0L,
    val isDualBonded: Boolean = false,
) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 1f else (bytesTransferred.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)

    val etaSeconds: Long
        get() {
            val remaining = (totalBytes - bytesTransferred).coerceAtLeast(0L)
            return if (speedBytesPerSec > 0L) remaining / speedBytesPerSec else -1L
        }
}

sealed class TransferResult {
    data class Completed(
        val totalFiles: Int,
        val totalBytes: Long,
        val resumedBytes: Long,
        val chunksTransmitted: Int,
        val chunksVerified: Int,
        val elapsedMs: Long,
        val averageBytesPerSec: Long,
        val savedPaths: List<String> = emptyList(),
    ) : TransferResult()

    data class Rejected(val reason: String) : TransferResult()
    data class Cancelled(val reason: String) : TransferResult()
    data class Failed(val message: String, val cause: Throwable? = null) : TransferResult()
}

/**
 * High-throughput, full-duplex pipelined, bounded-memory, resumable file streaming engine
 * over [TransportConnection].
 *
 * Performance & safety guarantees:
 * - Full-duplex sliding window (`pipelineWindowChunks`, default 8) overlaps disk/hash/TLS I/O
 *   with async batched ACKs so Wi-Fi RTT never stalls throughput.
 * - Strictly bounded reusable chunk buffers via [BoundedBufferPool] (no default compression).
 * - Explicit receiver approval before streaming any file bytes.
 * - Per-chunk SHA-256 verification before committing bytes to storage; automatic retry on tamper.
 * - Bitset-based resume negotiation skipping already-verified chunks after disconnects.
 */
class DropTransferEngine(
    val config: TransferConfig = TransferConfig(),
    private val resumeStore: ResumeStore? = null,
    val bufferPool: BoundedBufferPool = BoundedBufferPool(config.chunkSizeBytes, config.bufferPoolSlots),
) {

    fun buildManifest(files: List<OutgoingFileSpec>, chunkSizeBytes: Int = config.chunkSizeBytes): DropFrame.Manifest {
        val entries = files.mapIndexed { idx, spec ->
            DropFrame.FileEntry(
                fileIndex = idx,
                relativePath = spec.displayName,
                sizeBytes = spec.sizeBytes,
                chunkCount = DropFrame.FileEntry.calculateChunkCount(spec.sizeBytes, chunkSizeBytes),
                mimeType = spec.mimeType,
            )
        }
        val transferId = deriveDeterministicTransferId(entries, chunkSizeBytes)
        return DropFrame.Manifest(
            transferId = transferId,
            chunkSizeBytes = chunkSizeBytes,
            compression = config.compression,
            files = entries,
        )
    }

    fun sendFiles(
        connection: TransportConnection,
        localDeviceName: String,
        files: List<OutgoingFileSpec>,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onPeerHandshake: ((peerName: String, sasCode: SasCode) -> Unit)? = null,
        onProgress: ((TransferProgress) -> Unit)? = null,
        onChunkFrameTransform: ((DropFrame.ChunkData, Int) -> DropFrame.ChunkData)? = null,
    ): TransferResult {
        val startMs = System.currentTimeMillis()
        var ackThread: Thread? = null
        try {
            val streamBufSize = (config.chunkSizeBytes / 2).coerceIn(64 * 1024, 512 * 1024)
            val input = DataInputStream(BufferedInputStream(connection.inputStream, streamBufSize))
            val output = DataOutputStream(BufferedOutputStream(connection.outputStream, streamBufSize))

            FrameCodec.writeFrame(
                output,
                DropFrame.Hello(
                    deviceName = localDeviceName,
                    preferredChunkSize = config.chunkSizeBytes,
                ),
            )
            val peerHello = FrameCodec.readFrame(input) as? DropFrame.Hello
                ?: return TransferResult.Failed("Expected HELLO from receiver")
            onPeerHandshake?.invoke(peerHello.deviceName, connection.sasCode)

            val manifest = buildManifest(files, config.chunkSizeBytes)
            FrameCodec.writeFrame(output, manifest)

            val ack = FrameCodec.readFrame(input) as? DropFrame.ManifestAck
                ?: return TransferResult.Failed("Expected MANIFEST_ACK from receiver")
            if (!ack.accepted) {
                return TransferResult.Rejected(ack.rejectReason.ifBlank { "Rejected by receiver" })
            }

            val resumeState = ack.resumeState ?: ResumeState.emptyForManifest(manifest)
            var resumedBytes = 0L
            for (entry in manifest.files) {
                resumedBytes += resumeState.fileBitmaps[entry.fileIndex]
                    ?.verifiedByteCount(entry.sizeBytes, manifest.chunkSizeBytes) ?: 0L
            }

            val totalBytes = manifest.totalBytes
            val totalChunks = manifest.totalChunks
            val initialVerified = resumeState.totalVerifiedChunks()
            val expectedToSend = (totalChunks - initialVerified).coerceAtLeast(0)

            val bytesTransferred = AtomicLong(resumedBytes)
            val verifiedChunks = AtomicInteger(initialVerified)
            val confirmedThisSession = AtomicInteger(0)
            val chunksTransmitted = AtomicInteger(0)

            val inFlightPermits = Semaphore(config.pipelineWindowChunks)
            val retryQueue = ConcurrentLinkedQueue<Pair<Int, Int>>()
            val retryCounts = ConcurrentHashMap<Long, Int>()
            val readerError = AtomicReference<TransferResult?>(null)
            val readerDone = AtomicBoolean(false)

            val fileEntriesByIndex = manifest.files.associateBy { it.fileIndex }

            if (expectedToSend > 0) {
                ackThread = Thread(
                    {
                        try {
                            while (confirmedThisSession.get() < expectedToSend && !cancelFlag.get() && readerError.get() == null) {
                                val response = FrameCodec.readFrame(input)
                                when (response) {
                                    is DropFrame.ChunkAck -> {
                                        val entry = fileEntriesByIndex[response.fileIndex]
                                        when (response.status) {
                                            ChunkAckStatus.OK -> {
                                                val len = entry?.chunkLength(response.chunkIndex, manifest.chunkSizeBytes) ?: 0
                                                val nowBytes = bytesTransferred.addAndGet(len.toLong())
                                                val nowVerified = verifiedChunks.incrementAndGet()
                                                confirmedThisSession.incrementAndGet()
                                                inFlightPermits.release()

                                                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                                                val sentThisSession = (nowBytes - resumedBytes).coerceAtLeast(0L)
                                                onProgress?.invoke(
                                                    TransferProgress(
                                                        bytesTransferred = nowBytes,
                                                        totalBytes = totalBytes,
                                                        resumedBytes = resumedBytes,
                                                        currentFileName = entry?.relativePath ?: "",
                                                        currentFileIndex = response.fileIndex,
                                                        totalFiles = files.size,
                                                        verifiedChunks = nowVerified,
                                                        totalChunks = totalChunks,
                                                        speedBytesPerSec = (sentThisSession * 1000L) / elapsed,
                                                        elapsedMs = elapsed,
                                                    ),
                                                )
                                            }

                                            ChunkAckStatus.HASH_MISMATCH -> {
                                                val key = (response.fileIndex.toLong() shl 32) or (response.chunkIndex.toLong() and 0xFFFFFFFFL)
                                                val attempts = (retryCounts[key] ?: 0) + 1
                                                retryCounts[key] = attempts
                                                if (attempts > config.maxChunkRetries) {
                                                    readerError.set(
                                                        TransferResult.Failed(
                                                            "Chunk ${response.chunkIndex} hash mismatch after $attempts attempts",
                                                        ),
                                                    )
                                                } else {
                                                    retryQueue.add(response.fileIndex to response.chunkIndex)
                                                }
                                                inFlightPermits.release()
                                            }

                                            else -> {
                                                readerError.set(
                                                    TransferResult.Failed(
                                                        "Receiver rejected chunk ${response.chunkIndex} with ${response.status}",
                                                    ),
                                                )
                                                inFlightPermits.release()
                                            }
                                        }
                                    }

                                    is DropFrame.Cancel -> {
                                        readerError.set(TransferResult.Cancelled(response.reason))
                                        inFlightPermits.release(config.pipelineWindowChunks)
                                    }

                                    is DropFrame.ErrorFrame -> {
                                        readerError.set(TransferResult.Failed(response.message))
                                        inFlightPermits.release(config.pipelineWindowChunks)
                                    }

                                    else -> {
                                        readerError.set(TransferResult.Failed("Unexpected response frame: ${response.type}"))
                                        inFlightPermits.release(config.pipelineWindowChunks)
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            if (confirmedThisSession.get() < expectedToSend) {
                                readerError.compareAndSet(
                                    null,
                                    if (cancelFlag.get()) TransferResult.Cancelled("Cancelled")
                                    else TransferResult.Failed(t.message ?: t.javaClass.simpleName, t),
                                )
                            }
                            inFlightPermits.release(config.pipelineWindowChunks)
                        } finally {
                            readerDone.set(true)
                        }
                    },
                    "drop-ack-reader",
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            val chunkBuf = bufferPool.acquire()
            try {
                // Helper to send a single chunk (initial or retry)
                fun transmitChunk(fileIdx: Int, chunkIdx: Int, handle: ReadableFileHandle, attempt: Int, forceFlush: Boolean): TransferResult? {
                    inFlightPermits.acquire()
                    readerError.get()?.let { return it }
                    if (cancelFlag.get()) {
                        runCatching { FrameCodec.writeFrame(output, DropFrame.Cancel(1, "Cancelled by sender")) }
                        return TransferResult.Cancelled("Cancelled by sender")
                    }
                    val entry = manifest.files[fileIdx]
                    val offset = entry.chunkOffset(chunkIdx, manifest.chunkSizeBytes)
                    val expectedLen = entry.chunkLength(chunkIdx, manifest.chunkSizeBytes)
                    val readLen = handle.readAt(offset, chunkBuf, expectedLen)
                    if (readLen != expectedLen) {
                        return TransferResult.Failed(
                            "Short read on ${entry.relativePath} chunk $chunkIdx: read=$readLen expected=$expectedLen",
                        )
                    }
                    val sha256 = ChunkHasher.sha256(chunkBuf, 0, readLen)
                    val baseFrame = DropFrame.ChunkData(
                        header = DropFrame.ChunkHeader(fileIdx, chunkIdx, offset, readLen, sha256),
                        buffer = chunkBuf,
                        bufferOffset = 0,
                    )
                    val outbound = onChunkFrameTransform?.invoke(baseFrame, attempt) ?: baseFrame
                    val shouldFlush = forceFlush ||
                        config.pipelineWindowChunks == 1 ||
                        inFlightPermits.availablePermits() == 0
                    FrameCodec.writeFrame(output, outbound, flush = shouldFlush)
                    chunksTransmitted.incrementAndGet()
                    return null
                }

                // Stream all missing chunks across files
                for ((idx, spec) in files.withIndex()) {
                    val entry = manifest.files[idx]
                    val bitmap = resumeState.fileBitmaps[idx]
                    if (entry.chunkCount == 0) continue

                    spec.openHandle().use { handle ->
                        for (chunkIdx in 0 until entry.chunkCount) {
                            // Drain any pending retries for this same file first
                            while (true) {
                                val nextRetry = retryQueue.peek() ?: break
                                if (nextRetry.first != idx) break
                                retryQueue.poll()
                                val key = (idx.toLong() shl 32) or (nextRetry.second.toLong() and 0xFFFFFFFFL)
                                val attempt = retryCounts[key] ?: 1
                                transmitChunk(idx, nextRetry.second, handle, attempt, forceFlush = true)?.let { return it }
                            }

                            if (bitmap?.isChunkVerified(chunkIdx) == true) continue
                            val isLastOfFile = chunkIdx == entry.chunkCount - 1
                            transmitChunk(idx, chunkIdx, handle, attempt = 0, forceFlush = isLastOfFile)?.let { return it }
                        }
                    }
                }
                output.flush()

                // Wait for all in-flight ACKs and service any late retries
                while (confirmedThisSession.get() < expectedToSend) {
                    readerError.get()?.let { return it }
                    if (cancelFlag.get()) {
                        runCatching { FrameCodec.writeFrame(output, DropFrame.Cancel(1, "Cancelled by sender")) }
                        return TransferResult.Cancelled("Cancelled by sender")
                    }
                    val retry = retryQueue.poll()
                    if (retry != null) {
                        val (rFileIdx, rChunkIdx) = retry
                        val key = (rFileIdx.toLong() shl 32) or (rChunkIdx.toLong() and 0xFFFFFFFFL)
                        val attempt = retryCounts[key] ?: 1
                        files[rFileIdx].openHandle().use { h ->
                            transmitChunk(rFileIdx, rChunkIdx, h, attempt, forceFlush = true)?.let { return it }
                        }
                    } else if (readerDone.get()) {
                        readerError.get()?.let { return it }
                        if (confirmedThisSession.get() < expectedToSend) {
                            return TransferResult.Failed("Connection closed before all chunks were acknowledged")
                        }
                    } else {
                        Thread.sleep(2)
                    }
                }
            } finally {
                bufferPool.release(chunkBuf)
            }

            ackThread?.join(5_000)
            readerError.get()?.let { return it }

            FrameCodec.writeFrame(
                output,
                DropFrame.TransferComplete(manifest.transferId, manifest.files.size, totalBytes),
                flush = true,
            )
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val sentThisSession = (bytesTransferred.get() - resumedBytes).coerceAtLeast(0L)
            return TransferResult.Completed(
                totalFiles = manifest.files.size,
                totalBytes = totalBytes,
                resumedBytes = resumedBytes,
                chunksTransmitted = chunksTransmitted.get(),
                chunksVerified = verifiedChunks.get(),
                elapsedMs = elapsed,
                averageBytesPerSec = (sentThisSession * 1000L) / elapsed,
            )
        } catch (t: Throwable) {
            return if (cancelFlag.get()) {
                TransferResult.Cancelled("Cancelled")
            } else {
                TransferResult.Failed(t.message ?: t.javaClass.simpleName, t)
            }
        } finally {
            ackThread?.interrupt()
        }
    }

    fun receiveFiles(
        connection: TransportConnection,
        localDeviceName: String,
        openTarget: (DropFrame.FileEntry) -> Pair<String, WritableFileHandle>,
        onApprovalRequired: (peerName: String, sasCode: SasCode, manifest: DropFrame.Manifest) -> Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: ((TransferProgress) -> Unit)? = null,
    ): TransferResult {
        val startMs = System.currentTimeMillis()
        val openHandles = HashMap<Int, WritableFileHandle>()
        val savedPaths = ArrayList<String>()
        var currentResume: ResumeState? = null
        var currentDigests: Map<Long, ByteArray>? = null
        try {
            val streamBufSize = (config.chunkSizeBytes / 2).coerceIn(64 * 1024, 512 * 1024)
            val input = DataInputStream(BufferedInputStream(connection.inputStream, streamBufSize))
            val output = DataOutputStream(BufferedOutputStream(connection.outputStream, streamBufSize))

            val peerHello = FrameCodec.readFrame(input) as? DropFrame.Hello
                ?: return TransferResult.Failed("Expected HELLO from sender")
            FrameCodec.writeFrame(
                output,
                DropFrame.Hello(
                    deviceName = localDeviceName,
                    preferredChunkSize = config.chunkSizeBytes,
                ),
            )

            val manifest = FrameCodec.readFrame(input) as? DropFrame.Manifest
                ?: return TransferResult.Failed("Expected MANIFEST from sender")

            val approved = onApprovalRequired(peerHello.deviceName, connection.sasCode, manifest)
            if (!approved) {
                FrameCodec.writeFrame(
                    output,
                    DropFrame.ManifestAck(accepted = false, rejectReason = "Receiver declined transfer"),
                )
                return TransferResult.Rejected("Declined by receiver")
            }

            val loaded = resumeStore?.load(manifest.transferId)
            val resumeState = if (loaded != null && isCompatibleResume(loaded, manifest)) {
                loaded
            } else {
                ResumeState.emptyForManifest(manifest)
            }
            val chunkDigests = resumeStore?.loadChunkDigests(manifest.transferId) ?: HashMap()
            currentResume = resumeState
            currentDigests = chunkDigests

            var resumedBytes = 0L
            for (entry in manifest.files) {
                val (path, handle) = openTarget(entry)
                openHandles[entry.fileIndex] = handle
                savedPaths += path

                // FOR-09: Re-verify every claimed chunk on disk against stored SHA-256 digests
                // (parity with MultiLaneTransferCoordinator / AUD-CRIT-01).
                val bmp = resumeState.fileBitmaps[entry.fileIndex]
                if (bmp != null && bmp.verifiedCount() > 0) {
                    val onDiskSize = handle.existingLengthBytes
                    if (onDiskSize in 0L until entry.sizeBytes) {
                        for (c in 0 until entry.chunkCount) bmp.clearVerified(c)
                    } else if (onDiskSize >= entry.sizeBytes) {
                        val verifyBuf = ByteArray(manifest.chunkSizeBytes)
                        for (c in 0 until entry.chunkCount) {
                            if (!bmp.isChunkVerified(c)) continue
                            val expectedHash = chunkDigests[chunkKey(entry.fileIndex, c)]
                            if (expectedHash == null) {
                                bmp.clearVerified(c)
                                continue
                            }
                            val offset = entry.chunkOffset(c, manifest.chunkSizeBytes)
                            val len = entry.chunkLength(c, manifest.chunkSizeBytes)
                            val read = handle.readBackAt(offset, verifyBuf, len)
                            if (read != len || !ChunkHasher.verifySha256(verifyBuf, 0, len, expectedHash)) {
                                bmp.clearVerified(c)
                            }
                        }
                    }
                }
                resumedBytes += bmp?.verifiedByteCount(entry.sizeBytes, manifest.chunkSizeBytes) ?: 0L
            }

            FrameCodec.writeFrame(
                output,
                DropFrame.ManifestAck(accepted = true, resumeState = resumeState),
            )

            var bytesTransferred = resumedBytes
            var verifiedChunks = resumeState.totalVerifiedChunks()
            var chunksReceivedThisSession = 0
            val totalBytes = manifest.totalBytes
            val totalChunks = manifest.totalChunks
            val fileMap = manifest.files.associateBy { it.fileIndex }

            val chunkBuf = bufferPool.acquire()
            try {
                while (true) {
                    if (cancelFlag.get()) {
                        resumeStore?.save(resumeState)
                        resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                        runCatching { FrameCodec.writeFrame(output, DropFrame.Cancel(1, "Cancelled by receiver"), flush = true) }
                        return TransferResult.Cancelled("Cancelled by receiver")
                    }

                    val frame = FrameCodec.readFrame(input, reusableChunkBuffer = chunkBuf)
                    when (frame) {
                        is DropFrame.ChunkData -> {
                            val h = frame.header
                            val entry = fileMap[h.fileIndex]
                            val bitmap = resumeState.fileBitmaps[h.fileIndex]
                            if (entry == null || bitmap == null || h.chunkIndex !in 0 until entry.chunkCount) {
                                FrameCodec.writeFrame(
                                    output,
                                    DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OUT_OF_RANGE),
                                    flush = true,
                                )
                                continue
                            }
                            val expectedOffset = entry.chunkOffset(h.chunkIndex, manifest.chunkSizeBytes)
                            val expectedLen = entry.chunkLength(h.chunkIndex, manifest.chunkSizeBytes)
                            if (h.offset != expectedOffset || h.dataLength != expectedLen) {
                                FrameCodec.writeFrame(
                                    output,
                                    DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OUT_OF_RANGE),
                                    flush = true,
                                )
                                continue
                            }

                            // Verify SHA-256 BEFORE touching storage!
                            if (!frame.verifyHash()) {
                                FrameCodec.writeFrame(
                                    output,
                                    DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.HASH_MISMATCH),
                                    flush = true,
                                )
                                continue
                            }

                            val handle = openHandles[h.fileIndex]
                                ?: return TransferResult.Failed("Missing output handle for file ${h.fileIndex}")
                            handle.writeAt(h.offset, frame.buffer, h.dataLength)

                            val wasAlreadyVerified = bitmap.isChunkVerified(h.chunkIndex)
                            bitmap.markVerified(h.chunkIndex)
                            chunkDigests[chunkKey(h.fileIndex, h.chunkIndex)] = h.sha256.copyOf()
                            chunksReceivedThisSession++
                            if (!wasAlreadyVerified) {
                                bytesTransferred += h.dataLength
                                verifiedChunks++
                            }

                            if (chunksReceivedThisSession % config.checkpointIntervalChunks == 0) {
                                resumeStore?.save(resumeState)
                                resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                            }

                            FrameCodec.writeFrame(
                                output,
                                DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OK),
                                flush = true,
                            )

                            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            val receivedThisSession = (bytesTransferred - resumedBytes).coerceAtLeast(0L)
                            onProgress?.invoke(
                                TransferProgress(
                                    bytesTransferred = bytesTransferred,
                                    totalBytes = totalBytes,
                                    resumedBytes = resumedBytes,
                                    currentFileName = entry.relativePath,
                                    currentFileIndex = h.fileIndex,
                                    totalFiles = manifest.files.size,
                                    verifiedChunks = verifiedChunks,
                                    totalChunks = totalChunks,
                                    speedBytesPerSec = (receivedThisSession * 1000L) / elapsed,
                                    elapsedMs = elapsed,
                                ),
                            )
                        }

                        is DropFrame.TransferComplete -> {
                            output.flush()
                            if (!resumeState.isTransferComplete()) {
                                resumeStore?.save(resumeState)
                                resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                                return TransferResult.Failed(
                                    "Transfer incomplete: verified $verifiedChunks/$totalChunks chunks",
                                )
                            }
                            val publishedPaths = ArrayList<String>(manifest.files.size)
                            for (idx in manifest.files.indices) {
                                val entry = manifest.files[idx]
                                val handle = openHandles.remove(entry.fileIndex)
                                    ?: return TransferResult.Failed("Missing file handle for ${entry.relativePath}")
                                handle.sync()
                                val committed = handle.commitFinal()
                                runCatching { handle.close() }
                                publishedPaths += committed ?: savedPaths[idx]
                            }
                            resumeStore?.delete(manifest.transferId)
                            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                            val receivedThisSession = (bytesTransferred - resumedBytes).coerceAtLeast(0L)
                            return TransferResult.Completed(
                                totalFiles = manifest.files.size,
                                totalBytes = totalBytes,
                                resumedBytes = resumedBytes,
                                chunksTransmitted = chunksReceivedThisSession,
                                chunksVerified = verifiedChunks,
                                elapsedMs = elapsed,
                                averageBytesPerSec = (receivedThisSession * 1000L) / elapsed,
                                savedPaths = publishedPaths,
                            )
                        }

                        is DropFrame.Cancel -> {
                            resumeStore?.save(resumeState)
                            resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                            runCatching {
                                FrameCodec.writeFrame(output, DropFrame.Cancel(0, "Cancel acknowledged"), flush = true)
                            }
                            return TransferResult.Cancelled(frame.reason.ifBlank { "Cancelled by sender" })
                        }

                        is DropFrame.ErrorFrame -> {
                            resumeStore?.save(resumeState)
                            resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                            return TransferResult.Failed(frame.message)
                        }

                        else -> return TransferResult.Failed("Unexpected frame during transfer: ${frame.type}")
                    }
                }
            } finally {
                bufferPool.release(chunkBuf)
            }
        } catch (t: Throwable) {
            currentResume?.let { state ->
                runCatching { resumeStore?.save(state) }
                currentDigests?.let { d -> runCatching { resumeStore?.saveChunkDigests(state.transferId, d) } }
            }
            return if (cancelFlag.get()) {
                TransferResult.Cancelled("Cancelled")
            } else {
                TransferResult.Failed(t.message ?: t.javaClass.simpleName, t)
            }
        } finally {
            openHandles.values.forEach { runCatching { it.close() } }
        }
    }

    private fun isCompatibleResume(state: ResumeState, manifest: DropFrame.Manifest): Boolean {
        if (!state.transferId.contentEquals(manifest.transferId)) return false
        if (state.chunkSizeBytes != manifest.chunkSizeBytes) return false
        if (state.fileBitmaps.size != manifest.files.size) return false
        return manifest.files.all { entry ->
            state.fileBitmaps[entry.fileIndex]?.totalChunks == entry.chunkCount
        }
    }

    private fun chunkKey(fileIndex: Int, chunkIndex: Int): Long =
        (fileIndex.toLong() shl 32) or (chunkIndex.toLong() and 0xFFFFFFFFL)

    companion object {
        fun deriveDeterministicTransferId(
            files: List<DropFrame.FileEntry>,
            chunkSizeBytes: Int,
        ): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("DROP-v1-TID:$chunkSizeBytes:".toByteArray(StandardCharsets.UTF_8))
            for (f in files) {
                md.update("${f.fileIndex}|${f.relativePath}|${f.sizeBytes}|${f.chunkCount};".toByteArray(StandardCharsets.UTF_8))
            }
            return md.digest().copyOf(ProtocolConstants.TRANSFER_ID_BYTES)
        }
    }
}
