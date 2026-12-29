package dev.drop.desktop

import dev.drop.app.transfer.AdaptiveCongestionController
import dev.drop.app.transfer.DropErrorTranslator
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.discovery.LocalNetworkUtil
import dev.drop.discovery.LocalNetworkUtil.NetworkInterfaceCandidate
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.FrameCodec
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Battle-tested regression suite for:
 * 1. AdaptiveCongestionController AIMD ramp-up, congestion backoff, and recovery.
 * 2. Post-transfer stray helper socket / pre-manifest EOFException never overwriting Completed state.
 * 3. MediaTek/IMS cellular interface exclusion & cross-subnet campus Wi-Fi error translation.
 */
class ForensicRepairAdaptiveTest {

    @Test
    fun `AdaptiveCongestionController ramps up on fast RTT, backs off on congestion, and recovers cleanly`() {
        val ctrl = AdaptiveCongestionController(maxLanes = 4, initialLanes = 2)
        assertEquals(2, ctrl.activeLaneBudget)
        assertTrue(ctrl.isLaneAllowed(0))
        assertTrue(ctrl.isLaneAllowed(1))
        assertFalse(ctrl.isLaneAllowed(2))

        // Fast clean link (< 150ms RTT) -> ramps up 2 -> 3 -> 4
        repeat(4) { ctrl.onChunkAck(rttMs = 35L, bytes = 2 * 1024 * 1024) }
        assertEquals(3, ctrl.activeLaneBudget)
        repeat(4) { ctrl.onChunkAck(rttMs = 40L, bytes = 2 * 1024 * 1024) }
        assertEquals(4, ctrl.activeLaneBudget)
        assertTrue(ctrl.isLaneAllowed(3))
        assertFalse(ctrl.isCongested)

        // Sudden Wi-Fi overload (high RTT spike) -> multiplicative backoff
        repeat(6) { ctrl.onChunkAck(rttMs = 800L, bytes = 2 * 1024 * 1024) }
        assertTrue(ctrl.isCongested, "Expected congested flag on 800ms RTT")
        assertTrue(ctrl.activeLaneBudget <= 2, "Expected backoff <= 2 lanes, got ${ctrl.activeLaneBudget}")

        // Loss / retry signal -> drops to 1 lane (Lane 0 always allowed)
        ctrl.onCongestionSignal()
        assertEquals(1, ctrl.activeLaneBudget)
        assertTrue(ctrl.isLaneAllowed(0), "Primary Lane 0 must ALWAYS remain allowed")
        assertFalse(ctrl.isLaneAllowed(1))

        // Congestion clears -> recovers smoothly back up
        repeat(16) { ctrl.onChunkAck(rttMs = 30L, bytes = 2 * 1024 * 1024) }
        assertFalse(ctrl.isCongested)
        assertTrue(ctrl.activeLaneBudget >= 2, "Expected recovery >= 2 lanes, got ${ctrl.activeLaneBudget}")
    }

    @Test
    fun `Stray late LANE helper socket and empty closed probe return silent heartbeat, never EOFException failure`() {
        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newCachedThreadPool()

        try {
            serverTransport.bindServer(0).use { server ->
                // Case 1: Stray late helper socket sending "LANE:<tid>:1" then closing
                val recv1 = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator().receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Recv",
                            openTarget = { error("Should not open target for stray helper") },
                            onApprovalRequired = { _, _, _ -> error("Should not prompt for stray helper") },
                        )
                    }
                }
                clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    val out = DataOutputStream(BufferedOutputStream(conn.outputStream))
                    FrameCodec.writeFrame(out, DropFrame.Hello(deviceName = "LANE:deadbeef:1", capabilities = 0), flush = true)
                }
                val r1 = recv1.get(10, TimeUnit.SECONDS)
                assertTrue(MultiLaneTransferCoordinator.isHeartbeat(r1), "Stray LANE socket must be ignored silently, got $r1")

                // Case 2: Empty closed probe socket (causes immediate EOFException before HELLO/MANIFEST)
                val recv2 = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator().receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Recv",
                            openTarget = { error("Should not open target for empty probe") },
                            onApprovalRequired = { _, _, _ -> error("Should not prompt for empty probe") },
                        )
                    }
                }
                clientTransport.connect("127.0.0.1", server.port).use { /* close immediately without sending */ }
                val r2 = recv2.get(10, TimeUnit.SECONDS)
                assertTrue(MultiLaneTransferCoordinator.isHeartbeat(r2), "Pre-manifest EOFException must be ignored silently, got $r2")
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `End-to-end adaptive multi-lane transfer completes with TransferComplete ACK and exact SHA-256`() {
        val dir = Files.createTempDirectory("drop-adaptive-e2e").toFile()
        val src = File(dir, "video.mp4")
        val data = ByteArray(4 * 1024 * 1024).also { Random(888L).nextBytes(it) }
        src.writeBytes(data)
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(data)
        val recvDir = File(dir, "recv").apply { mkdirs() }

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024)
        val spec = OutgoingFileSpec(src.name, src.length()) { LocalReadableHandle(src) }
        val ex = Executors.newCachedThreadPool()

        try {
            serverTransport.bindServer(0).use { server ->
                val recvFuture = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        var tidHex = ""
                        MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Recv",
                            openTarget = { entry ->
                                val pf = SafeFileNaming.resolvePartFile(recvDir, tidHex, entry.fileIndex, entry.relativePath)
                                pf.absolutePath to LocalWritableHandle(
                                    file = pf,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = { SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, false) },
                                )
                            },
                            onApprovalRequired = { _, _, m ->
                                tidHex = ChunkHasher.toHex(m.transferId)
                                true
                            },
                        )
                    }
                }
                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Send",
                        files = listOf(spec),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                val recvRes = recvFuture.get(20, TimeUnit.SECONDS)
                assertTrue(sendRes is TransferResult.Completed, "Send expected Completed, got $sendRes")
                assertTrue(recvRes is TransferResult.Completed, "Recv expected Completed, got $recvRes")
                val out = File(recvDir, src.name)
                assertArrayEquals(expectedSha, MessageDigest.getInstance("SHA-256").digest(out.readBytes()))
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `Excludes MediaTek IMS cellular interfaces and explains cross-subnet campus Wi-Fi isolation`() {
        val candidates = listOf(
            NetworkInterfaceCandidate("ims0", "10.29.135.128"),
            NetworkInterfaceCandidate("epdg0", "10.29.135.129"),
            NetworkInterfaceCandidate("v4-ccmni0", "10.29.135.130"),
            NetworkInterfaceCandidate("wwan0", "10.29.135.131"),
            NetworkInterfaceCandidate("wlan0", "192.168.43.10"),
        )
        assertEquals("192.168.43.10", LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = false))

        val friendly = DropErrorTranslator.explain(
            "failed to connect to /10.29.135.128 (port 44589) from /10.4.45.208 (port 45220) after 10000ms",
        )
        assertTrue(friendly.title.contains("blocking", ignoreCase = true), "Expected router-blocking title, got: ${friendly.title}")
        assertTrue(friendly.actionHint.contains("Location", ignoreCase = true), "Expected Location hint, got: ${friendly.actionHint}")
    }
}
