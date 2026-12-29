package dev.drop.desktop

import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.app.transfer.WebDropServer
import dev.drop.app.transfer.WritableFileHandle
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.FrameCodec
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1 Forensic Repair Regression Tests:
 * - FOR-04: Sender-side helper-lane TLS certificate fingerprint pinning
 * - FOR-02: WebDrop WritableFileHandle / Scoped-Storage-safe upload + abort cleanup
 * - FOR-03: ResumeStore pending MediaStore URI persistence + discardUncommitted cleanup
 * - FOR-09: Legacy DropTransferEngine digest verification on resume + commitFinal publication
 */
class ForensicRepairPhase1Test {

    @Test
    fun `FOR-04 - Sender rejects rogue helper lane with different TLS certificate fingerprint`() {
        val dir = Files.createTempDirectory("drop-for04").toFile()
        val srcFile = File(dir, "for04_payload.bin")
        val payload = ByteArray(4 * 1024 * 1024).also { Random(404L).nextBytes(it) }
        srcFile.writeBytes(payload)
        val expectedSha = sha256(payload)
        val recvDir = File(dir, "recv").apply { mkdirs() }

        val legitReceiverTransport = TcpTlsTransport(requireTls13 = true)
        val rogueReceiverTransport = TcpTlsTransport(requireTls13 = true)
        val senderTransport = TcpTlsTransport(requireTls13 = true)
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }
        val ex = Executors.newCachedThreadPool()

