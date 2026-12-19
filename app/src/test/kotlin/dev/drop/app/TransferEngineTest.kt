package dev.drop.app

import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.protocol.ChunkHasher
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

class TransferEngineTest {

    @Test
    fun `streams multi-file payload with bounded 256KiB buffer pool over TLS 1_3`(@TempDir tempDir: File) {
        val srcDir = File(tempDir, "src").apply { mkdirs() }
        val dstDir = File(tempDir, "dst").apply { mkdirs() }
        val resumeDir = File(tempDir, "resume").apply { mkdirs() }

        val rng = Random(42L)
        val file1 = File(srcDir, "payload_a.bin").apply {
            writeBytes(ByteArray(700_000).also { rng.nextBytes(it) })
        }
        val file2 = File(srcDir, "notes.txt").apply {
            writeText("DROP v1 zero-analytics offline file transfer verification!")
        }

        val config = TransferConfig(chunkSizeBytes = ProtocolConstants.DEFAULT_CHUNK_SIZE, bufferPoolSlots = 2)
        val senderEngine = DropTransferEngine(config)
        val receiverEngine = DropTransferEngine(config, resumeStore = ResumeStore(resumeDir))

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()

        serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
            val recvFuture = executor.submit<TransferResult> {
                server.accept().use { conn ->
                    receiverEngine.receiveFiles(
                        connection = conn,
                        localDeviceName = "Receiver",
                        openTarget = { entry ->
                            val outFile = File(dstDir, entry.relativePath)
                            outFile.absolutePath to LocalWritableHandle(outFile, entry.sizeBytes)
                        },
                        onApprovalRequired = { _, _, _ -> true },
                    )
                }
            }

            val sendResult = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                senderEngine.sendFiles(
                    connection = conn,
                    localDeviceName = "Sender",
                    files = listOf(
                        OutgoingFileSpec(file1.name, file1.length()) { LocalReadableHandle(file1) },
                        OutgoingFileSpec(file2.name, file2.length()) { LocalReadableHandle(file2) },
                    ),
                )
            }
            val recvResult = recvFuture.get(15, TimeUnit.SECONDS)

            assertTrue(sendResult is TransferResult.Completed, "Send failed: $sendResult")
            assertTrue(recvResult is TransferResult.Completed, "Receive failed: $recvResult")
            assertTrue(senderEngine.bufferPool.allocatedCount <= 2)
            assertTrue(receiverEngine.bufferPool.allocatedCount <= 2)

            assertArrayEquals(
                ChunkHasher.sha256(file1.readBytes()),
                ChunkHasher.sha256(File(dstDir, file1.name).readBytes()),
            )
            assertEquals(file2.readText(), File(dstDir, file2.name).readText())
        }
        executor.shutdownNow()
    }

    @Test
    fun `explicit receiver rejection aborts transfer before any file data is written`(@TempDir tempDir: File) {
        val src = File(tempDir, "secret.bin").apply { writeBytes(ByteArray(128 * 1024) { 9 }) }
        val dst = File(tempDir, "out.bin")
        val engine = DropTransferEngine()

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val executor = Executors.newSingleThreadExecutor()

        serverTransport.bindServer(0, InetAddress.getLoopbackAddress()).use { server ->
            val recvFuture = executor.submit<TransferResult> {
                server.accept().use { conn ->
                    engine.receiveFiles(
                        connection = conn,
                        localDeviceName = "Receiver",
                        openTarget = { dst.absolutePath to LocalWritableHandle(dst) },
                        onApprovalRequired = { _, _, _ -> false },
                    )
                }
            }
            val sendResult = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                engine.sendFiles(
                    connection = conn,
                    localDeviceName = "Sender",
                    files = listOf(OutgoingFileSpec(src.name, src.length()) { LocalReadableHandle(src) }),
                )
            }
            val recvResult = recvFuture.get(10, TimeUnit.SECONDS)
            assertTrue(sendResult is TransferResult.Rejected)
            assertTrue(recvResult is TransferResult.Rejected)
            assertTrue(!dst.exists())
        }
        executor.shutdownNow()
    }
}
