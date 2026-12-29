package dev.drop.app.transfer

import dev.drop.protocol.ChunkAckStatus
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.FrameCodec
import dev.drop.protocol.ProtocolConstants
import dev.drop.protocol.ResumeState
import dev.drop.transport.SasCode
import dev.drop.transport.TransportConnection
import dev.drop.transport.TransportServer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Work-stealing Multi-Lane Parallel TLS 1.3 transfer coordinator.
 *
 * - Primary lane (Lane 0) negotiates HELLO, MANIFEST, approval/SAS, and ResumeState.
 * - For transfers with >= [minChunksForMultiLane] missing chunks, opens up to ([maxLanes] - 1)
 *   additional parallel TLS 1.3 sockets to the receiver's server.
 * - All active lanes pull missing `(fileIndex, chunkIndex)` tasks from a shared lock-free queue,
 *   reading/hashing/encrypting/writing concurrently to saturate multi-core CPUs & 5 GHz Wi-Fi.
 * - Fault-tolerant: if a helper lane fails mid-transfer, its unconfirmed chunks are automatically
 *   re-queued and finished by surviving lanes without aborting the transfer.
 */
class MultiLaneTransferCoordinator(
    val config: TransferConfig = TransferConfig(),
    private val resumeStore: ResumeStore? = null,
    val maxLanes: Int = 4,
    val minChunksForMultiLane: Int = 6,
) {
    private val baseEngine = DropTransferEngine(config, resumeStore)

    data class ChunkTask(val fileIndex: Int, val chunkIndex: Int)

    fun sendFiles(
        primaryConnection: TransportConnection,
        localDeviceName: String,
        files: List<OutgoingFileSpec>,
        openHelperConnection: (() -> TransportConnection)? = null,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: ((TransferProgress) -> Unit)? = null,
        onChunkFrameTransform: ((DropFrame.ChunkData, Int) -> DropFrame.ChunkData)? = null,
        onLanesActivated: ((Int) -> Unit)? = null,
    ): TransferResult {
        val startMs = System.currentTimeMillis()
        val helperConnections = java.util.Collections.synchronizedList(mutableListOf<TransportConnection>())
        val workerThreads = mutableListOf<Thread>()
        val transferDone = AtomicBoolean(false)
        val output0Lock = Any()
        val cancelFrameSent = AtomicBoolean(false)
        val peerCancelAcked = AtomicBoolean(false)
        var cancelWatcher: Thread? = null
        try {
            val streamBufSize = config.chunkSizeBytes.coerceIn(128 * 1024, 1024 * 1024)
            val input0 = DataInputStream(BufferedInputStream(primaryConnection.inputStream, streamBufSize))
            val output0 = DataOutputStream(BufferedOutputStream(primaryConnection.outputStream, streamBufSize))

            // VAL-NEW-02: Ordered cancel watcher — closes helper lanes first, atomically flushes
            // DropFrame.Cancel ONCE on Lane 0, and lets the receiver drain buffered chunks and
            // echo Cancel-ACK before primaryConnection is closed (1500ms fallback if peer is dead).
            cancelWatcher = Thread(
                {
                    while (!transferDone.get()) {
                        if (cancelFlag.get()) {
                            synchronized(helperConnections) { helperConnections.toList() }.forEach { runCatching { it.close() } }
                            if (cancelFrameSent.compareAndSet(false, true)) {
                                runCatching {
                                    synchronized(output0Lock) {
                                        FrameCodec.writeFrame(output0, DropFrame.Cancel(1, "Cancelled by sender"), flush = true)
                                    }
                                }
                            }
                            val deadline = System.currentTimeMillis() + 1_500L
                            while (!transferDone.get() && !peerCancelAcked.get() && System.currentTimeMillis() < deadline) {
                                runCatching { Thread.sleep(20) }
                            }
                            if (!transferDone.get()) {
                                runCatching { primaryConnection.close() }
                            }
                            break
                        }
                        try {
                            Thread.sleep(30)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                },
                "drop-send-cancel-watcher",
            ).apply {
                isDaemon = true
                start()
            }

            val localCaps = ProtocolConstants.CAP_RESUME or
                ProtocolConstants.CAP_MULTI_FILE or
                ProtocolConstants.CAP_MULTI_LANE
            FrameCodec.writeFrame(
                output0,
                DropFrame.Hello(
                    deviceName = localDeviceName,
                    capabilities = localCaps,
                    preferredChunkSize = config.chunkSizeBytes,
                ),
            )
            val peerHello = FrameCodec.readFrame(input0) as? DropFrame.Hello
                ?: return TransferResult.Failed("Expected HELLO from receiver")

            val manifest = baseEngine.buildManifest(files, config.chunkSizeBytes)
            FrameCodec.writeFrame(output0, manifest)

            val ack = FrameCodec.readFrame(input0) as? DropFrame.ManifestAck
                ?: return TransferResult.Failed("Expected MANIFEST_ACK from receiver")
            if (!ack.accepted) {
                return TransferResult.Rejected(ack.rejectReason.ifBlank { "Rejected by receiver" })
            }

            val resumeState = ack.resumeState ?: ResumeState.emptyForManifest(manifest)
            var resumedBytes = 0L
            val workQueue = ConcurrentLinkedQueue<ChunkTask>()
            for (entry in manifest.files) {
                val bmp = resumeState.fileBitmaps[entry.fileIndex]
                resumedBytes += bmp?.verifiedByteCount(entry.sizeBytes, manifest.chunkSizeBytes) ?: 0L
                for (c in 0 until entry.chunkCount) {
                    if (bmp?.isChunkVerified(c) != true) {
                        workQueue.add(ChunkTask(entry.fileIndex, c))
                    }
                }
            }

            val totalBytes = manifest.totalBytes
            val totalChunks = manifest.totalChunks
            val initialVerified = resumeState.totalVerifiedChunks()
            val expectedToSend = workQueue.size

            val bytesTransferred = AtomicLong(resumedBytes)
            val verifiedChunks = AtomicInteger(initialVerified)
            val confirmedThisSession = AtomicInteger(0)
            val chunksTransmitted = AtomicInteger(0)
            val retryCounts = ConcurrentHashMap<Long, Int>()
            val fatalError = AtomicReference<TransferResult?>(null)

            val peerSupportsMultiLane = (peerHello.capabilities and ProtocolConstants.CAP_MULTI_LANE) != 0
            val targetLanes = when {
                expectedToSend >= 50 -> maxLanes.coerceAtMost(6)
                expectedToSend >= minChunksForMultiLane -> maxLanes.coerceAtMost(4)
                else -> 1
            }
            val desiredHelpers = if (openHelperConnection != null && peerSupportsMultiLane && targetLanes > 1) {
                targetLanes - 1
            } else {
                0
            }

            val tidHex = ChunkHasher.toHex(manifest.transferId)
            val laneStreams = mutableListOf<Triple<Int, DataInputStream, DataOutputStream>>()
            laneStreams += Triple(0, input0, output0)

            for (laneId in 1..desiredHelpers) {
                runCatching {
                    val helperConn = openHelperConnection!!.invoke()
                    // FOR-04: Pin every sender-side helper lane to the primary lane's TLS peer certificate fingerprint.
                    // Never transmit frames or admit a helper connection whose peer identity differs from Lane 0.
                    if (helperConn.peerFingerprintSha256.isEmpty() ||
                        !helperConn.peerFingerprintSha256.contentEquals(primaryConnection.peerFingerprintSha256)
                    ) {
                        runCatching { helperConn.close() }
                        return@runCatching
                    }
                    val hIn = DataInputStream(BufferedInputStream(helperConn.inputStream, streamBufSize))
                    val hOut = DataOutputStream(BufferedOutputStream(helperConn.outputStream, streamBufSize))
                    FrameCodec.writeFrame(
                        hOut,
                        DropFrame.Hello(
                            deviceName = "$HELPER_PREFIX$tidHex:$laneId",
                            capabilities = localCaps,
                            preferredChunkSize = config.chunkSizeBytes,
                        ),
                    )
                    val hReply = FrameCodec.readFrame(hIn) as? DropFrame.Hello
                    if (hReply?.deviceName == HELPER_ACK_NAME) {
                        helperConnections += helperConn
                        laneStreams += Triple(laneId, hIn, hOut)
                    } else {
                        runCatching { helperConn.close() }
                    }
                }
            }
            onLanesActivated?.invoke(laneStreams.size)

            val activeLaneCount = AtomicInteger(laneStreams.size)
            val congestion = AdaptiveCongestionController(
                maxLanes = laneStreams.size,
                initialLanes = laneStreams.size.coerceAtMost(2).coerceAtLeast(1),
            )
            val fileEntriesByIndex = manifest.files.associateBy { it.fileIndex }

            if (expectedToSend > 0) {
                val doneLatch = CountDownLatch(laneStreams.size)
                for ((laneId, laneIn, laneOut) in laneStreams) {
                    val isHelper = laneId > 0
                    val t = Thread(
                        {
                            runSenderLane(
                                laneId = laneId,
                                isHelper = isHelper,
                                laneIn = laneIn,
                                laneOut = laneOut,
                                laneOutLock = if (laneId == 0) output0Lock else Any(),
                                files = files,
                                manifest = manifest,
                                fileEntriesByIndex = fileEntriesByIndex,
                                workQueue = workQueue,
                                retryCounts = retryCounts,
                                expectedToSend = expectedToSend,
                                confirmedThisSession = confirmedThisSession,
                                chunksTransmitted = chunksTransmitted,
                                bytesTransferred = bytesTransferred,
                                verifiedChunks = verifiedChunks,
                                resumedBytes = resumedBytes,
                                totalBytes = totalBytes,
                                totalChunks = totalChunks,
                                startMs = startMs,
                                activeLaneCount = activeLaneCount,
                                congestion = congestion,
                                cancelFlag = cancelFlag,
                                peerCancelAcked = peerCancelAcked,
                                fatalError = fatalError,
                                onProgress = onProgress,
                                onChunkFrameTransform = onChunkFrameTransform,
                            )
                            doneLatch.countDown()
                        },
                        "drop-send-lane-$laneId",
                    )
                    t.isDaemon = true
                    t.priority = Thread.MAX_PRIORITY
                    workerThreads += t
                    t.start()
                }
                doneLatch.await()
            }

            if (cancelFlag.get()) {
                synchronized(helperConnections) { helperConnections.toList() }.forEach { runCatching { it.close() } }
                if (cancelFrameSent.compareAndSet(false, true)) {
                    runCatching {
                        synchronized(output0Lock) {
                            FrameCodec.writeFrame(output0, DropFrame.Cancel(1, "Cancelled by sender"), flush = true)
                        }
                    }
                }
                // Wait for the receiver to drain buffered chunks and acknowledge Cancel (or close)
                // so the caller's socket close never races ahead of the receiver reading DropFrame.Cancel.
                if (!peerCancelAcked.get()) {
                    val ackDeadline = System.currentTimeMillis() + 1_200L
                    runCatching {
                        while (!peerCancelAcked.get() && System.currentTimeMillis() < ackDeadline) {
                            val reply = FrameCodec.readFrame(input0)
                            if (reply is DropFrame.Cancel) {
                                peerCancelAcked.set(true)
                                break
                            }
                        }
                    }
                }
                return TransferResult.Cancelled("Cancelled by sender")
            }
            fatalError.get()?.let { return it }
            if (confirmedThisSession.get() < expectedToSend) {
                return TransferResult.Failed(
                    "Incomplete transfer: confirmed ${confirmedThisSession.get()}/$expectedToSend chunks",
                )
            }

            FrameCodec.writeFrame(
                output0,
                DropFrame.TransferComplete(manifest.transferId, manifest.files.size, totalBytes),
                flush = true,
            )
            // Wait briefly for receiver's TransferComplete ACK (or clean EOF) so we never tear down
            // TLS while the receiver is still committing final files.
            runCatching { FrameCodec.readFrame(input0) }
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
            transferDone.set(true)
            cancelWatcher?.interrupt()
            synchronized(helperConnections) { helperConnections.toList() }.forEach { runCatching { it.close() } }
            workerThreads.forEach { it.interrupt() }
        }
    }

    private fun runSenderLane(
        laneId: Int,
        isHelper: Boolean,
        laneIn: DataInputStream,
        laneOut: DataOutputStream,
        laneOutLock: Any,
        files: List<OutgoingFileSpec>,
        manifest: DropFrame.Manifest,
        fileEntriesByIndex: Map<Int, DropFrame.FileEntry>,
        workQueue: ConcurrentLinkedQueue<ChunkTask>,
        retryCounts: ConcurrentHashMap<Long, Int>,
        expectedToSend: Int,
        confirmedThisSession: AtomicInteger,
        chunksTransmitted: AtomicInteger,
        bytesTransferred: AtomicLong,
        verifiedChunks: AtomicInteger,
        resumedBytes: Long,
        totalBytes: Long,
        totalChunks: Int,
        startMs: Long,
        activeLaneCount: AtomicInteger,
        congestion: AdaptiveCongestionController,
        cancelFlag: AtomicBoolean,
        peerCancelAcked: AtomicBoolean,
        fatalError: AtomicReference<TransferResult?>,
        onProgress: ((TransferProgress) -> Unit)?,
        onChunkFrameTransform: ((DropFrame.ChunkData, Int) -> DropFrame.ChunkData)?,
    ) {
        val inFlight = ConcurrentHashMap<Long, ChunkTask>()
        val sentAtNs = ConcurrentHashMap<Long, Long>()
        val windowSize = config.pipelineWindowChunks.coerceAtLeast(1)
        val permits = Semaphore(windowSize)
        val laneFailed = AtomicBoolean(false)
        val laneWriterDone = AtomicBoolean(false)
        val openHandles = HashMap<Int, ReadableFileHandle>()

        val ackReader = Thread(
            {
                try {
                    while (!cancelFlag.get() && fatalError.get() == null && !laneFailed.get()) {
                        if (inFlight.isEmpty()) {
                            if (laneWriterDone.get()) break
                            Thread.sleep(2)
                            continue
                        }
                        val response = FrameCodec.readFrame(laneIn)
                        when (response) {
                            is DropFrame.ChunkAck -> {
                                val key = chunkKey(response.fileIndex, response.chunkIndex)
                                val task = inFlight.remove(key)
                                val startedNs = sentAtNs.remove(key)
                                permits.release()
                                when (response.status) {
                                    ChunkAckStatus.OK -> {
                                        val entry = fileEntriesByIndex[response.fileIndex]
                                        val len = entry?.chunkLength(response.chunkIndex, manifest.chunkSizeBytes) ?: 0
                                        if (startedNs != null) {
                                            val rttMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                                            congestion.onChunkAck(rttMs, len)
                                        }
                                        val nowBytes = bytesTransferred.addAndGet(len.toLong())
                                        val nowVerified = verifiedChunks.incrementAndGet()
                                        confirmedThisSession.incrementAndGet()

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
                                        congestion.onCongestionSignal()
                                        val attempts = retryCounts.merge(key, 1, Int::plus) ?: 1
                                        if (attempts > config.maxChunkRetries) {
                                            fatalError.compareAndSet(
                                                null,
                                                TransferResult.Failed("Chunk ${response.chunkIndex} failed SHA-256 after $attempts retries"),
                                            )
                                        } else if (task != null) {
                                            workQueue.add(task)
                                        }
                                    }

                                    else -> {
                                        fatalError.compareAndSet(
                                            null,
                                            TransferResult.Failed("Receiver rejected chunk ${response.chunkIndex}: ${response.status}"),
                                        )
                                    }
                                }
                            }

                            is DropFrame.Cancel -> {
                                peerCancelAcked.set(true)
                                fatalError.compareAndSet(null, TransferResult.Cancelled(response.reason))
                                laneFailed.set(true)
                                permits.release(windowSize)
                            }

                            is DropFrame.ErrorFrame -> {
                                fatalError.compareAndSet(null, TransferResult.Failed(response.message))
                                laneFailed.set(true)
                                permits.release(windowSize)
                            }

                            else -> {
                                laneFailed.set(true)
                                permits.release(windowSize)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (!laneWriterDone.get() || inFlight.isNotEmpty()) {
                        laneFailed.set(true)
                        // Re-queue any unconfirmed chunks so surviving lanes finish seamlessly!
                        inFlight.values.forEach { workQueue.add(it) }
                        inFlight.clear()
                        if (!isHelper || activeLaneCount.get() <= 1) {
                            fatalError.compareAndSet(
                                null,
                                if (cancelFlag.get()) TransferResult.Cancelled("Cancelled")
                                else TransferResult.Failed(t.message ?: t.javaClass.simpleName, t),
                            )
                        }
                    }
                    permits.release(windowSize)
                }
            },
            "drop-ack-lane-$laneId",
        ).apply {
            isDaemon = true
            start()
        }

        val chunkBuf = ByteArray(config.chunkSizeBytes)
        try {
            while (!cancelFlag.get() && fatalError.get() == null && !laneFailed.get()) {
                // Adaptive congestion gate: pause helper lanes when Wi-Fi is congested so we avoid bufferbloat
                if (!congestion.isLaneAllowed(laneId)) {
                    if (confirmedThisSession.get() >= expectedToSend) break
                    if (inFlight.isNotEmpty()) {
                        synchronized(laneOutLock) { laneOut.flush() }
                    }
                    Thread.sleep(20)
                    continue
                }
                val task = workQueue.poll()
                if (task == null) {
                    if (confirmedThisSession.get() >= expectedToSend) break
                    if (inFlight.isNotEmpty()) {
                        synchronized(laneOutLock) { laneOut.flush() }
                    }
                    Thread.sleep(2)
                    continue
                }

                if (!permits.tryAcquire(30, TimeUnit.SECONDS)) {
                    workQueue.add(task)
                    break
                }
                if (cancelFlag.get() || fatalError.get() != null || laneFailed.get()) {
                    workQueue.add(task)
                    break
                }

                val entry = fileEntriesByIndex[task.fileIndex]!!
                val handle = openHandles.getOrPut(task.fileIndex) {
                    if (openHandles.size >= 16) {
                        val evictKey = openHandles.keys.first()
                        runCatching { openHandles.remove(evictKey)?.close() }
                    }
                    files[task.fileIndex].openHandle()
                }
                val offset = entry.chunkOffset(task.chunkIndex, manifest.chunkSizeBytes)
                val expectedLen = entry.chunkLength(task.chunkIndex, manifest.chunkSizeBytes)
                val readLen = handle.readAt(offset, chunkBuf, expectedLen)
                if (readLen != expectedLen) {
                    fatalError.compareAndSet(
                        null,
                        TransferResult.Failed("Short read on ${entry.relativePath} chunk ${task.chunkIndex}"),
                    )
                    break
                }
                val sha256 = ChunkHasher.sha256(chunkBuf, 0, readLen)
                val key = chunkKey(task.fileIndex, task.chunkIndex)
                val attempt = retryCounts[key] ?: 0
                inFlight[key] = task
                sentAtNs[key] = System.nanoTime()

                val baseFrame = DropFrame.ChunkData(
                    header = DropFrame.ChunkHeader(task.fileIndex, task.chunkIndex, offset, readLen, sha256),
                    buffer = chunkBuf,
                    bufferOffset = 0,
                )
                val outbound = onChunkFrameTransform?.invoke(baseFrame, attempt) ?: baseFrame
                val shouldFlush = congestion.isCongested || permits.availablePermits() == 0 || workQueue.isEmpty()
                synchronized(laneOutLock) {
                    FrameCodec.writeFrame(laneOut, outbound, flush = shouldFlush)
                }
                chunksTransmitted.incrementAndGet()
            }

            if (!laneFailed.get()) {
                synchronized(laneOutLock) { laneOut.flush() }
                // Wait for this lane's in-flight ACKs to drain
                while (inFlight.isNotEmpty() && !laneFailed.get() && !cancelFlag.get() && fatalError.get() == null) {
                    Thread.sleep(2)
                }
                if (isHelper && !laneFailed.get() && fatalError.get() == null) {
                    runCatching {
                        FrameCodec.writeFrame(laneOut, DropFrame.Cancel(0, HELPER_DONE_REASON), flush = true)
                    }
                }
            }
        } catch (t: Throwable) {
            laneFailed.set(true)
            congestion.onCongestionSignal()
            inFlight.values.forEach { workQueue.add(it) }
            inFlight.clear()
            if (!isHelper || activeLaneCount.get() <= 1) {
                fatalError.compareAndSet(
                    null,
                    if (cancelFlag.get()) TransferResult.Cancelled("Cancelled")
                    else TransferResult.Failed(t.message ?: t.javaClass.simpleName, t),
                )
            }
        } finally {
            laneWriterDone.set(true)
            activeLaneCount.decrementAndGet()
            ackReader.join(3_000)
            openHandles.values.forEach { runCatching { it.close() } }
        }
    }

    fun receiveFiles(
        server: TransportServer,
        primaryConnection: TransportConnection,
        localDeviceName: String,
        openTarget: (DropFrame.FileEntry) -> Pair<String, WritableFileHandle>,
        onApprovalRequired: (peerName: String, sasCode: SasCode, manifest: DropFrame.Manifest) -> Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: ((TransferProgress) -> Unit)? = null,
    ): TransferResult {
        val startMs = System.currentTimeMillis()
        val openHandles = ConcurrentHashMap<Int, WritableFileHandle>()
        val savedPaths = ArrayList<String>()
        val resumeLock = Any()
        var currentResume: ResumeState? = null
        val transferDone = AtomicBoolean(false)
        val helperThreads = mutableListOf<Thread>()
        val helperConnections = java.util.Collections.synchronizedList(mutableListOf<TransportConnection>())
        val remoteCancelReason = AtomicReference<String?>(null)
        val output0Lock = Any()
        val cancelFrameSent = AtomicBoolean(false)
        var helperAcceptor: Thread? = null
        var cancelWatcher: Thread? = null
        var manifestReceived = false

        try {
            val streamBufSize = config.chunkSizeBytes.coerceIn(128 * 1024, 1024 * 1024)
            val input0 = DataInputStream(BufferedInputStream(primaryConnection.inputStream, streamBufSize))
            val output0 = DataOutputStream(BufferedOutputStream(primaryConnection.outputStream, streamBufSize))

            val peerHello = FrameCodec.readFrame(input0) as? DropFrame.Hello
                ?: return TransferResult.Failed("Expected HELLO from sender")

            val localCaps = ProtocolConstants.CAP_RESUME or
                ProtocolConstants.CAP_MULTI_FILE or
                ProtocolConstants.CAP_MULTI_LANE

            // Stray late helper-lane socket arriving after a transfer finished -> ignore silently so it
            // NEVER overwrites the Completed screen with EOFException.
            if (peerHello.deviceName.startsWith(HELPER_PREFIX)) {
                return TransferResult.Cancelled(HEARTBEAT_RESULT_REASON)
            }

            // Lightweight session liveness ping — replies silently without triggering UI/approval
            if (peerHello.deviceName == PING_NAME) {
                FrameCodec.writeFrame(
                    output0,
                    DropFrame.Hello(deviceName = PONG_NAME, capabilities = localCaps),
                    flush = true,
                )
                return TransferResult.Cancelled(HEARTBEAT_RESULT_REASON)
            }

            // Instant 2-way QR pairing handshake (no dummy file needed to unlock PC -> Phone sending)
            if (peerHello.deviceName.startsWith(PAIR_PREFIX)) {
                val pairedName = peerHello.deviceName.removePrefix(PAIR_PREFIX).ifBlank { "DROP Peer" }
                FrameCodec.writeFrame(
                    output0,
                    DropFrame.Hello(deviceName = "$PAIR_ACK_PREFIX$localDeviceName", capabilities = localCaps),
                    flush = true,
                )
                return TransferResult.Cancelled("$PAIR_RESULT_PREFIX$pairedName")
            }

            cancelWatcher = Thread(
                {
                    while (!transferDone.get()) {
                        if (cancelFlag.get()) {
                            synchronized(helperConnections) { helperConnections.toList() }.forEach { runCatching { it.close() } }
                            if (cancelFrameSent.compareAndSet(false, true)) {
                                runCatching {
                                    synchronized(output0Lock) {
                                        FrameCodec.writeFrame(output0, DropFrame.Cancel(1, "Cancelled by receiver"), flush = true)
                                    }
                                }
                            }
                            val deadline = System.currentTimeMillis() + 1_500L
                            while (!transferDone.get() && System.currentTimeMillis() < deadline) {
                                runCatching { Thread.sleep(20) }
                            }
                            if (!transferDone.get()) {
                                runCatching { primaryConnection.close() }
                            }
                            break
                        }
                        try {
                            Thread.sleep(30)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                },
                "drop-recv-cancel-watcher",
            ).apply {
                isDaemon = true
                start()
            }

            FrameCodec.writeFrame(
                output0,
                DropFrame.Hello(
                    deviceName = localDeviceName,
                    capabilities = localCaps,
                    preferredChunkSize = config.chunkSizeBytes,
                ),
            )

            val manifest = FrameCodec.readFrame(input0) as? DropFrame.Manifest
                ?: return TransferResult.Failed("Expected MANIFEST from sender")
            manifestReceived = true

            val approved = onApprovalRequired(peerHello.deviceName, primaryConnection.sasCode, manifest)
            if (!approved) {
                FrameCodec.writeFrame(
                    output0,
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
            var currentDigests: Map<Long, ByteArray> = chunkDigests

            val lazyHandles = manifest.files.size > 32
            val publishedByIndex = ConcurrentHashMap<Int, String>()
            val handleOpenLock = Any()

            var resumedBytes = 0L
            for (entry in manifest.files) {
                val bmp = resumeState.fileBitmaps[entry.fileIndex]
                val needsVerify = bmp != null && bmp.verifiedCount() > 0
                if (!lazyHandles || needsVerify) {
                    val (path, handle) = openTarget(entry)
                    if (!lazyHandles) {
                        openHandles[entry.fileIndex] = handle
                    }
                    savedPaths += path

                    // AUD-CRIT-01: Never blindly trust on-disk .resume bitmaps!
                    // Re-verify every claimed chunk against the actual partial file on disk + stored SHA-256 digest.
                    if (needsVerify && bmp != null) {
                        val onDiskSize = handle.existingLengthBytes
                        if (onDiskSize in 0L until entry.sizeBytes) {
                            // Partial file was deleted or truncated -> invalidate all claimed chunks
                            for (c in 0 until entry.chunkCount) bmp.clearVerified(c)
                        } else if (onDiskSize >= entry.sizeBytes) {
                            val verifyBuf = ByteArray(manifest.chunkSizeBytes)
                            for (c in 0 until entry.chunkCount) {
                                if (!bmp.isChunkVerified(c)) continue
                                val expectedHash = chunkDigests[chunkKey(entry.fileIndex, c)]
                                if (expectedHash == null) {
                                    // No stored digest -> cannot prove on-disk bytes match; re-request chunk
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
                    if (lazyHandles) {
                        runCatching { handle.close() }
                    }
                } else {
                    savedPaths += entry.relativePath
                }
                resumedBytes += bmp?.verifiedByteCount(entry.sizeBytes, manifest.chunkSizeBytes) ?: 0L
            }

            FrameCodec.writeFrame(
                output0,
                DropFrame.ManifestAck(accepted = true, resumeState = resumeState),
            )

            val bytesTransferred = AtomicLong(resumedBytes)
            val verifiedChunks = AtomicInteger(resumeState.totalVerifiedChunks())
            val chunksReceivedThisSession = AtomicInteger(0)
            val totalBytes = manifest.totalBytes
            val totalChunks = manifest.totalChunks
            val fileMap = manifest.files.associateBy { it.fileIndex }
            val expectedPrefix = "$HELPER_PREFIX${ChunkHasher.toHex(manifest.transferId)}:"

            fun handleIncomingChunk(frame: DropFrame.ChunkData, out: DataOutputStream, outLock: Any, laneReceivedCount: Int): Boolean {
                val h = frame.header
                val entry = fileMap[h.fileIndex]
                val bitmap = resumeState.fileBitmaps[h.fileIndex]
                if (entry == null || bitmap == null || h.chunkIndex !in 0 until entry.chunkCount) {
                    synchronized(outLock) {
                        FrameCodec.writeFrame(out, DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OUT_OF_RANGE), flush = true)
                    }
                    return false
                }
                val expectedOffset = entry.chunkOffset(h.chunkIndex, manifest.chunkSizeBytes)
                val expectedLen = entry.chunkLength(h.chunkIndex, manifest.chunkSizeBytes)
                if (h.offset != expectedOffset || h.dataLength != expectedLen) {
                    synchronized(outLock) {
                        FrameCodec.writeFrame(out, DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OUT_OF_RANGE), flush = true)
                    }
                    return false
                }
                if (!frame.verifyHash()) {
                    synchronized(outLock) {
                        FrameCodec.writeFrame(out, DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.HASH_MISMATCH), flush = true)
                    }
                    return false
                }

                val handle = if (!lazyHandles) {
                    openHandles[h.fileIndex] ?: return false
                } else if (entry.chunkCount <= 1) {
                    val (path, tmpHandle) = openTarget(entry)
                    try {
                        tmpHandle.writeAt(h.offset, frame.buffer, h.dataLength)
                        tmpHandle.sync()
                        val committed = tmpHandle.commitFinal()
                        publishedByIndex[h.fileIndex] = committed ?: path
                    } finally {
                        runCatching { tmpHandle.close() }
                    }
                    null
                } else {
                    synchronized(handleOpenLock) {
                        openHandles.getOrPut(h.fileIndex) { openTarget(entry).second }
                    }
                }
                // Lock-free positional write: FileChannel.write(ByteBuffer, offset) uses thread-safe pwrite()
                handle?.writeAt(h.offset, frame.buffer, h.dataLength)

                val nowVerified: Int
                val nowBytes: Long
                val fileComplete: Boolean
                val sessionChunks = chunksReceivedThisSession.incrementAndGet()
                synchronized(resumeLock) {
                    val wasAlreadyVerified = bitmap.isChunkVerified(h.chunkIndex)
                    bitmap.markVerified(h.chunkIndex)
                    chunkDigests[chunkKey(h.fileIndex, h.chunkIndex)] = h.sha256.copyOf()
                    if (!wasAlreadyVerified) {
                        nowBytes = bytesTransferred.addAndGet(h.dataLength.toLong())
                        nowVerified = verifiedChunks.incrementAndGet()
                    } else {
                        nowBytes = bytesTransferred.get()
                        nowVerified = verifiedChunks.get()
                    }
                    fileComplete = bitmap.isComplete()
                    if (sessionChunks % config.checkpointIntervalChunks == 0) {
                        resumeStore?.save(resumeState)
                        resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                    }
                }
                if (fileComplete && lazyHandles && handle != null) {
                    synchronized(handleOpenLock) {
                        openHandles.remove(h.fileIndex)?.let { doneHandle ->
                            doneHandle.sync()
                            val committed = doneHandle.commitFinal()
                            publishedByIndex[h.fileIndex] = committed ?: entry.relativePath
                            runCatching { doneHandle.close() }
                        }
                    }
                }

                synchronized(outLock) {
                    FrameCodec.writeFrame(
                        out,
                        DropFrame.ChunkAck(h.fileIndex, h.chunkIndex, ChunkAckStatus.OK),
                        flush = true,
                    )
                }

                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val receivedThisSession = (nowBytes - resumedBytes).coerceAtLeast(0L)
                onProgress?.invoke(
                    TransferProgress(
                        bytesTransferred = nowBytes,
                        totalBytes = totalBytes,
                        resumedBytes = resumedBytes,
                        currentFileName = entry.relativePath,
                        currentFileIndex = h.fileIndex,
                        totalFiles = manifest.files.size,
                        verifiedChunks = nowVerified,
                        totalChunks = totalChunks,
                        speedBytesPerSec = (receivedThisSession * 1000L) / elapsed,
                        elapsedMs = elapsed,
                    ),
                )
                return true
            }

            // Start helper-lane acceptor if peer supports multi-lane
            val peerSupportsMultiLane = (peerHello.capabilities and ProtocolConstants.CAP_MULTI_LANE) != 0
            if (peerSupportsMultiLane && maxLanes > 1 && totalChunks >= minChunksForMultiLane) {
                helperAcceptor = Thread(
                    {
                        var acceptedHelpers = 0
                        while (!transferDone.get() && !cancelFlag.get() && acceptedHelpers < maxLanes - 1) {
                            val helperConn = runCatching { server.acceptWithTimeout(300) }.getOrNull() ?: continue
                            acceptedHelpers++
                            helperConnections += helperConn
                            val worker = Thread(
                                {
                                    helperConn.use { conn ->
                                        runCatching {
                                            // Pin every helper lane to the primary lane's TLS certificate fingerprint
                                            if (!conn.peerFingerprintSha256.contentEquals(primaryConnection.peerFingerprintSha256)) {
                                                return@use
                                            }
                                            val hIn = DataInputStream(BufferedInputStream(conn.inputStream, streamBufSize))
                                            val hOut = DataOutputStream(BufferedOutputStream(conn.outputStream, streamBufSize))
                                            val hHello = FrameCodec.readFrame(hIn) as? DropFrame.Hello ?: return@use
                                            if (!hHello.deviceName.startsWith(expectedPrefix)) return@use
                                            FrameCodec.writeFrame(hOut, DropFrame.Hello(deviceName = HELPER_ACK_NAME, capabilities = localCaps))

                                            val hBuf = ByteArray(config.chunkSizeBytes)
                                            val hLock = Any()
                                            var laneCount = 0
                                            while (!transferDone.get() && !cancelFlag.get()) {
                                                val f = FrameCodec.readFrame(hIn, reusableChunkBuffer = hBuf)
                                                when (f) {
                                                    is DropFrame.ChunkData -> {
                                                        laneCount++
                                                        handleIncomingChunk(f, hOut, hLock, laneCount)
                                                    }
                                                    is DropFrame.Cancel -> {
                                                        hOut.flush()
                                                        if (f.reason != HELPER_DONE_REASON) {
                                                            remoteCancelReason.compareAndSet(null, f.reason.ifBlank { "Cancelled by sender" })
                                                            runCatching { primaryConnection.close() }
                                                        }
                                                        break
                                                    }
                                                    else -> break
                                                }
                                            }
                                            hOut.flush()
                                        }
                                    }
                                },
                                "drop-recv-helper-$acceptedHelpers",
                            )
                            worker.isDaemon = true
                            worker.priority = Thread.MAX_PRIORITY
                            synchronized(helperThreads) { helperThreads += worker }
                            worker.start()
                        }
                    },
                    "drop-helper-acceptor",
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            // Primary lane receive loop
            val chunkBuf = ByteArray(config.chunkSizeBytes)
            var primaryLaneCount = 0
            while (true) {
                if (cancelFlag.get()) {
                    synchronized(resumeLock) {
                        resumeStore?.save(resumeState)
                        resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                    }
                    if (cancelFrameSent.compareAndSet(false, true)) {
                        runCatching {
                            synchronized(output0Lock) {
                                FrameCodec.writeFrame(output0, DropFrame.Cancel(1, "Cancelled by receiver"), flush = true)
                            }
                        }
                    }
                    return TransferResult.Cancelled("Cancelled by receiver")
                }

                val frame = FrameCodec.readFrame(input0, reusableChunkBuffer = chunkBuf)
                when (frame) {
                    is DropFrame.ChunkData -> {
                        primaryLaneCount++
                        handleIncomingChunk(frame, output0, output0Lock, primaryLaneCount)
                    }

                    is DropFrame.TransferComplete -> {
                        output0.flush()
                        transferDone.set(true)
                        // Wait briefly for any helper lanes to finish flushing final writes
                        val snapshot = synchronized(helperThreads) { helperThreads.toList() }
                        snapshot.forEach { runCatching { it.join(5_000) } }

                        val complete = synchronized(resumeLock) { resumeState.isTransferComplete() }
                        if (!complete) {
                            synchronized(resumeLock) {
                                resumeStore?.save(resumeState)
                                resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                            }
                            return TransferResult.Failed(
                                "Transfer incomplete: verified ${verifiedChunks.get()}/$totalChunks chunks",
                            )
                        }
                        val publishedPaths = ArrayList<String>(manifest.files.size)
                        for (idx in manifest.files.indices) {
                            val entry = manifest.files[idx]
                            val already = publishedByIndex[entry.fileIndex]
                            if (already != null) {
                                publishedPaths += already
                                continue
                            }
                            val existingHandle = openHandles.remove(entry.fileIndex)
                            if (existingHandle != null) {
                                existingHandle.sync()
                                val committed = existingHandle.commitFinal()
                                runCatching { existingHandle.close() }
                                publishedPaths += committed ?: savedPaths[idx]
                            } else if (lazyHandles) {
                                val (path, tmpHandle) = openTarget(entry)
                                try {
                                    tmpHandle.sync()
                                    val committed = tmpHandle.commitFinal()
                                    publishedPaths += committed ?: path
                                } finally {
                                    runCatching { tmpHandle.close() }
                                }
                            } else {
                                return TransferResult.Failed("Missing file handle for ${entry.relativePath}")
                            }
                        }
                        resumeStore?.delete(manifest.transferId)
                        // Echo TransferComplete ACK so sender closes cleanly after files are committed
                        runCatching {
                            synchronized(output0Lock) {
                                FrameCodec.writeFrame(
                                    output0,
                                    DropFrame.TransferComplete(manifest.transferId, manifest.files.size, totalBytes),
                                    flush = true,
                                )
                            }
                        }
                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        val receivedThisSession = (bytesTransferred.get() - resumedBytes).coerceAtLeast(0L)
                        return TransferResult.Completed(
                            totalFiles = manifest.files.size,
                            totalBytes = totalBytes,
                            resumedBytes = resumedBytes,
                            chunksTransmitted = chunksReceivedThisSession.get(),
                            chunksVerified = verifiedChunks.get(),
                            elapsedMs = elapsed,
                            averageBytesPerSec = (receivedThisSession * 1000L) / elapsed,
                            savedPaths = publishedPaths,
                        )
                    }

                    is DropFrame.Cancel -> {
                        transferDone.set(true)
                        synchronized(resumeLock) {
                            resumeStore?.save(resumeState)
                            resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                        }
                        runCatching {
                            synchronized(output0Lock) {
                                FrameCodec.writeFrame(output0, DropFrame.Cancel(0, "Cancel acknowledged"), flush = true)
                            }
                        }
                        return TransferResult.Cancelled(frame.reason.ifBlank { "Cancelled by sender" })
                    }

                    is DropFrame.ErrorFrame -> {
                        synchronized(resumeLock) {
                            resumeStore?.save(resumeState)
                            resumeStore?.saveChunkDigests(manifest.transferId, chunkDigests)
                        }
                        return TransferResult.Failed(frame.message)
                    }

                    else -> return TransferResult.Failed("Unexpected frame during transfer: ${frame.type}")
                }
            }
        } catch (t: Throwable) {
            currentResume?.let {
                synchronized(resumeLock) {
                    runCatching { resumeStore?.save(it) }
                }
            }
            val peerCancel = remoteCancelReason.get()
            return when {
                peerCancel != null -> TransferResult.Cancelled(peerCancel)
                cancelFlag.get() -> TransferResult.Cancelled("Cancelled by receiver")
                // Empty/closed probe or stray helper socket before any Manifest arrived must NEVER
                // overwrite a Completed transfer screen with "INTERRUPTED: EOFException".
                !manifestReceived && (t is java.io.EOFException || t is java.net.SocketException) ->
                    TransferResult.Cancelled(HEARTBEAT_RESULT_REASON)
                else -> TransferResult.Failed(t.message ?: t.javaClass.simpleName, t)
            }
        } finally {
            transferDone.set(true)
            cancelWatcher?.interrupt()
            synchronized(helperConnections) { helperConnections.toList() }.forEach { runCatching { it.close() } }
            helperAcceptor?.join(1_000)
            val snapshot = synchronized(helperThreads) { helperThreads.toList() }
            snapshot.forEach { runCatching { it.join(1_000) } }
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
        private const val HELPER_PREFIX = "LANE:"
        private const val HELPER_ACK_NAME = "LANE-OK"
        private const val HELPER_DONE_REASON = "LANE_DONE"
        private const val PING_NAME = "__DROP_PING__"
        private const val PONG_NAME = "__DROP_PONG__"
        private const val PAIR_PREFIX = "__DROP_PAIR__:"
        private const val PAIR_ACK_PREFIX = "__DROP_PAIR_OK__:"
        const val HEARTBEAT_RESULT_REASON = "__DROP_HEARTBEAT__"
        const val PAIR_RESULT_PREFIX = "__DROP_PAIRED__:"

        data class PairHandshakeResult(
            val remoteDeviceName: String,
            val remoteFingerprintHex: String,
            val tlsProtocol: String,
            val sasNumeric: String = "",
            val sasWords: String = "",
        )

        fun isHeartbeat(result: TransferResult): Boolean =
            result is TransferResult.Cancelled && result.reason == HEARTBEAT_RESULT_REASON

        fun extractPairedPeerName(result: TransferResult): String? =
            if (result is TransferResult.Cancelled && result.reason.startsWith(PAIR_RESULT_PREFIX)) {
                result.reason.removePrefix(PAIR_RESULT_PREFIX).ifBlank { "DROP Peer" }
            } else {
                null
            }

        /**
         * Performs an encrypted 2-way QR pairing handshake without sending any dummy file.
         * Verifies [expectedFingerprintPrefix] if present to prevent MITM.
         */
        fun pairWithPeer(
            host: String,
            port: Int,
            localDeviceName: String,
            expectedFingerprintPrefix: String = "",
            connectTimeoutMs: Int = 5_000,
            baseSocketFactory: javax.net.SocketFactory? = null,
        ): PairHandshakeResult {
            val transport = dev.drop.transport.TcpTlsTransport(requireTls13 = false)
            return transport.connect(
                host = host,
                port = port,
                connectTimeoutMs = connectTimeoutMs,
                baseSocketFactory = baseSocketFactory,
            ).use { conn ->
                if (expectedFingerprintPrefix.isNotBlank() &&
                    !dev.drop.transport.SasPairing.matchesFingerprintPrefix(expectedFingerprintPrefix, conn.peerFingerprintSha256)
                ) {
                    throw SecurityException("Peer TLS fingerprint did not match QR code.")
                }
                val out = DataOutputStream(BufferedOutputStream(conn.outputStream, 1024))
                val inp = DataInputStream(BufferedInputStream(conn.inputStream, 1024))
                FrameCodec.writeFrame(out, DropFrame.Hello(deviceName = "$PAIR_PREFIX$localDeviceName", capabilities = 0), flush = true)
                val reply = FrameCodec.readFrame(inp) as? DropFrame.Hello
                    ?: throw java.io.IOException("Peer did not acknowledge pairing handshake")
                if (!reply.deviceName.startsWith(PAIR_ACK_PREFIX)) {
                    throw java.io.IOException("Unexpected pairing response from peer")
                }
                PairHandshakeResult(
                    remoteDeviceName = reply.deviceName.removePrefix(PAIR_ACK_PREFIX).ifBlank { "DROP Desktop" },
                    remoteFingerprintHex = ChunkHasher.toHex(conn.peerFingerprintSha256),
                    tlsProtocol = conn.tlsProtocol,
                    sasNumeric = conn.sasCode.numeric,
                    sasWords = conn.sasCode.formattedWords,
                )
            }
        }

        /** Lightweight TLS liveness probe (~20ms) to detect if a paired peer closed DROP or disconnected. */
        fun pingPeer(
            host: String,
            port: Int,
            connectTimeoutMs: Int = 1_500,
            baseSocketFactory: javax.net.SocketFactory? = null,
        ): Boolean = runCatching {
            val transport = dev.drop.transport.TcpTlsTransport(requireTls13 = false)
            transport.connect(
                host = host,
                port = port,
                connectTimeoutMs = connectTimeoutMs,
                baseSocketFactory = baseSocketFactory,
            ).use { conn ->
                val out = DataOutputStream(BufferedOutputStream(conn.outputStream, 1024))
                val inp = DataInputStream(BufferedInputStream(conn.inputStream, 1024))
                FrameCodec.writeFrame(out, DropFrame.Hello(deviceName = PING_NAME, capabilities = 0), flush = true)
                val reply = FrameCodec.readFrame(inp) as? DropFrame.Hello
                reply?.deviceName == PONG_NAME
            }
        }.getOrDefault(false)
    }
}
