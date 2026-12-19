package dev.drop.app

import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ResilienceAndFootprintTest {

    @Test
    fun `resumes cleanly after mid-transfer TLS socket disconnect without resending verified chunks`(@TempDir tempDir: File) {
        val chunkSize = ProtocolConstants.DEFAULT_CHUNK_SIZE // 256 KiB
        val totalChunks = 10
        val fileSize = chunkSize.toLong() * totalChunks // 2.5 MiB
        val srcFile = File(tempDir, "video_resume.mp4").apply {
            val data = ByteArray(fileSize.toInt())
            Random(1337L).nextBytes(data)
            writeBytes(data)
        }
        val dstFile = File(tempDir, "received_video_resume.mp4")
        val resumeDir = File(tempDir, "resume_store").apply { mkdirs() }
        val resumeStore = ResumeStore(resumeDir)

        val config = TransferConfig(
            chunkSizeBytes = chunkSize,
            bufferPoolSlots = 2,
            checkpointIntervalChunks = 1,
            pipelineWindowChunks = 1,
        )
        val senderEngine = DropTransferEngine(config)
        val receiverEngine = DropTransferEngine(config, resumeStore = resumeStore)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }
        val expectedManifest = senderEngine.buildManifest(listOf(spec), chunkSize)

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()

        try {
            // --- Session 1: Force socket drop after 4 verified chunks ---
            serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
                val recv1Future = executor.submit<TransferResult> {
                    server.accept().use { conn ->
                        receiverEngine.receiveFiles(
                            connection = conn,
                            localDeviceName = "Receiver",
                            openTarget = { dstFile.absolutePath to LocalWritableHandle(dstFile, it.sizeBytes) },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val conn1 = clientTransport.connect("127.0.0.1", server.port)
                val chunksCompletedBeforeDrop = AtomicInteger(0)
                val send1 = conn1.use { active ->
                    senderEngine.sendFiles(
                        connection = active,
                        localDeviceName = "Sender",
                        files = listOf(spec),
                        onProgress = { prog ->
                            chunksCompletedBeforeDrop.set(prog.verifiedChunks)
                            if (prog.verifiedChunks == 4) {
                                // Simulate abrupt Wi-Fi drop mid-transfer
                                runCatching { active.close() }
                            }
                        },
                    )
                }
                val recv1 = recv1Future.get(15, TimeUnit.SECONDS)

                assertTrue(send1 is TransferResult.Failed, "Session 1 sender should fail on drop: $send1")
                assertTrue(recv1 is TransferResult.Failed, "Session 1 receiver should fail on drop: $recv1")
                assertEquals(4, chunksCompletedBeforeDrop.get())

                val checkpoint = resumeStore.load(expectedManifest.transferId)
                assertNotNull(checkpoint, "Receiver must persist resume checkpoint on disconnect")
                val persistedBeforeDrop = checkpoint!!.totalVerifiedChunks()
                assertTrue(persistedBeforeDrop in 4 until totalChunks, "Expected partial checkpoint, got $persistedBeforeDrop")

                // --- Session 2: Fresh TLS 1.3 connection resumes ONLY the remaining chunks ---
                serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server2 ->
                    val recv2Future = executor.submit<TransferResult> {
                        server2.accept().use { conn ->
                            receiverEngine.receiveFiles(
                                connection = conn,
                                localDeviceName = "Receiver",
                                openTarget = { dstFile.absolutePath to LocalWritableHandle(dstFile, it.sizeBytes) },
                                onApprovalRequired = { _, _, _ -> true },
                            )
                        }
                    }

                    val send2 = clientTransport.connect("127.0.0.1", server2.port).use { conn ->
                        senderEngine.sendFiles(
                            connection = conn,
                            localDeviceName = "Sender",
                            files = listOf(spec),
                        )
                    }
                    val recv2 = recv2Future.get(15, TimeUnit.SECONDS)

                    assertTrue(send2 is TransferResult.Completed, "Resume send failed: $send2")
                    assertTrue(recv2 is TransferResult.Completed, "Resume receive failed: $recv2")
                    send2 as TransferResult.Completed
                    recv2 as TransferResult.Completed

                    val remaining = totalChunks - persistedBeforeDrop
                    assertEquals(persistedBeforeDrop.toLong() * chunkSize, send2.resumedBytes)
                    assertEquals(persistedBeforeDrop.toLong() * chunkSize, recv2.resumedBytes)
                    assertEquals(remaining, send2.chunksTransmitted)
                    assertEquals(remaining, recv2.chunksTransmitted)
                    assertEquals(totalChunks, recv2.chunksVerified)

                    // Verify checkpoint cleaned up after completion
                    assertNull(resumeStore.load(expectedManifest.transferId))

                    // Verify final reconstructed file matches original byte-for-byte
                    assertArrayEquals(
                        ChunkHasher.sha256(srcFile.readBytes()),
                        ChunkHasher.sha256(dstFile.readBytes()),
                    )
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `detects tampered chunks via per-chunk SHA-256, rejects corrupt bytes, and recovers via clean retry`(@TempDir tempDir: File) {
        val chunkSize = ProtocolConstants.DEFAULT_CHUNK_SIZE
        val totalChunks = 5
        val srcFile = File(tempDir, "tamper_test.bin").apply {
            val data = ByteArray(chunkSize * totalChunks)
            Random(2026L).nextBytes(data)
            writeBytes(data)
        }
        val dstFile = File(tempDir, "tamper_out.bin")
        val config = TransferConfig(chunkSizeBytes = chunkSize, bufferPoolSlots = 2, maxChunkRetries = 3)
        val senderEngine = DropTransferEngine(config)
        val receiverEngine = DropTransferEngine(config)

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()
        val tamperedAttempts = AtomicInteger(0)

        try {
            serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
                val recvFuture = executor.submit<TransferResult> {
                    server.accept().use { conn ->
                        receiverEngine.receiveFiles(
                            connection = conn,
                            localDeviceName = "Receiver",
                            openTarget = { dstFile.absolutePath to LocalWritableHandle(dstFile, it.sizeBytes) },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val sendResult = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    senderEngine.sendFiles(
                        connection = conn,
                        localDeviceName = "Sender",
                        files = listOf(OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }),
                        onChunkFrameTransform = { frame, attempt ->
                            // Inject single-bit tamper on chunk #2 for attempts 0 and 1; clean on attempt 2
                            if (frame.header.chunkIndex == 2 && attempt < 2) {
                                tamperedAttempts.incrementAndGet()
                                val corrupted = frame.copyData()
                                corrupted[1024] = (corrupted[1024].toInt() xor 0x80).toByte()
                                DropFrame.ChunkData(frame.header, corrupted, 0)
                            } else {
                                frame
                            }
                        },
                    )
                }
                val recvResult = recvFuture.get(15, TimeUnit.SECONDS)

                assertTrue(sendResult is TransferResult.Completed, "Tamper recovery send failed: $sendResult")
                assertTrue(recvResult is TransferResult.Completed, "Tamper recovery receive failed: $recvResult")
                sendResult as TransferResult.Completed

                assertEquals(2, tamperedAttempts.get())
                assertEquals(totalChunks + 2, sendResult.chunksTransmitted)
                assertTrue(senderEngine.bufferPool.allocatedCount <= 2)
                assertTrue(receiverEngine.bufferPool.allocatedCount <= 2)
                assertArrayEquals(
                    ChunkHasher.sha256(srcFile.readBytes()),
                    ChunkHasher.sha256(dstFile.readBytes()),
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
