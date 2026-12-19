package dev.drop.app.benchmark

import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ReadableFileHandle
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.app.transfer.WritableFileHandle
import dev.drop.discovery.BootstrapPayload
import dev.drop.discovery.DeviceCapabilities
import dev.drop.discovery.DiscoveryPolicy
import dev.drop.discovery.QrMatrixEncoder
import dev.drop.protocol.ProtocolConstants
import dev.drop.transport.TcpTlsTransport
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Build-type-gated local benchmark harness (stripped by R8 when BuildConfig.BENCHMARK_ENABLED == false).
 * Measures discovery/bootstrap latency, TLS 1.3 mutual-auth handshake latency, and end-to-end
 * streaming throughput (MB/s + bounded buffer count + heap delta) across 100 MB, 1 GB, and 10 GB tiers.
 */
object DropBenchmarkHarness {

    enum class PayloadTier(val label: String, val sizeBytes: Long) {
        MB_100("100 MB", 100L * 1024L * 1024L),
        GB_1("1 GB", 1024L * 1024L * 1024L),
        GB_10("10 GB", 10L * 1024L * 1024L * 1024L),
    }

    data class BenchmarkReport(
        val tierLabel: String,
        val sizeBytes: Long,
        val chunkSizeBytes: Int,
        val discoveryBootstrapMs: Double,
        val tlsConnectMs: Double,
        val transferElapsedMs: Long,
        val throughputMbPerSec: Double,
        val chunksVerified: Int,
        val senderPoolBuffers: Int,
        val receiverPoolBuffers: Int,
        val heapDeltaBytes: Long,
    ) {
        fun formatSummary(): String = String.format(
            Locale.US,
            "[%s | chunk=%dKiB] disc=%.2fms | tls13=%.2fms | xfer=%dms | %.1f MB/s | chunks=%d | pool=%d/%d | heapDelta=%.2fMiB",
            tierLabel,
            chunkSizeBytes / 1024,
            discoveryBootstrapMs,
            tlsConnectMs,
            transferElapsedMs,
            throughputMbPerSec,
            chunksVerified,
            senderPoolBuffers,
            receiverPoolBuffers,
            heapDeltaBytes.toDouble() / (1024.0 * 1024.0),
        )
    }

    fun measureDiscoveryAndQrBootstrapMs(): Double {
        val start = System.nanoTime()
        val caps = DeviceCapabilities(
            sdkInt = 35,
            hasWifiAwareFeature = true,
            isWifiAwareAvailable = true,
            hasWifiDirectFeature = true,
            hasDiscoveryPermission = true,
            localIpv4Address = "192.168.1.42",
        )
        DiscoveryPolicy.resolve(caps)
        val uri = BootstrapPayload("192.168.1.42", 44589, "DROP-Bench", "0123456789abcdef").toUriString()
        BootstrapPayload.parse(uri)
        QrMatrixEncoder.encode(uri)
        return (System.nanoTime() - start) / 1_000_000.0
    }

    fun runTier(
        tier: PayloadTier,
        chunkSizeBytes: Int = ProtocolConstants.DEFAULT_CHUNK_SIZE,
        requireTls13: Boolean = true,
    ): BenchmarkReport = runCustomSize(
        label = tier.label,
        sizeBytes = tier.sizeBytes,
        chunkSizeBytes = chunkSizeBytes,
        requireTls13 = requireTls13,
    )

    fun runCustomSize(
        label: String,
        sizeBytes: Long,
        chunkSizeBytes: Int = ProtocolConstants.DEFAULT_CHUNK_SIZE,
        requireTls13: Boolean = true,
    ): BenchmarkReport {
        val discMs = measureDiscoveryAndQrBootstrapMs()

        val rt = Runtime.getRuntime()
        System.gc()
        val heapBefore = rt.totalMemory() - rt.freeMemory()

        val serverTransport = TcpTlsTransport(requireTls13 = requireTls13)
        val clientTransport = TcpTlsTransport(requireTls13 = requireTls13)

        val config = TransferConfig(chunkSizeBytes = chunkSizeBytes, bufferPoolSlots = 2)
        val senderEngine = DropTransferEngine(config)
        val receiverEngine = DropTransferEngine(config)
        val bytesWritten = AtomicLong(0L)

        val executor = Executors.newSingleThreadExecutor()
        try {
            serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
                val recvFuture = executor.submit<TransferResult> {
                    server.accept().use { conn ->
                        receiverEngine.receiveFiles(
                            connection = conn,
                            localDeviceName = "Bench-Receiver",
                            openTarget = { entry ->
                                "bench://${entry.relativePath}" to CountingSinkWritableHandle(bytesWritten)
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val connectStartNs = System.nanoTime()
                val conn = clientTransport.connect("127.0.0.1", server.port)
                val connectMs = (System.nanoTime() - connectStartNs) / 1_000_000.0

                val sendStartNs = System.nanoTime()
                val sendResult = conn.use { active ->
                    senderEngine.sendFiles(
                        connection = active,
                        localDeviceName = "Bench-Sender",
                        files = listOf(
                            OutgoingFileSpec(
                                displayName = "bench_$label.bin",
                                sizeBytes = sizeBytes,
                                openHandle = { SyntheticPatternReadableHandle(sizeBytes) },
                            ),
                        ),
                    )
                }
                val transferMs = ((System.nanoTime() - sendStartNs) / 1_000_000L).coerceAtLeast(1L)
                val recvResult = recvFuture.get(10, TimeUnit.MINUTES)

                check(sendResult is TransferResult.Completed) { "Benchmark send failed: $sendResult" }
                check(recvResult is TransferResult.Completed) { "Benchmark receive failed: $recvResult" }
                check(bytesWritten.get() == sizeBytes) {
                    "Benchmark sink mismatch: wrote ${bytesWritten.get()} expected $sizeBytes"
                }

                val heapAfter = rt.totalMemory() - rt.freeMemory()
                val mb = sizeBytes.toDouble() / (1024.0 * 1024.0)
                val mbPerSec = mb / (transferMs.toDouble() / 1000.0)

                return BenchmarkReport(
                    tierLabel = label,
                    sizeBytes = sizeBytes,
                    chunkSizeBytes = chunkSizeBytes,
                    discoveryBootstrapMs = discMs,
                    tlsConnectMs = connectMs,
                    transferElapsedMs = transferMs,
                    throughputMbPerSec = mbPerSec,
                    chunksVerified = recvResult.chunksVerified,
                    senderPoolBuffers = senderEngine.bufferPool.allocatedCount,
                    receiverPoolBuffers = receiverEngine.bufferPool.allocatedCount,
                    heapDeltaBytes = (heapAfter - heapBefore).coerceAtLeast(0L),
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Zero-disk deterministic pattern generator for synthetic 100 MB / 1 GB / 10 GB streaming benchmarks.
     */
    private class SyntheticPatternReadableHandle(
        override val length: Long,
    ) : ReadableFileHandle {
        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
            val remaining = (this.length - offset).coerceAtLeast(0L)
            val toFill = remaining.coerceAtMost(length.toLong()).toInt()
            var seed = (offset and 0xFFL).toInt()
            for (i in 0 until toFill) {
                buffer[i] = ((seed + i) and 0xFF).toByte()
            }
            return toFill
        }

        override fun close() = Unit
    }

    /**
     * Zero-disk sink verifying exact byte volume received after SHA-256 chunk verification.
     */
    private class CountingSinkWritableHandle(
        private val counter: AtomicLong,
    ) : WritableFileHandle {
        override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
            counter.addAndGet(length.toLong())
        }

        override fun sync() = Unit
        override fun close() = Unit
    }
}
