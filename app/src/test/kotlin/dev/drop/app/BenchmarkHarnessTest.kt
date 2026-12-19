package dev.drop.app

import dev.drop.app.benchmark.DropBenchmarkHarness
import dev.drop.protocol.ProtocolConstants
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BenchmarkHarnessTest {

    @Test
    fun `benchmark harness supports 100MB 1GB 10GB tiers and runs live 100MB TLS 1_3 streaming benchmark`() {
        assertEquals(100L * 1024L * 1024L, DropBenchmarkHarness.PayloadTier.MB_100.sizeBytes)
        assertEquals(1024L * 1024L * 1024L, DropBenchmarkHarness.PayloadTier.GB_1.sizeBytes)
        assertEquals(10L * 1024L * 1024L * 1024L, DropBenchmarkHarness.PayloadTier.GB_10.sizeBytes)

        val report = DropBenchmarkHarness.runTier(
            tier = DropBenchmarkHarness.PayloadTier.MB_100,
            chunkSizeBytes = 1024 * 1024,
            requireTls13 = true,
        )
        println("BENCHMARK_RESULT: ${report.formatSummary()}")

        assertEquals(100, report.chunksVerified) // 100 MiB / 1 MiB = 100 chunks
        assertTrue(report.discoveryBootstrapMs >= 0.0)
        assertTrue(report.tlsConnectMs > 0.0)
        assertTrue(report.throughputMbPerSec > 0.0)
        assertTrue(report.senderPoolBuffers <= 2, "Sender buffer pool exceeded bound: ${report.senderPoolBuffers}")
        assertTrue(report.receiverPoolBuffers <= 2, "Receiver buffer pool exceeded bound: ${report.receiverPoolBuffers}")
    }
}
