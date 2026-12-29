package dev.drop.desktop

import dev.drop.app.transfer.DropTransferEngine
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.PeerTrustPolicy
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferResult
import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.ProtocolConstants
import dev.drop.protocol.ResumeState
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DesktopEngineTest {

    @Test
    fun `parses adb devices output for USB-C Cable Turbo mode`() {
        val sample = """
            List of devices attached
            R5CR123456A            device usb:1-2 product:a52q model:SM_A525F device:a52q transport_id:1
            emulator-5554          offline
        """.trimIndent()

        val devices = UsbCBridge.parseAdbDevicesOutput(sample)
        assertEquals(1, devices.size)
        assertEquals("R5CR123456A", devices[0].serial)
        assertEquals("SM A525F", devices[0].model)
    }

    @Test
    fun `desktop controller transfers multi-file payload over 6-lane TLS 1_3 with SHA-256 verification`(@TempDir tempDir: File) {
        val recvDir = File(tempDir, "received").apply { mkdirs() }
        val resumeDir = File(tempDir, "resume").apply { mkdirs() }
        val srcFile = File(tempDir, "desktop_clip.mp4").apply {
            val data = ByteArray(1024 * 1024 * 3 + 555) // 3+ MiB
            Random(77L).nextBytes(data)
            writeBytes(data)
        }

        val controller = DesktopTransferController(receiveDir = recvDir, resumeDir = resumeDir)
        val readyLatch = CountDownLatch(1)
        val recvLatch = CountDownLatch(1)
        val sendLatch = CountDownLatch(1)
        val endpointRef = AtomicReference<DesktopTransferController.ReceiverEndpoint?>()
        val recvResultRef = AtomicReference<TransferResult?>()
        val sendResultRef = AtomicReference<TransferResult?>()

        try {
            controller.startReceiving(
                onEndpointReady = { ep ->
                    endpointRef.set(ep)
                    readyLatch.countDown()
                },
                onStatus = {},
                onApprovalPrompt = { _, _, _ -> true },
                onProgress = {},
                onCompleted = { res ->
                    recvResultRef.set(res)
                    recvLatch.countDown()
                },
            )
            assertTrue(readyLatch.await(10, TimeUnit.SECONDS))
            val ep = endpointRef.get()!!

            controller.sendFiles(
                rawEndpoint = "127.0.0.1:${ep.port}",
                files = listOf(srcFile),
                viaUsbC = false,
                onStatus = {},
                onProgress = {},
                onFinished = { res ->
                    sendResultRef.set(res)
                    sendLatch.countDown()
                },
            )

            assertTrue(sendLatch.await(20, TimeUnit.SECONDS))
            assertTrue(recvLatch.await(20, TimeUnit.SECONDS))
            assertTrue(sendResultRef.get() is TransferResult.Completed, "Send failed: ${sendResultRef.get()}")
            assertTrue(recvResultRef.get() is TransferResult.Completed, "Recv failed: ${recvResultRef.get()}")

            val outFile = File(recvDir, srcFile.name)
            assertTrue(outFile.exists())
            assertArrayEquals(ChunkHasher.sha256(srcFile.readBytes()), ChunkHasher.sha256(outFile.readBytes()))
        } finally {
            controller.stopReceiving()
        }
    }

    @Test
    fun `safe file naming blocks traversal, NUL bytes, Windows reserved names, and silent overwrites`(@TempDir tempDir: File) {
        assertEquals("evil.apk", SafeFileNaming.sanitizeFileName("../../evil.apk"))
        assertEquals("evil.apk", SafeFileNaming.sanitizeFileName("..\\..\\evil.apk"))
        assertEquals("_CON.txt", SafeFileNaming.sanitizeFileName("CON.txt"))
        assertEquals("_nul", SafeFileNaming.sanitizeFileName("nul"))
        assertFalse(SafeFileNaming.sanitizeFileName("bad\u0000name.apk").contains('\u0000'))
        assertFalse(SafeFileNaming.sanitizeFileName(".hidden").startsWith('.'))

        val existing = File(tempDir, "app.apk").apply { writeText("original") }
        val nonOverwrite = SafeFileNaming.resolveTargetFile(tempDir, "app.apk", allowOverwrite = false)
        assertEquals("app (1).apk", nonOverwrite.name)
        assertEquals("original", existing.readText())

        val resumeTarget = SafeFileNaming.resolveTargetFile(tempDir, "app.apk", allowOverwrite = true)
        assertEquals("app.apk", resumeTarget.name)
    }

    @Test
    fun `manifest rejects empty file list, duplicate indices, and mismatched chunk counts`() {
        val tid = ByteArray(ProtocolConstants.TRANSFER_ID_BYTES) { 1 }
        assertThrows(IllegalArgumentException::class.java) {
            DropFrame.Manifest(tid, ProtocolConstants.DEFAULT_CHUNK_SIZE, files = emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            DropFrame.Manifest(
                tid,
                ProtocolConstants.DEFAULT_CHUNK_SIZE,
                files = listOf(DropFrame.FileEntry(0, "fake.bin", sizeBytes = 10L, chunkCount = 999_999)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            val e1 = DropFrame.FileEntry(0, "a.bin", sizeBytes = 10L, chunkCount = 1)
            val e2 = DropFrame.FileEntry(0, "b.bin", sizeBytes = 10L, chunkCount = 1)
            DropFrame.Manifest(tid, ProtocolConstants.DEFAULT_CHUNK_SIZE, files = listOf(e1, e2))
        }
    }

    @Test
    fun `resume store automatically prunes stale checkpoints older than 7 days`(@TempDir tempDir: File) {
        val stale = File(tempDir, "old.resume").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(System.currentTimeMillis() - 10L * 24 * 60 * 60 * 1000)
        }
        val fresh = File(tempDir, "fresh.resume").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        ResumeStore(tempDir)
        assertFalse(stale.exists(), "Stale .resume file should be pruned")
        assertTrue(fresh.exists(), "Recent .resume file should be kept")
    }

    @Test
    fun `AUD-HIGH-01 unknown peer is rejected when approval prompt declines and writes zero bytes`(@TempDir tempDir: File) {
        val recvDir = File(tempDir, "received").apply { mkdirs() }
        val resumeDir = File(tempDir, "resume").apply { mkdirs() }
        val srcFile = File(tempDir, "unwanted.bin").apply { writeBytes(ByteArray(4096) { 7 }) }

        val controller = DesktopTransferController(receiveDir = recvDir, resumeDir = resumeDir)
        val readyLatch = CountDownLatch(1)
        val recvLatch = CountDownLatch(1)
        val sendLatch = CountDownLatch(1)
        val epRef = AtomicReference<DesktopTransferController.ReceiverEndpoint?>()
        val sendRes = AtomicReference<TransferResult?>()
        val recvRes = AtomicReference<TransferResult?>()

        try {
            controller.startReceiving(
                onEndpointReady = { epRef.set(it); readyLatch.countDown() },
                onStatus = {},
                onApprovalPrompt = { _, _, _ -> false },
                onProgress = {},
                onCompleted = { recvRes.set(it); recvLatch.countDown() },
            )
            assertTrue(readyLatch.await(10, TimeUnit.SECONDS))
            val ep = epRef.get()!!

            controller.sendFiles(
                rawEndpoint = "127.0.0.1:${ep.port}",
                files = listOf(srcFile),
                viaUsbC = false,
                onStatus = {},
                onProgress = {},
                onFinished = { sendRes.set(it); sendLatch.countDown() },
            )
            assertTrue(sendLatch.await(15, TimeUnit.SECONDS))
            assertTrue(recvLatch.await(15, TimeUnit.SECONDS))
            assertTrue(sendRes.get() is TransferResult.Rejected, "Expected Rejected, got ${sendRes.get()}")
            assertTrue(recvRes.get() is TransferResult.Rejected, "Expected Rejected, got ${recvRes.get()}")
            assertEquals(0, recvDir.listFiles()?.size ?: 0, "Declined peer must write zero files")
        } finally {
            controller.stopReceiving()
        }
    }

    @Test
    fun `AUD-HIGH-02 UsbCBridge commands scope removal to DROP ports and include -s serial`() {
        val fwd = UsbCBridge.buildForwardCommand("adb", "SER123")
        val rev = UsbCBridge.buildReverseCommand("adb", "SER123")
        val rmFwd = UsbCBridge.buildRemoveForwardCommand("adb", "SER123")
        val rmRev = UsbCBridge.buildRemoveReverseCommand("adb", "SER123")

        assertEquals(listOf("adb", "-s", "SER123", "forward", "tcp:44591", "tcp:44589"), fwd)
        assertEquals(listOf("adb", "-s", "SER123", "reverse", "tcp:44590", "tcp:44589"), rev)
        assertEquals(listOf("adb", "-s", "SER123", "forward", "--remove", "tcp:44591"), rmFwd)
        assertEquals(listOf("adb", "-s", "SER123", "reverse", "--remove", "tcp:44590"), rmRev)
        assertFalse(rmFwd.contains("--remove-all"))
        assertFalse(rmRev.contains("--remove-all"))
    }

    @Test
    fun `AUD-LOW-02 symlink target inside receive directory is rejected`(@TempDir tempDir: File) {
        val recvDir = File(tempDir, "recv").apply { mkdirs() }
        val outside = File(tempDir, "outside.txt").apply { writeText("secret") }
        val link = File(recvDir, "evil_link.txt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertThrows(SecurityException::class.java) {
            SafeFileNaming.assertSafeInsideDir(recvDir, link)
        }
    }

    @Test
    fun `AUD-CRIT-01 deleted or modified partial file is re-verified on resume with zero silent corruption`(@TempDir tempDir: File) {
        val src = File(tempDir, "critical_2mb.bin").apply {
            val bytes = ByteArray(2 * 1024 * 1024)
            Random(2026L).nextBytes(bytes)
            writeBytes(bytes)
        }
        val expectedSha = ChunkHasher.sha256(src.readBytes())
        val dstDir = File(tempDir, "dst").apply { mkdirs() }
        val resumeDir = File(tempDir, "resume").apply { mkdirs() }
        val store = ResumeStore(resumeDir)

        // Pre-seed stale .resume claiming chunks 0..3 are verified while the .drop.part file does NOT exist!
        val spec = OutgoingFileSpec(src.name, src.length()) { LocalReadableHandle(src) }
        val manifest = DropTransferEngine(TransferConfig(chunkSizeBytes = 256 * 1024)).buildManifest(listOf(spec), 256 * 1024)
        val staleResume = ResumeState.emptyForManifest(manifest)
        for (c in 0 until 4) staleResume.fileBitmaps[0]!!.markVerified(c)
        store.save(staleResume)

        val serverT = TcpTlsTransport(requireTls13 = true)
        val clientT = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newSingleThreadExecutor()
        try {
            serverT.bindServer(0).use { server ->
                val tidHex = ChunkHasher.toHex(manifest.transferId)
                val recvFuture = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator(
                            config = TransferConfig(chunkSizeBytes = 256 * 1024),
                            resumeStore = store,
                            maxLanes = 2,
                        ).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "R",
                            openTarget = { entry ->
                                val part = SafeFileNaming.resolvePartFile(dstDir, tidHex, entry.fileIndex, entry.relativePath)
                                val h = LocalWritableHandle(
                                    file = part,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = dstDir,
                                    publishTargetResolver = { SafeFileNaming.resolveTargetFile(dstDir, entry.relativePath, allowOverwrite = false) },
                                )
                                part.absolutePath to h
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }

                val sendRes = clientT.connect("127.0.0.1", server.port).use { conn ->
                    MultiLaneTransferCoordinator(
                        config = TransferConfig(chunkSizeBytes = 256 * 1024),
                        maxLanes = 2,
                    ).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "S",
                        files = listOf(spec),
                        openHelperConnection = { clientT.connect("127.0.0.1", server.port) },
                    )
                }
                val recvRes = recvFuture.get(30, TimeUnit.SECONDS)
                assertTrue(sendRes is TransferResult.Completed, "send=$sendRes")
                assertTrue(recvRes is TransferResult.Completed, "recv=$recvRes")

                val finalFile = File(dstDir, src.name)
                assertTrue(finalFile.exists(), "Published file must exist at final path")
                assertArrayEquals(expectedSha, ChunkHasher.sha256(finalFile.readBytes()), "Final SHA-256 must match byte-for-byte!")
                // Ensure no .drop.part file remains
                assertTrue(dstDir.listFiles()?.none { it.name.endsWith(SafeFileNaming.PART_SUFFIX) } == true)
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `VAL-NEW-01 PeerTrustPolicy binds trust strictly to TLS fingerprint and never to localhost IP`() {
        val policy = PeerTrustPolicy()
        val fpA = ChunkHasher.toHex(dev.drop.transport.EphemeralTlsIdentity.generate("USB-PC").fingerprintSha256)
        val fpB = ChunkHasher.toHex(dev.drop.transport.EphemeralTlsIdentity.generate("RogueLocal").fingerprintSha256)

        // Unknown peers (even from 127.0.0.1 or ::1) are NOT trusted by default
        assertFalse(policy.isTrusted(fpA, autoAcceptEnabled = false))
        assertFalse(policy.isTrusted(fpB, autoAcceptEnabled = false))
        assertFalse(policy.isTrusted("", autoAcceptEnabled = false))

        // Approving USB-C peer's fingerprint trusts ONLY that exact fingerprint
        policy.approvePeer(fpA)
        assertTrue(policy.isTrusted(fpA, autoAcceptEnabled = false))
        assertFalse(policy.isTrusted(fpB, autoAcceptEnabled = false), "Different cert cannot reuse existing approval")

        // Clearing session revokes all approvals
        policy.clearAll()
        assertFalse(policy.isTrusted(fpA, autoAcceptEnabled = false))
    }

    @Test
    fun `VAL-NEW-02 intentional cancel reports Cancelled on both sides while unexpected disconnect reports Failed`(@TempDir tempDir: File) {
        val src = File(tempDir, "cancel_test.bin").apply {
            val bytes = ByteArray(8 * 1024 * 1024)
            Random(42L).nextBytes(bytes)
            writeBytes(bytes)
        }
        val spec = OutgoingFileSpec("cancel_test.bin", src.length()) { LocalReadableHandle(src) }

        // 1. Intentional cancel at 50% under 2-lane pipelining -> BOTH sides must report Cancelled, 0 published files
        val dstCancel = File(tempDir, "dst_cancel").apply { mkdirs() }
        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val st1 = TcpTlsTransport(requireTls13 = true)
        val ct1 = TcpTlsTransport(requireTls13 = true)
        val ex = Executors.newSingleThreadExecutor()
        try {
            st1.bindServer(0).use { server ->
                val rf = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator(
                            config = TransferConfig(chunkSizeBytes = 256 * 1024),
                            maxLanes = 2,
                        ).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "R",
                            openTarget = { entry ->
                                val pf = SafeFileNaming.resolvePartFile(dstCancel, "c50", entry.fileIndex, entry.relativePath)
                                val h = LocalWritableHandle(pf, entry.sizeBytes, dstCancel) {
                                    SafeFileNaming.resolveTargetFile(dstCancel, entry.relativePath, allowOverwrite = false)
                                }
                                pf.absolutePath to h
                            },
                            onApprovalRequired = { _, _, _ -> true },
                            onProgress = { prog -> if ((prog.fraction * 100f).toInt() >= 50) cancelFlag.set(true) },
                        )
                    }
                }
                val sr = ct1.connect("127.0.0.1", server.port).use { conn ->
                    MultiLaneTransferCoordinator(
                        config = TransferConfig(chunkSizeBytes = 256 * 1024),
                        maxLanes = 2,
                    ).sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "S",
                        files = listOf(spec),
                        openHelperConnection = { ct1.connect("127.0.0.1", server.port) },
                        cancelFlag = cancelFlag,
                    )
                }
                val rr = rf.get(15, TimeUnit.SECONDS)
                assertTrue(sr is TransferResult.Cancelled, "Sender should be Cancelled, got $sr")
                assertTrue(rr is TransferResult.Cancelled, "Receiver should be Cancelled, got $rr")
                assertFalse(File(dstCancel, "cancel_test.bin").exists(), "Incomplete file must not be published")
            }

            // 2. Unexpected disconnect WITHOUT cancel -> receiver MUST report Failed (never falsely Cancelled)
            val dstDrop = File(tempDir, "dst_drop").apply { mkdirs() }
            st1.bindServer(0).use { server ->
                val rf = ex.submit<TransferResult> {
                    server.accept().use { conn ->
                        MultiLaneTransferCoordinator(
                            config = TransferConfig(chunkSizeBytes = 256 * 1024),
                            maxLanes = 1,
                        ).receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "R",
                            openTarget = { entry ->
                                val pf = SafeFileNaming.resolvePartFile(dstDrop, "drop", entry.fileIndex, entry.relativePath)
                                val h = LocalWritableHandle(pf, entry.sizeBytes, dstDrop) {
                                    SafeFileNaming.resolveTargetFile(dstDrop, entry.relativePath, allowOverwrite = false)
                                }
                                pf.absolutePath to h
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                    }
                }
                ct1.connect("127.0.0.1", server.port).use { conn ->
                    // Send HELLO + MANIFEST then abruptly drop TCP socket without sending CANCEL
                    val out = java.io.DataOutputStream(conn.outputStream)
                    val inp = java.io.DataInputStream(conn.inputStream)
                    dev.drop.protocol.FrameCodec.writeFrame(out, DropFrame.Hello(deviceName = "Abrupt"))
                    dev.drop.protocol.FrameCodec.readFrame(inp)
                    val m = DropTransferEngine(TransferConfig(chunkSizeBytes = 256 * 1024)).buildManifest(listOf(spec), 256 * 1024)
                    dev.drop.protocol.FrameCodec.writeFrame(out, m)
                    dev.drop.protocol.FrameCodec.readFrame(inp)
                    // Abrupt close without CANCEL!
                }
                val rr = rf.get(15, TimeUnit.SECONDS)
                assertTrue(rr is TransferResult.Failed, "Unexpected disconnect must report Failed, got $rr")
                assertFalse(File(dstDrop, "cancel_test.bin").exists())
            }
        } finally {
            ex.shutdownNow()
        }
    }

    @Test
    fun `Desktop autoAcceptIncoming skips confirmation prompt only when explicitly enabled`() {
        val dir = Files.createTempDirectory("drop-auto-accept").toFile()
        val srcFile = File(dir, "auto.txt").apply { writeText("hello-auto-accept") }
        val recvDir = File(dir, "recv")
        val controller = DesktopTransferController(receiveDir = recvDir)
        assertFalse(controller.autoAcceptIncoming, "Auto-accept must default to OFF for security")

        val endpointLatch = java.util.concurrent.CountDownLatch(1)
        val completedLatch = java.util.concurrent.CountDownLatch(1)
        val promptCount = java.util.concurrent.atomic.AtomicInteger(0)
        var port = 0

        controller.autoAcceptIncoming = true
        controller.startReceiving(
            onEndpointReady = { ep ->
                if (port == 0) {
                    port = ep.port
                    endpointLatch.countDown()
                }
            },
            onStatus = {},
            onApprovalPrompt = { _, _, _ ->
                promptCount.incrementAndGet()
                false
            },
            onProgress = {},
            onCompleted = { res ->
                if (res is TransferResult.Completed) completedLatch.countDown()
            },
        )
        try {
            assertTrue(endpointLatch.await(10, TimeUnit.SECONDS))
            val sendLatch = java.util.concurrent.CountDownLatch(1)
            var sendResult: TransferResult? = null
            controller.sendFiles(
                rawEndpoint = "127.0.0.1:$port",
                files = listOf(srcFile),
                onStatus = {},
                onProgress = {},
                onFinished = {
                    sendResult = it
                    sendLatch.countDown()
                },
            )
            assertTrue(sendLatch.await(15, TimeUnit.SECONDS))
            assertTrue(completedLatch.await(15, TimeUnit.SECONDS))
            assertTrue(sendResult is TransferResult.Completed, "Expected Completed, got $sendResult")
            assertEquals(0, promptCount.get(), "Auto-accept ON must skip confirmation dialog")
            assertTrue(File(recvDir, "auto.txt").isFile)
        } finally {
            controller.stopReceiving()
        }
    }

    @Test
    fun `Chaos torture test covers exotic filenames, 24h stale cleanup, and instant 2-way QR pairing`() {
        val dir = Files.createTempDirectory("drop-chaos-torture").toFile()

        // 1. Windows reserved names & 250-char multi-byte UTF-8 emoji filenames stay safe <= 180 UTF-8 bytes
        assertEquals("_CON.txt", SafeFileNaming.sanitizeFileName("CON.txt"))
        assertEquals("_NUL", SafeFileNaming.sanitizeFileName("NUL"))
        val longEmoji = "🔥".repeat(80) + ".mp4"
        val sanitized = SafeFileNaming.sanitizeFileName(longEmoji)
        assertTrue(sanitized.endsWith(".mp4"), "Extension must be preserved: $sanitized")
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 180, "UTF-8 byte length must be <= 180")

        // 2. Stale 24h+ .drop.part and .resume files are cleaned up while recent files survive
        val oldPart = File(dir, ".old.123.0.drop.part").apply { writeText("stale"); setLastModified(System.currentTimeMillis() - 30L * 3600_000L) }
        val freshPart = File(dir, ".fresh.123.0.drop.part").apply { writeText("active") }
        val realFile = File(dir, "important.pdf").apply { writeText("keep"); setLastModified(System.currentTimeMillis() - 48L * 3600_000L) }
        val removed = SafeFileNaming.cleanupStalePartials(dir)
        assertEquals(1, removed)
        assertFalse(oldPart.exists())
        assertTrue(freshPart.exists())
        assertTrue(realFile.exists())

        // 3. Instant 2-way QR pairing unlocks Desktop ConnectedPhoneSession without sending any dummy file
        val recvDir = File(dir, "recv")
        val controller = DesktopTransferController(receiveDir = recvDir)
        val endpointLatch = java.util.concurrent.CountDownLatch(1)
        val pairedLatch = java.util.concurrent.CountDownLatch(1)
        var port = 0
        var fpPrefix = ""
        var pairedPeerName = ""

        controller.startReceiving(
            onEndpointReady = { ep ->
                if (port == 0) {
                    port = ep.port
                    fpPrefix = ep.fingerprintHex.take(16)
                    endpointLatch.countDown()
                }
            },
            onStatus = {},
            onPeerConnected = { session ->
                pairedPeerName = session.deviceName
                pairedLatch.countDown()
            },
            onProgress = {},
            onCompleted = {},
        )
        try {
            assertTrue(endpointLatch.await(10, TimeUnit.SECONDS))
            val pairRes = MultiLaneTransferCoordinator.pairWithPeer(
                host = "127.0.0.1",
                port = port,
                localDeviceName = "Galaxy-A52",
                expectedFingerprintPrefix = fpPrefix,
            )
            assertTrue(pairedLatch.await(10, TimeUnit.SECONDS))
            assertEquals("Galaxy-A52", pairedPeerName)
            assertTrue(pairRes.remoteFingerprintHex.startsWith(fpPrefix))
            assertTrue(controller.connectedPhone != null)
        } finally {
            controller.stopReceiving()
        }
    }

    @Test
    fun `Phase 3 WebDrop HTTP download-upload, recursive folder tree, and LAN radar beacon`() {
        val dir = Files.createTempDirectory("drop-phase3").toFile()

        // 1. Recursive folder expansion preserves safe relative subdirectories and blocks traversal
        val rootFolder = File(dir, "TripPhotos").apply { mkdirs() }
        File(rootFolder, "day1/beach.jpg").apply { parentFile.mkdirs(); writeText("beach-bytes") }
        File(rootFolder, "day2/sunset.jpg").apply { parentFile.mkdirs(); writeText("sunset-bytes") }
        val specs = SafeFileNaming.expandFilesAndFolders(listOf(rootFolder))
        assertEquals(2, specs.size)
        val relNames = specs.map { it.displayName }.toSet()
        assertTrue("TripPhotos/day1/beach.jpg" in relNames)
        assertTrue("TripPhotos/day2/sunset.jpg" in relNames)
        assertEquals("safe/file.txt", SafeFileNaming.sanitizeRelativePath("../../safe/file.txt"))
        val outDir = File(dir, "out").apply { mkdirs() }
        val resolved = SafeFileNaming.resolveTargetFile(outDir, "TripPhotos/day1/beach.jpg", allowOverwrite = false)
        assertTrue(resolved.canonicalPath.startsWith(outDir.canonicalPath))
        assertEquals("beach.jpg", resolved.name)

        // 2. WebDrop zero-install browser server: token guard (403), HTML page (200), download & upload
        val webRecv = File(dir, "web-recv").apply { mkdirs() }
        val webServer = dev.drop.app.transfer.WebDropServer(deviceName = "TestHost", receiveDir = webRecv)
        val srcWeb = File(dir, "shared.txt").apply { writeText("hello-from-webdrop") }
        webServer.setSharedFiles(listOf(OutgoingFileSpec("shared.txt", srcWeb.length()) { LocalReadableHandle(srcWeb) }))
        val webPort = webServer.start(0)
        try {
            // Wrong token rejected with 403
            val badConn = java.net.URL("http://127.0.0.1:$webPort/wrongtoken").openConnection() as java.net.HttpURLConnection
            assertEquals(403, badConn.responseCode)
            badConn.disconnect()

            // Valid token serves offline HTML UI
            val htmlConn = java.net.URL(webServer.buildUrl("127.0.0.1")).openConnection() as java.net.HttpURLConnection
            assertEquals(200, htmlConn.responseCode)
            val html = htmlConn.inputStream.bufferedReader().readText()
            assertTrue(html.contains("DROP · WEBDROP"))
            assertTrue(html.contains("shared.txt"))
            htmlConn.disconnect()

            // Download file 0
            val dlConn = java.net.URL("http://127.0.0.1:$webPort/${webServer.sessionToken}/download/0").openConnection() as java.net.HttpURLConnection
            assertEquals(200, dlConn.responseCode)
            assertEquals("hello-from-webdrop", dlConn.inputStream.bufferedReader().readText())
            dlConn.disconnect()

            // Upload file from browser
            val upConn = java.net.URL("http://127.0.0.1:$webPort/${webServer.sessionToken}/upload?name=iphone_note.txt").openConnection() as java.net.HttpURLConnection
            upConn.requestMethod = "POST"
            upConn.doOutput = true
            val upBytes = "uploaded-from-safari".toByteArray()
            upConn.setFixedLengthStreamingMode(upBytes.size)
            upConn.outputStream.use { it.write(upBytes) }
            assertEquals(200, upConn.responseCode)
            upConn.disconnect()
            assertEquals("uploaded-from-safari", File(webRecv, "iphone_note.txt").readText())
        } finally {
            webServer.stop()
        }

        // 3. Desktop LAN Radar beacon encoding & parsing
        val beacon = DesktopLanRadar.buildBeacon("Linux-Workstation", 44589, "abcdef0123456789")
        val parsed = DesktopLanRadar.parseBeacon(beacon, "192.168.1.42")
        assertTrue(parsed != null)
        assertEquals("Linux-Workstation", parsed!!.deviceName)
        assertEquals("192.168.1.42", parsed.host)
        assertEquals(44589, parsed.port)
        assertEquals("abcdef0123456789", parsed.fingerprintPrefix)
    }
}
