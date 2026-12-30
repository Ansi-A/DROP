package dev.drop.desktop

import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.ReadableFileHandle
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.app.transfer.WebDropServer
import dev.drop.app.transfer.WritableFileHandle
import dev.drop.protocol.ChunkHasher
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive Battle-Test, Chaos, Penetration & Concurrency Suite for DROP.
 */
class BattleChaosTest {

    @Test
    fun `Scenario 1A - Chaos multi-lane drops at 37pct, 73pct, 99pct with on-disk tamper and exact SHA-256 recovery`() {
        val dir = Files.createTempDirectory("drop-battle-chaos-resume").toFile()
        val srcFile = File(dir, "chaos_payload.bin")
        val totalSize = 32 * 1024 * 1024 // 32 MiB (128 chunks of 256 KiB -> fast & hits exact 37%, 73%, 99.2% cutoffs)
        val rng = Random(20261229L)
        val buf = ByteArray(1024 * 1024)
        srcFile.outputStream().use { out ->
            repeat(totalSize / buf.size) {
                rng.nextBytes(buf)
                out.write(buf)
            }
        }
        val expectedSha = sha256File(srcFile)
        val recvDir = File(dir, "recv").apply { mkdirs() }
        val resumeDir = File(dir, "resume").apply { mkdirs() }
        val resumeStore = ResumeStore(resumeDir)
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024, checkpointIntervalChunks = 1)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newCachedThreadPool()

        try {
            serverTransport.bindServer(0).use { server ->
                // Pass 1: Kill 2 helper lanes AND drop at 37%
                runInterruptedPass(
                    server = server,
                    clientTransport = clientTransport,
                    cfg = cfg,
                    resumeStore = resumeStore,
                    spec = spec,
                    recvDir = recvDir,
                    stopAtFraction = 0.37f,
                    killHelpers = true,
                    ex = ex,
                )
                // Tamper chunk #2 inside on-disk .drop.part while keeping size unchanged
                val part1 = recvDir.listFiles()?.firstOrNull { it.name.endsWith(SafeFileNaming.PART_SUFFIX) }
                assertTrue(part1 != null && part1.exists(), "Expected .drop.part after 37% drop")
                RandomAccessFile(part1!!, "rw").use { raf ->
                    raf.seek(2L * 256 * 1024 + 100)
                    raf.write(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()))
                }

                // Pass 2: Resume -> drop at 73%
                runInterruptedPass(
                    server = server,
                    clientTransport = clientTransport,
                    cfg = cfg,
                    resumeStore = resumeStore,
                    spec = spec,
                    recvDir = recvDir,
                    stopAtFraction = 0.73f,
                    killHelpers = false,
                    ex = ex,
                )

                // Pass 3: Resume -> drop at 99.2%
                runInterruptedPass(
                    server = server,
                    clientTransport = clientTransport,
                    cfg = cfg,
                    resumeStore = resumeStore,
                    spec = spec,
                    recvDir = recvDir,
                    stopAtFraction = 0.992f,
                    killHelpers = false,
                    ex = ex,
                )

                // Pass 4: Final resume to 100% completion
                val recvFuture = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        var tidHex = ""
                        MultiLaneTransferCoordinator(cfg, resumeStore, maxLanes = 4).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "ChaosRecv",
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
                    MultiLaneTransferCoordinator(cfg, maxLanes = 4).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "ChaosSend",
                        files = listOf(spec),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                val recvRes = recvFuture.get(30, TimeUnit.SECONDS)
                assertTrue(sendRes is TransferResult.Completed, "Final send expected Completed, got $sendRes")
                assertTrue(recvRes is TransferResult.Completed, "Final recv expected Completed, got $recvRes")
                assertTrue((recvRes as TransferResult.Completed).resumedBytes > 0L, "Expected resumedBytes > 0")
                val published = File(recvDir, srcFile.name)
                assertTrue(published.isFile, "Final file must be published")
                assertEquals(srcFile.length(), published.length())
                assertArrayEquals(expectedSha, sha256File(published), "Final SHA-256 must match source byte-for-byte after tamper+resume")
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `Scenario 1B - Rapid Cancel to Immediate Retry spam 10 times with zero deadlocks or leaked files`() {
        val dir = Files.createTempDirectory("drop-battle-cancel-spam").toFile()
        val srcFile = File(dir, "spam.bin").apply { writeBytes(ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }) }
        val recvDir = File(dir, "recv").apply { mkdirs() }
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }

        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newCachedThreadPool()