        try {
            legitReceiverTransport.bindServer(0).use { legitServer ->
                rogueReceiverTransport.bindServer(0).use { rogueServer ->
                    val rogueReceivedFrames = AtomicInteger(0)
                    val rogueStop = AtomicBoolean(false)
                    val rogueFuture = ex.submit {
                        // Rogue server accepts every helper connection and attempts to spoof LANE-OK
                        while (!rogueStop.get()) {
                            val rogueConn = runCatching { rogueServer.acceptWithTimeout(300) }.getOrNull() ?: continue
                            ex.submit {
                                runCatching {
                                    rogueConn.use { c ->
                                        val rIn = DataInputStream(BufferedInputStream(c.inputStream))
                                        val rOut = DataOutputStream(BufferedOutputStream(c.outputStream))
                                        val first = FrameCodec.readFrame(rIn)
                                        rogueReceivedFrames.incrementAndGet()
                                        if (first is DropFrame.Hello) {
                                            FrameCodec.writeFrame(rOut, DropFrame.Hello(deviceName = "LANE-OK", capabilities = 0), flush = true)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val recvFuture = ex.submit<TransferResult> {
                        legitServer.accept().use { conn ->
                            var tidHex = ""
                            MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).receiveFiles(
                                server = legitServer,
                                primaryConnection = conn,
                                localDeviceName = "LegitReceiver",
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

                    val activatedLanes = AtomicInteger(0)
                    val sendRes = senderTransport.connect("127.0.0.1", legitServer.port).use { primaryConn ->
                        MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).sendFiles(
                            primaryConnection = primaryConn,
                            localDeviceName = "Sender",
                            files = listOf(spec),
                            // Every helper attempt connects to the rogue TLS server with a different cert
                            openHelperConnection = { senderTransport.connect("127.0.0.1", rogueServer.port) },
                            onLanesActivated = { activatedLanes.set(it) },
                        )
                    }
                    val recvRes = recvFuture.get(20, TimeUnit.SECONDS)
                    rogueStop.set(true)
                    runCatching { rogueFuture.get(2, TimeUnit.SECONDS) }

                    assertEquals(1, activatedLanes.get(), "Sender MUST reject all rogue helper lanes and fall back to Lane 0 only")
                    assertEquals(0, rogueReceivedFrames.get(), "Sender MUST NOT send any protocol frame to a mismatched helper peer")
                    assertTrue(sendRes is TransferResult.Completed, "Primary lane transfer must still complete: $sendRes")
                    assertTrue(recvRes is TransferResult.Completed, "Receiver must complete: $recvRes")
                    assertArrayEquals(expectedSha, sha256(File(recvDir, srcFile.name).readBytes()))
                }
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `FOR-02 - WebDrop uploadTargetFactory publishes atomically and discards uncommitted handles on disconnect`() {
        val dir = Files.createTempDirectory("drop-for02").toFile()
        val stagingDir = File(dir, "staging").apply { mkdirs() }
        val publishedDir = File(dir, "published").apply { mkdirs() }
        // Deliberately point receiveDir to a non-existent unwritable-like path to prove uploadTargetFactory bypasses it
        val unusedReceiveDir = File(dir, "never-created")

        val discardedCount = AtomicInteger(0)
        val committedPaths = mutableListOf<String>()

        val server = WebDropServer(
            deviceName = "Android14-Sim",
            receiveDir = unusedReceiveDir,
            uploadTargetFactory = { rawName, contentLength, uploadId ->
                if (contentLength > 10_000_000L) {
                    throw WebDropServer.InsufficientStorageException("Simulated storage full")
                }
                val pf = SafeFileNaming.resolvePartFile(stagingDir, "webdrop", uploadId, rawName)
                val inner = LocalWritableHandle(
                    file = pf,
                    expectedSizeBytes = contentLength,
                    allowedParentDir = stagingDir,
                    publishTargetResolver = { SafeFileNaming.resolveTargetFile(publishedDir, rawName, allowOverwrite = false) },
                )
                val wrapped = object : WritableFileHandle by inner {
                    override fun discardUncommitted() {
                        discardedCount.incrementAndGet()
                        inner.discardUncommitted()
                    }
                }
                pf.absolutePath to wrapped
            },
            onFileUploadedPath = { path -> committedPaths += path },
        )
        val port = server.start(0)
        try {
            assertFalse(unusedReceiveDir.exists(), "uploadTargetFactory mode must not touch receiveDir")

            // 1. Valid upload succeeds & publishes cleanly
            val data = ByteArray(128 * 1024).also { Random(202L).nextBytes(it) }
            val conn = URL("http://127.0.0.1:$port/${server.sessionToken}/upload?name=photo.jpg").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }
            assertEquals(200, conn.responseCode)
            conn.disconnect()

            val published = File(publishedDir, "photo.jpg")
            assertTrue(published.isFile, "Uploaded file must be published via commitFinal()")
            assertArrayEquals(sha256(data), sha256(published.readBytes()))
            assertEquals(1, committedPaths.size)
            assertEquals(0, stagingDir.listFiles()?.size ?: 0, "No .drop.part should remain after commit")

            // 2. Duplicate filename collision is safely renamed without overwrite
            val conn2 = URL("http://127.0.0.1:$port/${server.sessionToken}/upload?name=photo.jpg").openConnection() as HttpURLConnection
            conn2.requestMethod = "POST"
            conn2.doOutput = true
            conn2.setFixedLengthStreamingMode(16)
            conn2.outputStream.use { it.write("second-copy-data".toByteArray()) }
            assertEquals(200, conn2.responseCode)
            conn2.disconnect()
            assertTrue(File(publishedDir, "photo (1).jpg").isFile, "Collision must produce photo (1).jpg")
            assertEquals(data.size.toLong(), published.length(), "Original file must not be overwritten")

            // 3. Abrupt client disconnect mid-upload discards uncommitted handle (zero orphan partials)
            Socket("127.0.0.1", port).use { raw ->
                val out = raw.getOutputStream()
                val req = "POST /${server.sessionToken}/upload?name=aborted.bin HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Content-Length: 500000\r\n\r\n"
                out.write(req.toByteArray())
                out.write(ByteArray(4096) { 7 })
                out.flush()
            }
            Thread.sleep(200)
            assertTrue(discardedCount.get() >= 1, "Aborted upload must invoke discardUncommitted()")
            assertFalse(File(publishedDir, "aborted.bin").exists(), "Aborted upload must never be published")
            assertEquals(0, stagingDir.listFiles()?.size ?: 0, "Aborted upload must leave zero .drop.part orphans")

            // 4. Insufficient storage returns HTTP 413 (use raw Socket so client does not require streaming 12 MB)
            Socket("127.0.0.1", port).use { raw ->
                raw.soTimeout = 5_000
                val req = "POST /${server.sessionToken}/upload?name=huge.iso HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Content-Length: 12000000\r\n\r\n"
                raw.getOutputStream().write(req.toByteArray())
                raw.getOutputStream().flush()
                val statusLine = raw.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue(statusLine.contains("413"), "Expected HTTP 413 Payload Too Large, got: $statusLine")
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `FOR-03 - ResumeStore persists pending URIs and discardUncommitted removes uncommitted part files`() {
        val dir = Files.createTempDirectory("drop-for03").toFile()
        val store = ResumeStore(File(dir, "resume"))
        val tid = ByteArray(16) { (it + 1).toByte() }

        store.savePendingUris(tid, mapOf(0 to "content://media/external/downloads/101", 2 to "content://media/external/downloads/102"))
        val loaded = store.loadPendingUris(tid)
        assertEquals(2, loaded.size)
        assertEquals("content://media/external/downloads/101", loaded[0])
        assertEquals("content://media/external/downloads/102", loaded[2])

        store.delete(tid)
        assertTrue(store.loadPendingUris(tid).isEmpty(), "delete(tid) must remove .uris metadata")

        // Verify LocalWritableHandle.discardUncommitted deletes uncommitted .drop.part
        val staging = File(dir, "staging").apply { mkdirs() }
        val finalDir = File(dir, "final").apply { mkdirs() }
        val partFile = SafeFileNaming.resolvePartFile(staging, "abc", 0, "clip.mp4")
        val handle = LocalWritableHandle(
            file = partFile,
            expectedSizeBytes = 1024,
            allowedParentDir = staging,
            publishTargetResolver = { SafeFileNaming.resolveTargetFile(finalDir, "clip.mp4", false) },
        )
        handle.writeAt(0, ByteArray(512) { 1 }, 512)
        assertTrue(partFile.exists())
        handle.discardUncommitted()
        assertFalse(partFile.exists(), "discardUncommitted() must delete uncommitted .drop.part file")
        assertFalse(File(finalDir, "clip.mp4").exists())
    }

    @Test
    fun `FOR-09 - Legacy DropTransferEngine verifies on-disk chunk digests on resume and calls commitFinal`() {
        val dir = Files.createTempDirectory("drop-for09").toFile()
        val srcFile = File(dir, "legacy_resume.bin")
        val payload = ByteArray(2 * 1024 * 1024).also { Random(909L).nextBytes(it) }
        srcFile.writeBytes(payload)
        val expectedSha = sha256(payload)

        val recvDir = File(dir, "recv").apply { mkdirs() }
        val resumeStore = ResumeStore(File(dir, "resume"))
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024, checkpointIntervalChunks = 1)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newCachedThreadPool()

        try {
            serverTransport.bindServer(0).use { server ->
                // Pass 1: Cancel after 4 chunks (50%)
                val cancelRecv = AtomicBoolean(false)
                val recv1 = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        var tidHex = ""
                        DropTransferEngine(cfg, resumeStore).receiveFiles(
                            connection = conn,
                            localDeviceName = "LegacyRecv",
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
                            cancelFlag = cancelRecv,
                            onProgress = { p -> if (p.verifiedChunks >= 4) cancelRecv.set(true) },
                        )
                    }
                }
                clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    DropTransferEngine(cfg).sendFiles(conn, "LegacySend", listOf(spec))
                }
                val r1 = recv1.get(15, TimeUnit.SECONDS)
                assertTrue(r1 is TransferResult.Cancelled, "Pass 1 should cancel: $r1")
                assertFalse(File(recvDir, srcFile.name).exists(), "Incomplete file must NOT be published before completion")

                // Tamper chunk #1 on disk inside .drop.part
                val partFile = recvDir.listFiles()?.firstOrNull { it.name.endsWith(SafeFileNaming.PART_SUFFIX) }
                assertTrue(partFile != null && partFile.exists(), "Expected .drop.part on disk")
                RandomAccessFile(partFile!!, "rw").use { raf ->
                    raf.seek(256L * 1024 + 42)
                    raf.write(byteArrayOf(0xBA.toByte(), 0xAD.toByte(), 0xF0.toByte(), 0x0D.toByte()))
                }

                // Pass 2: Resume -> must detect tampered chunk #1, re-fetch it, and atomically publish final file
                val recv2 = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        var tidHex = ""
                        DropTransferEngine(cfg, resumeStore).receiveFiles(
                            connection = conn,
                            localDeviceName = "LegacyRecv",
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
                val s2 = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    DropTransferEngine(cfg).sendFiles(conn, "LegacySend", listOf(spec))
                }
                val r2 = recv2.get(15, TimeUnit.SECONDS)
                assertTrue(s2 is TransferResult.Completed, "Pass 2 send must complete: $s2")
                assertTrue(r2 is TransferResult.Completed, "Pass 2 recv must complete: $r2")
                assertTrue((r2 as TransferResult.Completed).resumedBytes > 0L, "Un-tampered chunks should still resume")
                val finalFile = File(recvDir, srcFile.name)
                assertTrue(finalFile.isFile, "DropTransferEngine MUST call commitFinal() to publish final file")
                assertArrayEquals(expectedSha, sha256(finalFile.readBytes()), "Tampered chunk must be re-fetched so final SHA-256 matches")
            }
        } finally {
            ex.shutdownNow()
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
