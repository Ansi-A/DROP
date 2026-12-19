package dev.drop.app

import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.ProtocolConstants
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MultiLaneAndPipelineTest {

    @Test
    fun `transfers multi-file payload across 3 parallel TLS 1_3 lanes with byte-for-byte SHA-256 integrity`(@TempDir tempDir: File) {
        val chunkSize = ProtocolConstants.DEFAULT_CHUNK_SIZE // 256 KiB -> 24 chunks for 6 MiB
        val srcA = File(tempDir, "movie_part.mp4").apply {
            val bytes = ByteArray(chunkSize * 18 + 4321)
            Random(101L).nextBytes(bytes)
            writeBytes(bytes)
        }
        val srcB = File(tempDir, "app_release.apk").apply {
            val bytes = ByteArray(chunkSize * 6 + 987)
            Random(202L).nextBytes(bytes)
            writeBytes(bytes)
        }
        val dstDir = File(tempDir, "out").apply { mkdirs() }
        val resumeDir = File(tempDir, "resume").apply { mkdirs() }

        val config = TransferConfig(chunkSizeBytes = chunkSize, pipelineWindowChunks = 6)
        val senderCoord = MultiLaneTransferCoordinator(config, maxLanes = 3, minChunksForMultiLane = 6)
        val receiverCoord = MultiLaneTransferCoordinator(config, resumeStore = ResumeStore(resumeDir), maxLanes = 3, minChunksForMultiLane = 6)

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()
        val activeLanes = AtomicInteger(0)

        try {
            serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
                val recvFuture = executor.submit<TransferResult> {
                    server.accept().use { primary ->
                        receiverCoord.receiveFiles(
                            server = server,
                            primaryConnection = primary,
                            localDeviceName = "Receiver-3Lane",
                            openTarget = { entry ->
                                val outFile = File(dstDir, entry.relativePath)
                                outFile.absolutePath to LocalWritableHandle(outFile, entry.sizeBytes)
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val sendResult = clientTransport.connect("127.0.0.1", server.port).use { primary ->
                    senderCoord.sendFiles(
                        primaryConnection = primary,
                        localDeviceName = "Sender-3Lane",
                        files = listOf(
                            OutgoingFileSpec(srcA.name, srcA.length()) { LocalReadableHandle(srcA) },
                            OutgoingFileSpec(srcB.name, srcB.length()) { LocalReadableHandle(srcB) },
                        ),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                        onLanesActivated = { activeLanes.set(it) },
                    )
                }
                val recvResult = recvFuture.get(30, TimeUnit.SECONDS)

                assertTrue(sendResult is TransferResult.Completed, "Send failed: $sendResult")
                assertTrue(recvResult is TransferResult.Completed, "Recv failed: $recvResult")
                assertEquals(3, activeLanes.get(), "All 3 parallel TLS lanes should activate")

                assertArrayEquals(
                    ChunkHasher.sha256(srcA.readBytes()),
                    ChunkHasher.sha256(File(dstDir, srcA.name).readBytes()),
                )
                assertArrayEquals(
                    ChunkHasher.sha256(srcB.readBytes()),
                    ChunkHasher.sha256(File(dstDir, srcB.name).readBytes()),
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `multi-lane recovers cleanly from tampered chunks across parallel sockets`(@TempDir tempDir: File) {
        val chunkSize = ProtocolConstants.DEFAULT_CHUNK_SIZE
        val src = File(tempDir, "tamper_multi.bin").apply {
            val bytes = ByteArray(chunkSize * 12)
            Random(909L).nextBytes(bytes)
            writeBytes(bytes)
        }
        val dst = File(tempDir, "tamper_multi_out.bin")
        val config = TransferConfig(chunkSizeBytes = chunkSize, maxChunkRetries = 3)
        val senderCoord = MultiLaneTransferCoordinator(config, maxLanes = 3, minChunksForMultiLane = 6)
        val receiverCoord = MultiLaneTransferCoordinator(config, maxLanes = 3, minChunksForMultiLane = 6)

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()
        val tampered = AtomicInteger(0)

        try {
            serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
                val recvFuture = executor.submit<TransferResult> {
                    server.accept().use { primary ->
                        receiverCoord.receiveFiles(
                            server = server,
                            primaryConnection = primary,
                            localDeviceName = "Receiver",
                            openTarget = { dst.absolutePath to LocalWritableHandle(dst, it.sizeBytes) },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val sendResult = clientTransport.connect("127.0.0.1", server.port).use { primary ->
                    senderCoord.sendFiles(
                        primaryConnection = primary,
                        localDeviceName = "Sender",
                        files = listOf(OutgoingFileSpec(src.name, src.length()) { LocalReadableHandle(src) }),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                        onChunkFrameTransform = { frame, attempt ->
                            if ((frame.header.chunkIndex == 3 || frame.header.chunkIndex == 9) && attempt == 0) {
                                tampered.incrementAndGet()
                                val bad = frame.copyData()
                                bad[512] = (bad[512].toInt() xor 0xFF).toByte()
                                DropFrame.ChunkData(frame.header, bad, 0)
                            } else {
                                frame
                            }
                        },
                    )
                }
                val recvResult = recvFuture.get(30, TimeUnit.SECONDS)

                assertTrue(sendResult is TransferResult.Completed, "Send failed: $sendResult")
                assertTrue(recvResult is TransferResult.Completed, "Recv failed: $recvResult")
                assertEquals(2, tampered.get())
                assertArrayEquals(
                    ChunkHasher.sha256(src.readBytes()),
                    ChunkHasher.sha256(dst.readBytes()),
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