        try {
            serverTransport.bindServer(0).use { server ->
                repeat(10) { iter ->
                    val cancel = AtomicBoolean(false)
                    val recvFuture = ex.submit<TransferResult> {
                        server.accept().use { conn ->
                            var tidHex = ""
                            MultiLaneTransferCoordinator(cfg, maxLanes = 2).receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "SpamRecv",
                                openTarget = { entry ->
                                    val pf = SafeFileNaming.resolvePartFile(recvDir, tidHex, entry.fileIndex, entry.relativePath)
                                    pf.absolutePath to LocalWritableHandle(
                                        file = pf,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = { SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, false) },
                                    )
                                },
                                onApprovalRequired = { _, _, m -> tidHex = ChunkHasher.toHex(m.transferId); true },
                            )
                        }
                    }
                    val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                        MultiLaneTransferCoordinator(cfg, maxLanes = 2).sendFiles(
                            primaryConnection = conn,
                            localDeviceName = "SpamSend-$iter",
                            files = listOf(spec),
                            openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                            cancelFlag = cancel,
                            onProgress = { p -> if (p.verifiedChunks >= 1) cancel.set(true) },
                        )
                    }
                    val recvRes = recvFuture.get(10, TimeUnit.SECONDS)
                    assertTrue(sendRes is TransferResult.Cancelled, "Iter $iter send expected Cancelled, got $sendRes")
                    assertTrue(recvRes is TransferResult.Cancelled, "Iter $iter recv expected Cancelled, got $recvRes")
                    assertFalse(File(recvDir, "spam.bin").exists(), "Incomplete file must never be published")
                }
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `Scenario 2 - Path traversal, RTL override, symlink loop, and WebDrop concurrent HTTP fuzzing`() {
        val dir = Files.createTempDirectory("drop-battle-sec").toFile()
        val targetDir = File(dir, "drop-recv").apply { mkdirs() }

        // 1. Malicious path fuzzing
        val evilNames = listOf(
            "../../../../Android/data/dev.drop.app/files/evil.so",
            "..\\Windows\\System32\\cmd.exe",
            "file.txt\u0000.exe",
            "CON",
            "PRN.txt",
            "AUX",
            "NUL",
            "COM1.log",
            "LPT9.bin",
            "invoice_\u202Egpj.exe",
            "🔥".repeat(250) + ".mp4",
        )
        for (evil in evilNames) {
            val safe = SafeFileNaming.sanitizeFileName(evil)
            assertFalse(safe.contains('\u202E'), "RTL override must be stripped: $safe")
            assertFalse(safe.contains('\u0000'), "Null byte must be stripped: $safe")
            assertFalse(safe.contains(".."), "Traversal must be stripped: $safe")
            assertTrue(safe.toByteArray(Charsets.UTF_8).size <= 184, "UTF-8 byte cap violated: $safe")
            val resolved = SafeFileNaming.resolveTargetFile(targetDir, evil, allowOverwrite = false)
            assertTrue(
                resolved.canonicalFile.toPath().startsWith(targetDir.canonicalFile.toPath()),
                "Escaped targetDir for $evil -> $resolved",
            )
        }

        // 2. Symlink loop protection in recursive folder expansion
        val loopRoot = File(dir, "loopRoot").apply { mkdirs() }
        val realSub = File(loopRoot, "sub").apply { mkdirs() }
        File(realSub, "ok.txt").writeText("safe")
        Files.createSymbolicLink(File(realSub, "self_loop").toPath(), loopRoot.toPath())
        val expanded = SafeFileNaming.expandFilesAndFolders(listOf(loopRoot))
        assertEquals(1, expanded.size, "Symlink loop must be skipped cleanly")

        // 3. WebDrop HTTP fuzzing: invalid tokens (403), oversized Content-Length (413), abrupt disconnect, 20 concurrent uploads/downloads
        val webRecv = File(dir, "web-recv").apply { mkdirs() }
        val shared = File(dir, "dl.bin").apply { writeBytes(ByteArray(128 * 1024) { (it % 199).toByte() }) }
        val server = WebDropServer(deviceName = "FuzzHost", receiveDir = webRecv)
        server.setSharedFiles(listOf(OutgoingFileSpec("dl.bin", shared.length()) { LocalReadableHandle(shared) }))
        val port = server.start(0)
        val pool = Executors.newFixedThreadPool(20)
        try {
            // Brute-force 20 bad tokens -> all 403, zero filename leak
            repeat(20) { i ->
                val c = URL("http://127.0.0.1:$port/badtoken_$i").openConnection() as HttpURLConnection
                assertEquals(403, c.responseCode)
                val body = c.errorStream?.bufferedReader()?.readText().orEmpty()
                assertFalse(body.contains("dl.bin"), "403 must not leak shared filenames")
                c.disconnect()
            }

            // Oversized Content-Length over raw TCP socket -> 413 Payload Too Large
            java.net.Socket("127.0.0.1", port).use { rawSock ->
                rawSock.soTimeout = 5_000
                val req = "POST /${server.sessionToken}/upload?name=bomb.bin HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Content-Length: 999999999999999\r\n\r\n"
                rawSock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                rawSock.getOutputStream().flush()
                val statusLine = rawSock.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue(statusLine.contains("413"), "Expected 413 Payload Too Large, got: $statusLine")
            }

            // Abrupt client disconnect mid-upload -> zero partial file published under final name
            java.net.Socket("127.0.0.1", port).use { dropSock ->
                val req = "POST /${server.sessionToken}/upload?name=abrupt_drop.bin HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "Content-Length: 1048576\r\n\r\npartial"
                dropSock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                dropSock.getOutputStream().flush()
            }
            Thread.sleep(100)
            assertFalse(File(webRecv, "abrupt_drop.bin").exists(), "Abruptly dropped upload must never be published")

            // 20 simultaneous browser downloads + uploads (10 downloads + 10 uploads with SAME filename to prove zero .drop.part collisions)
            val latch = CountDownLatch(20)
            val failures = AtomicInteger(0)
            repeat(10) {
                pool.execute {
                    try {
                        val dl = URL("http://127.0.0.1:$port/${server.sessionToken}/download/0").openConnection() as HttpURLConnection
                        if (dl.responseCode != 200 || dl.inputStream.readBytes().size != shared.length().toInt()) {
                            failures.incrementAndGet()
                        }
                        dl.disconnect()
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        latch.countDown()
                    }
                }
                pool.execute {
                    try {
                        val up = URL("http://127.0.0.1:$port/${server.sessionToken}/upload?name=same.txt").openConnection() as HttpURLConnection
                        up.requestMethod = "POST"
                        up.doOutput = true
                        val payload = "concurrent-upload-$it".toByteArray()
                        up.setFixedLengthStreamingMode(payload.size)
                        up.outputStream.use { os -> os.write(payload) }
                        if (up.responseCode != 200) failures.incrementAndGet()
                        up.disconnect()
                    } catch (_: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(30, TimeUnit.SECONDS))
            assertEquals(0, failures.get(), "All 20 concurrent WebDrop downloads & uploads must succeed")
            val uploadedFiles = webRecv.listFiles()?.filter { it.isFile && !it.name.endsWith(SafeFileNaming.PART_SUFFIX) }.orEmpty()
            assertEquals(10, uploadedFiles.size, "All 10 same-named concurrent uploads must be preserved without overwriting")
        } finally {
            pool.shutdownNow()
            server.stop()
        }
    }

    @Test
    fun `Scenario 3A - 10,000 tiny files storm across 50 subdirectories with zero EMFILE or OOM`() {
        val dir = Files.createTempDirectory("drop-battle-10k").toFile()
        val srcRoot = File(dir, "Storm10K").apply { mkdirs() }
        val recvDir = File(dir, "recv").apply { mkdirs() }

        for (d in 0 until 50) {
            val sub = File(srcRoot, "dir_$d").apply { mkdirs() }
            for (f in 0 until 200) {
                File(sub, "f_${d}_$f.txt").writeText("payload-$d-$f")
            }
        }
        val specs = SafeFileNaming.expandFilesAndFolders(listOf(srcRoot))
        assertEquals(10_000, specs.size)

        val cfg = TransferConfig(chunkSizeBytes = 64 * 1024)
        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newSingleThreadExecutor()

        try {
            serverTransport.bindServer(0).use { server ->
                val rf = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        var tidHex = ""
                        MultiLaneTransferCoordinator(cfg, maxLanes = 4).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "StormRecv",
                            openTarget = { entry ->
                                val pf = SafeFileNaming.resolvePartFile(recvDir, tidHex, entry.fileIndex, entry.relativePath)
                                pf.absolutePath to LocalWritableHandle(
                                    file = pf,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = { SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, false) },
                                )
                            },
                            onApprovalRequired = { _, _, m -> tidHex = ChunkHasher.toHex(m.transferId); true },
                        )
                    }
                }
                val sr = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    MultiLaneTransferCoordinator(cfg, maxLanes = 4).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "StormSend",
                        files = specs,
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                val rr = rf.get(120, TimeUnit.SECONDS)
                assertTrue(sr is TransferResult.Completed, "10k send expected Completed, got $sr")
                assertTrue(rr is TransferResult.Completed, "10k recv expected Completed, got $rr")
                assertEquals(10_000, (rr as TransferResult.Completed).totalFiles)
                assertTrue(File(recvDir, "Storm10K/dir_0/f_0_0.txt").isFile)
                assertTrue(File(recvDir, "Storm10K/dir_49/f_49_199.txt").isFile)
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `Scenario 3B - 8 GiB virtual streaming offset math and flat heap under 64 MB plus LAN Radar UDP flood`() {
        // 1. Verify 64-bit offsets > 4 GiB (8 GiB file) stream cleanly without heap bloat
        val eightGiB = 8L * 1024L * 1024L * 1024L
        val entry = dev.drop.protocol.DropFrame.FileEntry(
            fileIndex = 0,
            relativePath = "ubuntu_8gb.iso",
            sizeBytes = eightGiB,
            chunkCount = (eightGiB / (4L * 1024 * 1024)).toInt(), // 2048 chunks of 4 MiB
        )
        assertEquals(eightGiB - 4L * 1024 * 1024, entry.chunkOffset(2047, 4 * 1024 * 1024))
        assertEquals(4 * 1024 * 1024, entry.chunkLength(2047, 4 * 1024 * 1024))

        // Stream 128 MiB through virtual handles (zero disk space) & assert heap growth < 64 MB
        System.gc()
        val rt = Runtime.getRuntime()
        val heapBefore = rt.totalMemory() - rt.freeMemory()
        val streamSize = 128L * 1024L * 1024L
        val receivedBytesCount = AtomicLong(0L)
        val virtualSpec = OutgoingFileSpec("virtual_8gb_slice.iso", streamSize) {
            object : ReadableFileHandle {
                override val length: Long = streamSize
                override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                    val v = ((offset shr 16) and 0xFF).toByte()
                    java.util.Arrays.fill(buffer, 0, length, v)
                    return length
                }
                override fun close() = Unit
            }
        }
        val cfg = TransferConfig(chunkSizeBytes = 2 * 1024 * 1024)
        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newSingleThreadExecutor()
        try {
            serverTransport.bindServer(0).use { server ->
                val rf = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator(cfg, maxLanes = 4).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "HeapRecv",
                            openTarget = {
                                "virtual" to object : WritableFileHandle {
                                    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
                                        receivedBytesCount.addAndGet(length.toLong())
                                    }
                                    override fun sync() = Unit
                                    override fun close() = Unit
                                }
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }
                val sr = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    MultiLaneTransferCoordinator(cfg, maxLanes = 4).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "HeapSend",
                        files = listOf(virtualSpec),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                val rr = rf.get(30, TimeUnit.SECONDS)
                assertTrue(sr is TransferResult.Completed)
                assertTrue(rr is TransferResult.Completed)
                assertEquals(streamSize, receivedBytesCount.get())
            }
        } finally {
            ex.shutdownNow()
        }
        System.gc()
        val heapAfter = rt.totalMemory() - rt.freeMemory()
        val growthMb = ((heapAfter - heapBefore).coerceAtLeast(0L)) / (1024.0 * 1024.0)
        assertTrue(growthMb < 64.0, "Heap growth must stay < 64 MB, observed ${String.format("%.1f", growthMb)} MB")

        // 2. Desktop LAN Radar UDP flood: 100 noisy/malformed packets + valid beacon
        val testPort = 44599
        val radar = DesktopLanRadar(
            localDeviceName = "LocalPC",
            localTcpPortProvider = { 44589 },
            localFingerprintPrefixProvider = { "aaaaaaaaaaaaaaaa" },
            discoveryPort = testPort,
        )
        radar.start()
        try {
            Thread.sleep(150)
            DatagramSocket().use { tx ->
                val localhost = InetAddress.getByName("127.0.0.1")
                repeat(100) { i ->
                    val garbage = "NOISE-$i-\u0000-|||||".toByteArray()
                    tx.send(DatagramPacket(garbage, garbage.size, localhost, testPort))
                }
                val valid = DesktopLanRadar.buildBeacon("PeerPC", 44589, "bbbbbbbbbbbbbbbb").toByteArray()
                repeat(5) { tx.send(DatagramPacket(valid, valid.size, localhost, testPort)) }
            }
            Thread.sleep(300)
            val found = radar.currentPeers()
            assertEquals(1, found.size, "Must deduplicate valid peer and ignore all 100 noisy packets")
            assertEquals("PeerPC", found.first().deviceName)
        } finally {
            radar.stop()
        }
    }

    @Test
    fun `Scenario 4 - Simultaneous 2-way bidirectional transfer stress (50 files each direction concurrently)`() {
        val dir = Files.createTempDirectory("drop-battle-bidir").toFile()
        val filesA = (0 until 50).map { i -> File(dir, "a_$i.bin").apply { writeBytes(ByteArray(32 * 1024) { ((i + it) % 251).toByte() }) } }
        val filesB = (0 until 50).map { i -> File(dir, "b_$i.bin").apply { writeBytes(ByteArray(32 * 1024) { ((i * 3 + it) % 251).toByte() }) } }
        val recvA = File(dir, "recvA").apply { mkdirs() }
        val recvB = File(dir, "recvB").apply { mkdirs() }

        val ctrlA = DesktopTransferController(receiveDir = recvA).apply { autoAcceptIncoming = true }
        val ctrlB = DesktopTransferController(receiveDir = recvB).apply { autoAcceptIncoming = true }
        val readyLatch = CountDownLatch(2)
        var portA = 0
        var portB = 0
        val recvDone = CountDownLatch(2)

        ctrlA.startReceiving(
            onEndpointReady = { if (portA == 0) { portA = it.port; readyLatch.countDown() } },
            onStatus = {},
            onProgress = {},
            onCompleted = { if (it is TransferResult.Completed) recvDone.countDown() },
        )
        ctrlB.startReceiving(
            onEndpointReady = { if (portB == 0) { portB = it.port; readyLatch.countDown() } },
            onStatus = {},
            onProgress = {},
            onCompleted = { if (it is TransferResult.Completed) recvDone.countDown() },
        )
        try {
            assertTrue(readyLatch.await(10, TimeUnit.SECONDS))
            val sendDone = CountDownLatch(2)
            var resA: TransferResult? = null
            var resB: TransferResult? = null

            // Fire both directions at the exact same millisecond!
            ctrlA.sendFiles("127.0.0.1:$portB", filesA, onStatus = {}, onProgress = {}, onFinished = { resA = it; sendDone.countDown() })
            ctrlB.sendFiles("127.0.0.1:$portA", filesB, onStatus = {}, onProgress = {}, onFinished = { resB = it; sendDone.countDown() })

            assertTrue(sendDone.await(30, TimeUnit.SECONDS))
            assertTrue(recvDone.await(30, TimeUnit.SECONDS))
            assertTrue(resA is TransferResult.Completed, "A->B failed: $resA")
            assertTrue(resB is TransferResult.Completed, "B->A failed: $resB")
            assertEquals(50, recvB.listFiles()?.count { it.isFile && !it.name.endsWith(SafeFileNaming.PART_SUFFIX) })
            assertEquals(50, recvA.listFiles()?.count { it.isFile && !it.name.endsWith(SafeFileNaming.PART_SUFFIX) })
        } finally {
            ctrlA.stopReceiving()
            ctrlB.stopReceiving()
        }
    }

    private fun runInterruptedPass(
        server: dev.drop.transport.TransportServer,
        clientTransport: TcpTlsTransport,
        cfg: TransferConfig,
        resumeStore: ResumeStore,
        spec: OutgoingFileSpec,
        recvDir: File,
        stopAtFraction: Float,
        killHelpers: Boolean,
        ex: java.util.concurrent.ExecutorService,
    ) {
        val cancel = AtomicBoolean(false)
        val helperConns = java.util.Collections.synchronizedList(mutableListOf<dev.drop.transport.TransportConnection>())
        val helpersKilled = AtomicBoolean(false)

        val recvFuture = ex.submit<TransferResult> {
            server.accept().use { conn ->
                var tidHex = ""
                MultiLaneTransferCoordinator(cfg, resumeStore, maxLanes = 4).receiveFiles(
                    server = server,
                    primaryConnection = conn,
                    localDeviceName = "ChaosRecv",
                    openTarget = { entry ->
                        val pf = SafeFileNaming.resolvePartFile(recvDir, tidHex, entry.fileIndex, entry.relativePath)
                        pf.absolutePath to LocalWritableHandle(
                            file = pf,
                            expectedSizeBytes = entry.sizeBytes,
                            allowedParentDir = recvDir,
                            publishTargetResolver = { SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, false) },
                        )
                    },
                    onApprovalRequired = { _, _, m -> tidHex = ChunkHasher.toHex(m.transferId); true },
                )
            }
        }
        clientTransport.connect("127.0.0.1", server.port).use { conn ->
            MultiLaneTransferCoordinator(cfg, maxLanes = 4).sendFiles(
                primaryConnection = conn,
                localDeviceName = "ChaosSend",
                files = listOf(spec),
                openHelperConnection = {
                    clientTransport.connect("127.0.0.1", server.port).also { helperConns += it }
                },
                cancelFlag = cancel,
                onProgress = { p ->
                    if (killHelpers && p.fraction >= 0.15f && helpersKilled.compareAndSet(false, true)) {
                        synchronized(helperConns) { helperConns.take(2) }.forEach { runCatching { it.close() } }
                    }
                    if (p.fraction >= stopAtFraction) {
                        cancel.set(true)
                    }
                },
            )
        }
        recvFuture.get(20, TimeUnit.SECONDS)
    }

    private fun sha256File(file: File): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val b = ByteArray(128 * 1024)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(b)
                if (n <= 0) break
                md.update(b, 0, n)
            }
        }
        return md.digest()
    }

    @Test
    fun `Scenario 7 - Extreme Turbo dual-interface bonding (USB + Wi-Fi) with mid-transfer USB unplug failover and exact SHA-256`() {
        val dir = Files.createTempDirectory("drop-battle-extreme-turbo").toFile()
        val srcFile = File(dir, "extreme_turbo_movie.bin")
        val totalSize = 16 * 1024 * 1024 // 16 MiB (64 chunks of 256 KiB)
        val rng = Random(20261230L)
        val buf = ByteArray(1024 * 1024)
        srcFile.outputStream().use { out ->
            repeat(totalSize / buf.size) {
                rng.nextBytes(buf)
                out.write(buf)
            }
        }
        val expectedSha = sha256File(srcFile)
        val recvDir = File(dir, "recv").apply { mkdirs() }
        val cfg = TransferConfig(chunkSizeBytes = 256 * 1024)
        val spec = OutgoingFileSpec(srcFile.name, srcFile.length()) { LocalReadableHandle(srcFile) }

        // Single receiver TLS identity bound to TWO endpoints (simulating USB-C + 5 GHz Wi-Fi)
        val receiverTransport = TcpTlsTransport(requireTls13 = true)
        val senderTransport = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newCachedThreadPool()

        try {
            receiverTransport.bindServer(0).use { usbServer ->
                receiverTransport.bindServer(0).use { wifiServer ->
                    val recvFuture = ex.submit<TransferResult> {
                        usbServer.accept().use { primaryUsbConn ->
                            var tidHex = ""
                            MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).receiveFiles(
                                server = usbServer,
                                secondaryServer = wifiServer,
                                primaryConnection = primaryUsbConn,
                                localDeviceName = "TurboRecv",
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

                    val usbHelperConns = java.util.Collections.synchronizedList(mutableListOf<dev.drop.transport.TransportConnection>())
                    val sawDualBonded = AtomicBoolean(false)
                    val sawBothPipesActive = AtomicBoolean(false)
                    val usbUnplugged = AtomicBoolean(false)

                    val sendRes = senderTransport.connect("127.0.0.1", usbServer.port).use { primaryUsbConn ->
                        MultiLaneTransferCoordinator(cfg, maxLanes = 4, minChunksForMultiLane = 4).sendFiles(
                            primaryConnection = primaryUsbConn,
                            localDeviceName = "TurboSend",
                            files = listOf(spec),
                            primaryMedium = MultiLaneTransferCoordinator.LaneMedium.WIRED,
                            openHelperConnectionForLane = { laneId ->
                                if (laneId == 1) {
                                    // Lane 1 over USB-C (WIRED)
                                    val c = senderTransport.connect("127.0.0.1", usbServer.port)
                                    usbHelperConns += c
                                    c to MultiLaneTransferCoordinator.LaneMedium.WIRED
                                } else {
                                    // Lanes 2-3 over 5 GHz Wi-Fi (WIRELESS)
                                    senderTransport.connect("127.0.0.1", wifiServer.port) to MultiLaneTransferCoordinator.LaneMedium.WIRELESS
                                }
                            },
                            onProgress = { prog ->
                                if (prog.isDualBonded) sawDualBonded.set(true)
                                if (prog.wiredBytesPerSec > 0L && prog.wirelessBytesPerSec > 0L) {
                                    sawBothPipesActive.set(true)
                                }
                                // Violently unplug USB-C (kill Lane 0 + Lane 1!) at 35% progress
                                if (prog.fraction >= 0.35f && usbUnplugged.compareAndSet(false, true)) {
                                    runCatching { primaryUsbConn.close() }
                                    synchronized(usbHelperConns) { usbHelperConns.toList() }.forEach { runCatching { it.close() } }
                                }
                            },
                        )
                    }

                    val recvRes = recvFuture.get(30, TimeUnit.SECONDS)
                    assertTrue(sawDualBonded.get(), "Expected isDualBonded == true")
                    assertTrue(sawBothPipesActive.get(), "Expected BOTH USB (wired) and Wi-Fi (wireless) lanes to carry data")
                    assertTrue(usbUnplugged.get(), "Expected simulated USB unplug to fire mid-transfer")
                    assertTrue(sendRes is TransferResult.Completed, "Sender must survive USB unplug via Wi-Fi failover, got $sendRes")
                    assertTrue(recvRes is TransferResult.Completed, "Receiver must survive USB unplug via Wi-Fi failover, got $recvRes")
                    val published = File(recvDir, srcFile.name)
                    assertTrue(published.isFile, "Final file must be atomically published")
                    assertEquals(srcFile.length(), published.length())
                    assertArrayEquals(expectedSha, sha256File(published), "Final SHA-256 must match source byte-for-byte after USB unplug failover")
                }
            }
        } finally {
            ex.shutdownNow()
        }
    }
}
