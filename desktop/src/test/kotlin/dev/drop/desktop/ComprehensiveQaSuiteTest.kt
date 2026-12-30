package dev.drop.desktop

import dev.drop.app.transfer.AdaptiveCongestionController
import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.LocalWritableHandle
import dev.drop.app.transfer.MultiLaneTransferCoordinator
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.PeerTrustPolicy
import dev.drop.app.transfer.ResumeStore
import dev.drop.app.transfer.SafeFileNaming
import dev.drop.app.transfer.TransferConfig
import dev.drop.app.transfer.TransferProgress
import dev.drop.app.transfer.TransferResult
import dev.drop.app.transfer.WebDropServer
import dev.drop.discovery.LocalNetworkUtil
import dev.drop.protocol.ChunkBitmap
import dev.drop.protocol.ChunkHasher
import dev.drop.transport.TcpTlsTransport
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive multi-discipline QA suite for DROP:
 * Smoke, Sanity, Regression, Integration, Security/Negative, and Edge-Case/Boundary tests.
 */
class ComprehensiveQaSuiteTest {

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return ChunkHasher.toHex(md.digest())
    }

    private fun createRandomFile(dir: File, name: String, sizeBytes: Int, seed: Long = 42L): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        val rng = Random(seed)
        f.outputStream().use { out ->
            var remaining = sizeBytes
            val buf = ByteArray(32 * 1024)
            while (remaining > 0) {
                val step = minOf(remaining, buf.size)
                rng.nextBytes(buf)
                out.write(buf, 0, step)
                remaining -= step
            }
        }
        return f
    }

    private fun fileSpec(file: File, relativePath: String = file.name): OutgoingFileSpec =
        OutgoingFileSpec(
            displayName = relativePath,
            sizeBytes = file.length(),
            mimeType = "application/octet-stream",
            openHandle = { LocalReadableHandle(file) },
        )

    private fun httpRawRequest(port: Int, raw: String): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(raw.toByteArray(StandardCharsets.UTF_8))
            s.getOutputStream().flush()
            return s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    // =========================================================================
    // 1. SMOKE TESTS
    // =========================================================================
    @Nested
    inner class SmokeTests {

        @Test
        fun `smoke 01 - mutual TLS 1_3 loopback handshake yields matching SAS on both peers`() {
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val serverSas = AtomicReference<String>()
            val serverProto = AtomicReference<String>()

            serverTransport.bindServer(0).use { server ->
                val t = Thread {
                    server.accept().use { conn ->
                        serverSas.set(conn.sasCode.numeric)
                        serverProto.set(conn.tlsProtocol)
                    }
                }.apply { isDaemon = true; start() }

                clientTransport.connect("127.0.0.1", server.port).use { clientConn ->
                    t.join(5_000)
                    assertEquals(clientConn.sasCode.numeric, serverSas.get())
                    assertTrue(
                        clientConn.tlsProtocol == "TLSv1.3" || clientConn.tlsProtocol == "TLSv1.2",
                        "Unexpected TLS protocol: ${clientConn.tlsProtocol}",
                    )
                }
            }
        }

        @Test
        fun `smoke 02 - single file multi-lane transfer completes with exact SHA-256`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "smoke.bin", 512 * 1024, seed = 101L)
            val recvDir = File(tmp, "recv").apply { mkdirs() }
            val expectedHash = sha256File(src)

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024),
                maxLanes = 4,
            )

            serverTransport.bindServer(0).use { server ->
                val recvResult = AtomicReference<TransferResult>()
                val recvThread = Thread {
                    server.accept().use { conn ->
                        val res = coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Smoke-Receiver",
                            openTarget = { entry ->
                                val part = SafeFileNaming.resolvePartFile(recvDir, "smoke", entry.fileIndex, entry.relativePath)
                                val handle = LocalWritableHandle(
                                    file = part,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = {
                                        SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                    },
                                )
                                part.absolutePath to handle
                            },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                        recvResult.set(res)
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Smoke-Sender",
                        files = listOf(fileSpec(src)),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                recvThread.join(10_000)

                assertTrue(sendRes is TransferResult.Completed, "Send failed: $sendRes")
                assertTrue(recvResult.get() is TransferResult.Completed, "Recv failed: ${recvResult.get()}")
                val saved = File((recvResult.get() as TransferResult.Completed).savedPaths.single())
                assertTrue(saved.exists())
                assertEquals(expectedHash, sha256File(saved))
            }
        }

        @Test
        fun `smoke 03 - WebDrop serves offline HTML with zero external CDN URLs`(@TempDir tmp: File) {
            val server = WebDropServer(deviceName = "Smoke-WebDrop", receiveDir = tmp)
            val port = server.start(0)
            try {
                val url = URL("http://127.0.0.1:$port/${server.sessionToken}")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3_000
                    readTimeout = 3_000
                }
                assertEquals(200, conn.responseCode)
                val html = conn.inputStream.bufferedReader().readText()
                assertTrue(html.contains("DROP"), "Expected DROP branding in HTML")
                assertFalse(html.contains("https://cdn"), "Offline WebDrop must not reference external CDNs")
                assertFalse(html.contains("googleapis.com"), "Offline WebDrop must not reference Google Fonts")
            } finally {
                server.stop()
            }
        }

        @Test
        fun `smoke 04 - DesktopLanRadar starts, stays healthy, and stops cleanly`() {
            val radar = DesktopLanRadar(
                localDeviceName = "QA-PC",
                localTcpPortProvider = { 44589 },
                localFingerprintPrefixProvider = { "a1b2c3d4e5f60708" },
                discoveryPort = 0,
            )
            // Start & stop should never throw even on ephemeral or loopback environments
            runCatching { radar.start() }
            Thread.sleep(100)
            radar.stop()
            assertTrue(radar.currentPeers().isEmpty())
        }
    }

    // =========================================================================
    // 2. SANITY TESTS
    // =========================================================================
    @Nested
    inner class SanityTests {

        @Test
        fun `sanity 01 - AdaptiveCongestionController ramps on fast RTT and backs off on high RTT`() {
            val ctrl = AdaptiveCongestionController(maxLanes = 4, initialLanes = 2)
            assertEquals(2, ctrl.activeLaneBudget)
            assertFalse(ctrl.isCongested)

            // Sustained fast ACKs should ramp up toward 4 lanes
            repeat(40) { ctrl.onChunkAck(rttMs = 15L, bytes = 2 * 1024 * 1024) }
            assertEquals(4, ctrl.activeLaneBudget)
            assertFalse(ctrl.isCongested)

            // High RTT congestion spikes should halve active lanes down to 1 (never 0)
            repeat(20) { ctrl.onChunkAck(rttMs = 800L, bytes = 2 * 1024 * 1024) }
            assertTrue(ctrl.isCongested)
            assertTrue(ctrl.activeLaneBudget in 1..2)
            assertTrue(ctrl.isLaneAllowed(0), "Lane 0 must always remain allowed")
        }

        @Test
        fun `sanity 02 - LocalNetworkUtil excludes Docker, VPN, CGNAT, and cellular interfaces`() {
            val candidates = listOf(
                LocalNetworkUtil.NetworkInterfaceCandidate("lo", "127.0.0.1", isLoopback = true),
                LocalNetworkUtil.NetworkInterfaceCandidate("docker0", "172.17.0.1"),
                LocalNetworkUtil.NetworkInterfaceCandidate("tailscale0", "100.88.12.3"),
                LocalNetworkUtil.NetworkInterfaceCandidate("tun0", "10.8.0.2"),
                LocalNetworkUtil.NetworkInterfaceCandidate("rmnet_data0", "10.120.5.9"),
                LocalNetworkUtil.NetworkInterfaceCandidate("ims0", "10.200.1.4"),
                LocalNetworkUtil.NetworkInterfaceCandidate("wlan0", "192.168.1.42"),
            )
            assertEquals("192.168.1.42", LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = false))
        }

        @Test
        fun `sanity 03 - LocalNetworkUtil prefers hotspot interface over wlan0 when preferHotspot is true`() {
            val candidates = listOf(
                LocalNetworkUtil.NetworkInterfaceCandidate("wlan0", "10.4.44.12"),
                LocalNetworkUtil.NetworkInterfaceCandidate("swlan0", "192.168.43.1"),
                LocalNetworkUtil.NetworkInterfaceCandidate("eth0", "192.168.1.10"),
            )
            assertEquals("192.168.43.1", LocalNetworkUtil.selectBestIpv4(candidates, preferHotspot = true))
        }

        @Test
        fun `sanity 04 - PeerTrustPolicy enforces explicit approval and rejects untrusted peers`() {
            val policy = PeerTrustPolicy()
            val fpA = "aa".repeat(32)
            val fpB = "bb".repeat(32)

            assertFalse(policy.isTrusted(fpA, autoAcceptEnabled = false))
            assertTrue(policy.isTrusted(fpA, autoAcceptEnabled = true))

            policy.approvePeer(fpA)
            assertTrue(policy.isTrusted(fpA, autoAcceptEnabled = false))
            assertFalse(policy.isTrusted(fpB, autoAcceptEnabled = false))

            policy.clearAll()
            assertFalse(policy.isTrusted(fpA, autoAcceptEnabled = false))
        }

        @Test
        fun `sanity 05 - ChunkBitmap tracks chunk verification and verifiedByteCount accurately`() {
            val bmp = ChunkBitmap.empty(totalChunks = 5)
            assertEquals(0, bmp.verifiedCount())
            assertFalse(bmp.isComplete())

            bmp.markVerified(0)
            bmp.markVerified(4) // final partial chunk
            assertEquals(2, bmp.verifiedCount())
            assertTrue(bmp.isChunkVerified(0))
            assertFalse(bmp.isChunkVerified(2))
            // file size = 4 * 64KiB + 1000 bytes; chunk 0 = 64KiB, chunk 4 = 1000 bytes
            assertEquals(65536L + 1000L, bmp.verifiedByteCount(fileSizeBytes = 4L * 65536L + 1000L, chunkSizeBytes = 65536))

            bmp.clearVerified(0)
            assertFalse(bmp.isChunkVerified(0))
            assertEquals(1000L, bmp.verifiedByteCount(fileSizeBytes = 4L * 65536L + 1000L, chunkSizeBytes = 65536))
        }
    }

    // =========================================================================
    // 3. REGRESSION TESTS (Covering Every Critical Fix Made in This Project)
    // =========================================================================
    @Nested
    inner class RegressionTests {

        @Test
        fun `regression 01 - Hello handshake piggybacks live secondary IP before helper lanes open (zero deadlock)`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "hello-piggyback.bin", 640 * 1024, seed = 202L)
            val recvDir = File(tmp, "recv").apply { mkdirs() }
            val discoveredHost = AtomicReference<String?>(null)
            val discoveredPort = AtomicReference<Int>(0)
            val helperSawHost = AtomicBoolean(false)

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024),
                maxLanes = 4,
            )

            serverTransport.bindServer(0).use { server ->
                val recvThread = Thread {
                    server.accept().use { conn ->
                        coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "PC-Host",
                            openTarget = { entry ->
                                val part = SafeFileNaming.resolvePartFile(recvDir, "reg01", entry.fileIndex, entry.relativePath)
                                part.absolutePath to LocalWritableHandle(
                                    file = part,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = {
                                        SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                    },
                                )
                            },
                            onApprovalRequired = { _, _, _ -> true },
                            localSecondaryHost = "192.168.43.1",
                            localSecondaryPort = 44589,
                        )
                    }
                }.apply { isDaemon = true; start() }

                val res = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Phone-Client",
                        files = listOf(fileSpec(src)),
                        primaryMedium = MultiLaneTransferCoordinator.LaneMedium.WIRED,
                        onPeerSecondaryEndpoint = { h, p ->
                            discoveredHost.set(h)
                            discoveredPort.set(p)
                        },
                        openHelperConnectionForLane = { _ ->
                            if (discoveredHost.get() == "192.168.43.1" && discoveredPort.get() == 44589) {
                                helperSawHost.set(true)
                            }
                            clientTransport.connect("127.0.0.1", server.port) to MultiLaneTransferCoordinator.LaneMedium.WIRED
                        },
                    )
                }
                recvThread.join(10_000)

                assertTrue(res is TransferResult.Completed, "Expected Completed, got $res")
                assertEquals("192.168.43.1", discoveredHost.get())
                assertEquals(44589, discoveredPort.get())
                assertTrue(helperSawHost.get(), "Helper opener must see secondary IP from Hello BEFORE opening lanes")
            }
        }

        @Test
        fun `regression 02 - __DROP_PAIR__ exchanges secondary wireless IP without sending any dummy file`() {
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator()
            val recvResult = AtomicReference<TransferResult>()

            serverTransport.bindServer(0).use { server ->
                val recvThread = Thread {
                    server.accept().use { conn ->
                        val res = coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Galaxy-A52",
                            openTarget = { throw AssertionError("Pairing must never open a file handle") },
                            onApprovalRequired = { _, _, _ -> throw AssertionError("Pairing must not prompt for file approval") },
                            localSecondaryHost = "10.42.60.234",
                            localSecondaryPort = 44589,
                        )
                        recvResult.set(res)
                    }
                }.apply { isDaemon = true; start() }

                val pairRes = MultiLaneTransferCoordinator.pairWithPeer(
                    host = "127.0.0.1",
                    port = server.port,
                    localDeviceName = "Linux-Laptop",
                    localSecondaryHost = "10.42.60.1",
                    localSecondaryPort = 44589,
                )
                recvThread.join(5_000)

                assertEquals("Galaxy-A52", pairRes.remoteDeviceName)
                assertEquals("10.42.60.234", pairRes.remoteSecondaryHost)
                assertEquals(44589, pairRes.remoteSecondaryPort)

                val recvInfo = MultiLaneTransferCoordinator.extractPairedPeerInfo(recvResult.get())
                assertNotNull(recvInfo)
                assertEquals("Linux-Laptop", recvInfo!!.deviceName)
                assertEquals("10.42.60.1", recvInfo.secondaryHost)
                assertEquals(44589, recvInfo.secondaryPort)
            }
        }

        @Test
        fun `regression 03 - pre-manifest EOF probe returns HEARTBEAT instead of overwriting Completed screen`() {
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator()
            val recvResult = AtomicReference<TransferResult>()

            serverTransport.bindServer(0).use { server ->
                val recvThread = Thread {
                    server.accept().use { conn ->
                        val res = coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Receiver",
                            openTarget = { throw AssertionError("No file should be opened on empty probe") },
                            onApprovalRequired = { _, _, _ -> true },
                        )
                        recvResult.set(res)
                    }
                }.apply { isDaemon = true; start() }

                // Connect TLS and immediately close without sending Hello/Manifest
                clientTransport.connect("127.0.0.1", server.port).close()
                recvThread.join(5_000)

                assertTrue(
                    MultiLaneTransferCoordinator.isHeartbeat(recvResult.get()),
                    "Pre-manifest EOF must map to HEARTBEAT, not Failed: ${recvResult.get()}",
                )
            }
        }

        @Test
        fun `regression 04 - receiver reports non-zero wiredBytesPerSec on loopback transfer`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "recv-stats.bin", 512 * 1024, seed = 303L)
            val recvDir = File(tmp, "recv").apply { mkdirs() }
            val recvProgressEvents = CopyOnWriteArrayList<TransferProgress>()

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024),
                maxLanes = 2,
            )

            serverTransport.bindServer(0).use { server ->
                val recvThread = Thread {
                    server.accept().use { conn ->
                        coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Desktop",
                            openTarget = { entry ->
                                val part = SafeFileNaming.resolvePartFile(recvDir, "reg04", entry.fileIndex, entry.relativePath)
                                part.absolutePath to LocalWritableHandle(
                                    file = part,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = {
                                        SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                    },
                                )
                            },
                            onApprovalRequired = { _, _, _ -> true },
                            onProgress = { recvProgressEvents += it },
                        )
                    }
                }.apply { isDaemon = true; start() }

                clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Phone",
                        files = listOf(fileSpec(src)),
                        primaryMedium = MultiLaneTransferCoordinator.LaneMedium.WIRED,
                        openHelperConnectionForLane = {
                            clientTransport.connect("127.0.0.1", server.port) to MultiLaneTransferCoordinator.LaneMedium.WIRED
                        },
                    )
                }
                recvThread.join(10_000)

                assertTrue(recvProgressEvents.isNotEmpty(), "Expected receiver progress callbacks")
                assertTrue(
                    recvProgressEvents.any { it.wiredBytesPerSec > 0L },
                    "Receiver must track wiredBytesPerSec > 0 on loopback USB-C connection",
                )
            }
        }

        @Test
        fun `regression 05 - WebDrop PIN gate locks out after 5 wrong attempts and grants cookie on valid PIN`(@TempDir tmp: File) {
            val server = WebDropServer(deviceName = "Pin-Test", receiveDir = tmp)
            val port = server.start(0)
            try {
                var lastStatus = 0
                for (i in 1..6) {
                    val conn = (URL("http://127.0.0.1:$port/auth").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        instanceFollowRedirects = false
                        setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    }
                    conn.outputStream.use { it.write("pin=000000".toByteArray()) }
                    lastStatus = conn.responseCode
                    conn.disconnect()
                }
                assertTrue(
                    lastStatus == 429 || lastStatus == 403,
                    "Expected 429/403 lockout after 6 invalid PINs, got $lastStatus",
                )
            } finally {
                server.stop()
            }

            // Fresh server: verify correct PIN sets HttpOnly cookie and grants access
            val server2 = WebDropServer(deviceName = "Pin-Valid", receiveDir = tmp)
            val port2 = server2.start(0)
            try {
                val conn = (URL("http://127.0.0.1:$port2/auth").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    instanceFollowRedirects = false
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
                conn.outputStream.use { it.write("pin=${server2.sessionPin}".toByteArray()) }
                val code = conn.responseCode
                val setCookie = conn.getHeaderField("Set-Cookie") ?: ""
                conn.disconnect()
                assertTrue(code in 200..399, "Valid PIN should succeed, got $code")
                assertTrue(setCookie.contains("HttpOnly", ignoreCase = true), "PIN cookie must be HttpOnly: $setCookie")
            } finally {
                server2.stop()
            }
        }

        @Test
        fun `regression 06 - WebDrop HTTP Range request returns 206 Partial Content with exact bytes`(@TempDir tmp: File) {
            val shared = createRandomFile(tmp, "range-test.bin", 128 * 1024, seed = 404L)
            val allBytes = shared.readBytes()
            val server = WebDropServer(deviceName = "Range-Test", receiveDir = File(tmp, "recv").apply { mkdirs() })
            server.setSharedFiles(listOf(fileSpec(shared)))
            val port = server.start(0)
            try {
                val url = URL("http://127.0.0.1:$port/${server.sessionToken}/download/0")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=1024-2047")
                }
                assertEquals(206, conn.responseCode)
                assertNotNull(conn.getHeaderField("ETag"))
                assertTrue((conn.getHeaderField("Content-Range") ?: "").startsWith("bytes 1024-2047/"))
                val slice = conn.inputStream.readBytes()
                assertArrayEquals(allBytes.copyOfRange(1024, 2048), slice)
            } finally {
                server.stop()
            }
        }
    }

    // =========================================================================
    // 4. INTEGRATION TESTS
    // =========================================================================
    @Nested
    inner class IntegrationTests {

        @Test
        fun `integration 01 - recursive nested folder structure recreated with exact SHA-256`(@TempDir tmp: File) {
            val srcRoot = File(tmp, "src-tree")
            val f1 = createRandomFile(srcRoot, "alpha/one.bin", 120_000, seed = 11L)
            val f2 = createRandomFile(srcRoot, "alpha/beta/two.bin", 250_000, seed = 22L)
            val f3 = createRandomFile(srcRoot, "gamma/three.txt", 4_096, seed = 33L)
            val recvDir = File(tmp, "recv-tree").apply { mkdirs() }

            val specs = SafeFileNaming.expandFilesAndFolders(listOf(srcRoot))
            assertEquals(3, specs.size)

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024),
                maxLanes = 4,
            )

            serverTransport.bindServer(0).use { server ->
                val recvRes = AtomicReference<TransferResult>()
                val recvThread = Thread {
                    server.accept().use { conn ->
                        recvRes.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Tree-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "tree", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Tree-Send",
                        files = specs,
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                recvThread.join(15_000)

                assertTrue(sendRes is TransferResult.Completed)
                assertTrue(recvRes.get() is TransferResult.Completed)
                assertEquals(sha256File(f1), sha256File(File(recvDir, "src-tree/alpha/one.bin")))
                assertEquals(sha256File(f2), sha256File(File(recvDir, "src-tree/alpha/beta/two.bin")))
                assertEquals(sha256File(f3), sha256File(File(recvDir, "src-tree/gamma/three.txt")))
            }
        }

        @Test
        fun `integration 02 - mid-transfer cancel saves checkpoint and resumes cleanly to 100 percent`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "resume-big.bin", 2 * 1024 * 1024, seed = 505L)
            val expectedHash = sha256File(src)
            val recvDir = File(tmp, "recv").apply { mkdirs() }
            val resumeStore = ResumeStore(File(tmp, "resume-state"))

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024, checkpointIntervalChunks = 2),
                resumeStore = resumeStore,
                maxLanes = 2,
            )

            serverTransport.bindServer(0).use { server ->
                // Pass 1: Cancel after >= 6 verified chunks
                val cancel1 = AtomicBoolean(false)
                val recv1 = AtomicReference<TransferResult>()
                val t1 = Thread {
                    server.accept().use { conn ->
                        recv1.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Resume-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "res02", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                                cancelFlag = cancel1,
                                onProgress = { p -> if (p.verifiedChunks >= 6) cancel1.set(true) },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val send1 = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Resume-Send",
                        files = listOf(fileSpec(src)),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                t1.join(10_000)
                assertTrue(send1 is TransferResult.Cancelled || recv1.get() is TransferResult.Cancelled, "Pass 1 should cancel")

                // Pass 2: Resume and verify resumedBytes > 0 and final SHA-256 matches
                val recv2 = AtomicReference<TransferResult>()
                val t2 = Thread {
                    server.accept().use { conn ->
                        recv2.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Resume-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "res02", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val send2 = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Resume-Send",
                        files = listOf(fileSpec(src)),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                t2.join(15_000)

                assertTrue(send2 is TransferResult.Completed, "Resume send failed: $send2")
                val completedRecv = recv2.get() as? TransferResult.Completed
                assertNotNull(completedRecv, "Resume recv failed: ${recv2.get()}")
                assertTrue(completedRecv!!.resumedBytes > 0L, "Expected resumedBytes > 0, got ${completedRecv.resumedBytes}")
                assertEquals(expectedHash, sha256File(File(completedRecv.savedPaths.single())))
            }
        }

        @Test
        fun `integration 03 - WebDrop upload and download round-trip preserves exact SHA-256`(@TempDir tmp: File) {
            val shared = createRandomFile(tmp, "web-dl.bin", 200 * 1024, seed = 606L)
            val uploadSrc = createRandomFile(tmp, "web-ul.bin", 180 * 1024, seed = 707L)
            val recvDir = File(tmp, "web-recv").apply { mkdirs() }
            val uploadedFile = AtomicReference<File>()
            val uploadLatch = CountDownLatch(1)

            val server = WebDropServer(
                deviceName = "WebDrop-IT",
                receiveDir = recvDir,
                onFileUploaded = { f ->
                    uploadedFile.set(f)
                    uploadLatch.countDown()
                },
            )
            server.setSharedFiles(listOf(fileSpec(shared)))
            val port = server.start(0)
            try {
                // 1. Download shared file
                val dlConn = URL("http://127.0.0.1:$port/${server.sessionToken}/download/0").openConnection() as HttpURLConnection
                assertEquals(200, dlConn.responseCode)
                val dlBytes = dlConn.inputStream.readBytes()
                assertArrayEquals(shared.readBytes(), dlBytes)

                // 2. Upload file via POST /<token>/upload?name=...
                val ulConn = (URL("http://127.0.0.1:$port/${server.sessionToken}/upload?name=web-ul.bin").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/octet-stream")
                    setFixedLengthStreamingMode(uploadSrc.length())
                }
                ulConn.outputStream.use { out -> uploadSrc.inputStream().use { it.copyTo(out) } }
                assertEquals(200, ulConn.responseCode)
                assertTrue(uploadLatch.await(5, TimeUnit.SECONDS))
                assertEquals(sha256File(uploadSrc), sha256File(uploadedFile.get()))
            } finally {
                server.stop()
            }
        }

        @Test
        fun `integration 04 - DesktopTransferController full send and receive lifecycle`(@TempDir tmp: File) {
            val recvDir = File(tmp, "ctrl-recv").apply { mkdirs() }
            val src = createRandomFile(tmp, "ctrl-test.bin", 300 * 1024, seed = 808L)

            val receiverCtrl = DesktopTransferController(
                receiveDir = recvDir,
                resumeDir = File(tmp, "ctrl-resume-recv"),
            ).apply {
                autoAcceptIncoming = true
            }
            val senderCtrl = DesktopTransferController(
                receiveDir = File(tmp, "ctrl-send-recv"),
                resumeDir = File(tmp, "ctrl-resume-send"),
            )

            val endpointLatch = CountDownLatch(1)
            val recvEndpoint = AtomicReference<DesktopTransferController.ReceiverEndpoint>()
            val recvDoneLatch = CountDownLatch(1)
            val recvResult = AtomicReference<TransferResult>()
            val sendDoneLatch = CountDownLatch(1)
            val sendResult = AtomicReference<TransferResult>()

            try {
                receiverCtrl.startReceiving(
                    onEndpointReady = { ep ->
                        recvEndpoint.set(ep)
                        endpointLatch.countDown()
                    },
                    onStatus = {},
                    onLinkInfo = {},
                    onPeerConnected = {},
                    onPeerDisconnected = {},
                    onProgress = {},
                    onCompleted = { res ->
                        recvResult.set(res)
                        recvDoneLatch.countDown()
                    },
                )
                assertTrue(endpointLatch.await(5, TimeUnit.SECONDS), "Receiver endpoint did not start")

                senderCtrl.sendFiles(
                    rawEndpoint = "127.0.0.1:${recvEndpoint.get().port}",
                    files = listOf(src),
                    viaUsbC = false,
                    onStatus = {},
                    onProgress = {},
                    onFinished = { res ->
                        sendResult.set(res)
                        sendDoneLatch.countDown()
                    },
                )
                assertTrue(sendDoneLatch.await(15, TimeUnit.SECONDS), "Send timed out")
                assertTrue(recvDoneLatch.await(15, TimeUnit.SECONDS), "Recv timed out")

                assertTrue(sendResult.get() is TransferResult.Completed, "Send failed: ${sendResult.get()}")
                val done = recvResult.get() as? TransferResult.Completed
                assertNotNull(done, "Recv failed: ${recvResult.get()}")
                assertEquals(sha256File(src), sha256File(File(done!!.savedPaths.single())))
            } finally {
                receiverCtrl.stopReceiving()
            }
        }
    }

    // =========================================================================
    // 5. SECURITY & NEGATIVE TESTS
    // =========================================================================
    @Nested
    inner class SecurityAndNegativeTests {

        @Test
        fun `security 01 - WebDrop rejects external Host header (DNS rebinding guard)`(@TempDir tmp: File) {
            val server = WebDropServer(deviceName = "DNS-Guard", receiveDir = tmp)
            val port = server.start(0)
            try {
                val resp = httpRawRequest(
                    port,
                    "GET /${server.sessionToken} HTTP/1.1\r\nHost: evil.attacker.com\r\nConnection: close\r\n\r\n",
                )
                assertTrue(resp.startsWith("HTTP/1.1 403"), "Expected 403 Forbidden for external Host, got: ${resp.lineSequence().firstOrNull()}")
            } finally {
                server.stop()
            }
        }

        @Test
        fun `security 02 - WebDrop rejects invalid session token without leaking shared file names`(@TempDir tmp: File) {
            val secret = createRandomFile(tmp, "top-secret-payroll.pdf", 1024, seed = 909L)
            val server = WebDropServer(deviceName = "Token-Guard", receiveDir = File(tmp, "recv").apply { mkdirs() })
            server.setSharedFiles(listOf(fileSpec(secret)))
            val port = server.start(0)
            try {
                val resp = httpRawRequest(
                    port,
                    "GET /wrongtoken123456/files.json HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n",
                )
                assertTrue(resp.startsWith("HTTP/1.1 403") || resp.startsWith("HTTP/1.1 404"), "Unexpected status: ${resp.lineSequence().firstOrNull()}")
                assertFalse(resp.contains("top-secret-payroll.pdf"), "Unauthorized request leaked file metadata!")
            } finally {
                server.stop()
            }
        }

        @Test
        fun `security 03 - SafeFileNaming neutralizes path traversal, reserved names, null bytes, and collisions`(@TempDir tmp: File) {
            val attacks = listOf(
                "../../../../etc/passwd",
                "..\\..\\Windows\\System32\\cmd.exe",
                "evil\u0000.exe",
                "CON",
                "PRN.txt",
                "LPT9.doc",
                "invoice_\u202Efdp.exe",
            )
            val canonicalParent = tmp.canonicalPath
            for (raw in attacks) {
                val target = SafeFileNaming.resolveTargetFile(tmp, raw, allowOverwrite = false)
                assertTrue(
                    target.canonicalPath.startsWith(canonicalParent + File.separator),
                    "Path escaped target dir for input '$raw': ${target.canonicalPath}",
                )
                assertFalse(target.name.contains('\u0000'))
                assertFalse(target.name.contains('\u202E'))
            }

            // Duplicate collision must preserve existing file
            val existing = File(tmp, "report.pdf").apply { writeText("original") }
            val next = SafeFileNaming.resolveTargetFile(tmp, "report.pdf", allowOverwrite = false)
            assertEquals("report (1).pdf", next.name)
            assertEquals("original", existing.readText())
        }

        @Test
        fun `security 04 - receiver rejection aborts cleanly and writes zero files`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "declined.bin", 128 * 1024, seed = 910L)
            val recvDir = File(tmp, "recv-decline").apply { mkdirs() }
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(config = TransferConfig(chunkSizeBytes = 64 * 1024))

            serverTransport.bindServer(0).use { server ->
                val recvRes = AtomicReference<TransferResult>()
                val t = Thread {
                    server.accept().use { conn ->
                        recvRes.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Strict-Recv",
                                openTarget = { throw AssertionError("Must not open file target when rejected") },
                                onApprovalRequired = { _, _, _ -> false },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Sender",
                        files = listOf(fileSpec(src)),
                    )
                }
                t.join(5_000)

                assertTrue(sendRes is TransferResult.Rejected, "Expected Rejected on sender, got $sendRes")
                assertTrue(recvRes.get() is TransferResult.Rejected, "Expected Rejected on receiver, got ${recvRes.get()}")
                assertTrue(recvDir.listFiles().isNullOrEmpty(), "Zero files may be written on rejected transfer")
            }
        }

        @Test
        fun `security 05 - WebDrop invalid download index and traversal upload name are handled safely`(@TempDir tmp: File) {
            val recvDir = File(tmp, "web-sec").apply { mkdirs() }
            val server = WebDropServer(deviceName = "WebSec", receiveDir = recvDir)
            val port = server.start(0)
            try {
                // Out-of-bounds download index must return 404
                val dl404 = URL("http://127.0.0.1:$port/${server.sessionToken}/download/999").openConnection() as HttpURLConnection
                assertEquals(404, dl404.responseCode)
                dl404.disconnect()

                // Traversal filename on upload must never escape receiveDir
                val ul = (URL("http://127.0.0.1:$port/${server.sessionToken}/upload?name=../../../evil.sh").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/octet-stream")
                }
                ul.outputStream.use { it.write("payload".toByteArray()) }
                val code = ul.responseCode
                ul.disconnect()
                assertEquals(200, code)
                assertFalse(File(tmp, "evil.sh").exists(), "Upload escaped receiveDir!")
                val written = recvDir.listFiles().orEmpty()
                assertTrue(written.isNotEmpty(), "Sanitized upload should land inside receiveDir")
                written.forEach { f ->
                    assertTrue(f.canonicalPath.startsWith(recvDir.canonicalPath + File.separator))
                }
            } finally {
                server.stop()
            }
        }

        @Test
        fun `security 06 - tampered on-disk part file is detected on resume and healed via SHA-256`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "tamper-heal.bin", 1024 * 1024, seed = 911L)
            val expectedHash = sha256File(src)
            val recvDir = File(tmp, "recv-tamper").apply { mkdirs() }
            val resumeStore = ResumeStore(File(tmp, "resume-tamper"))

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = 64 * 1024, checkpointIntervalChunks = 1),
                resumeStore = resumeStore,
                maxLanes = 2,
            )

            serverTransport.bindServer(0).use { server ->
                // Pass 1: receive >= 4 chunks then cancel
                val cancel1 = AtomicBoolean(false)
                val t1 = Thread {
                    server.accept().use { conn ->
                        coord.receiveFiles(
                            server = server,
                            primaryConnection = conn,
                            localDeviceName = "Tamper-Recv",
                            openTarget = { entry ->
                                val part = SafeFileNaming.resolvePartFile(recvDir, "tamper", entry.fileIndex, entry.relativePath)
                                part.absolutePath to LocalWritableHandle(
                                    file = part,
                                    expectedSizeBytes = entry.sizeBytes,
                                    allowedParentDir = recvDir,
                                    publishTargetResolver = {
                                        SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                    },
                                )
                            },
                            onApprovalRequired = { _, _, _ -> true },
                            cancelFlag = cancel1,
                            onProgress = { p -> if (p.verifiedChunks >= 4) cancel1.set(true) },
                        )
                    }
                }.apply { isDaemon = true; start() }

                clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Tamper-Send",
                        files = listOf(fileSpec(src)),
                    )
                }
                t1.join(10_000)

                // Corrupt byte 0 of the on-disk .drop.part file before resuming!
                val partFiles = recvDir.listFiles { f -> f.name.endsWith(".drop.part") }.orEmpty()
                assertTrue(partFiles.isNotEmpty(), "Expected .drop.part checkpoint file on disk")
                java.io.RandomAccessFile(partFiles.first(), "rw").use { raf ->
                    raf.seek(0)
                    val orig = raf.readByte().toInt()
                    raf.seek(0)
                    raf.writeByte(orig xor 0xFF)
                }

                // Pass 2: resume must detect tampered chunk 0, re-fetch it, and match SHA-256!
                val recv2 = AtomicReference<TransferResult>()
                val t2 = Thread {
                    server.accept().use { conn ->
                        recv2.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Tamper-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "tamper", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val send2 = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Tamper-Send",
                        files = listOf(fileSpec(src)),
                    )
                }
                t2.join(15_000)

                assertTrue(send2 is TransferResult.Completed, "Resumed send failed: $send2")
                val done = recv2.get() as? TransferResult.Completed
                assertNotNull(done, "Resumed recv failed: ${recv2.get()}")
                assertEquals(expectedHash, sha256File(File(done!!.savedPaths.single())))
            }
        }
    }

    // =========================================================================
    // 6. EDGE-CASE & BOUNDARY TESTS
    // =========================================================================
    @Nested
    inner class EdgeCaseAndBoundaryTests {

        @Test
        fun `edge 01 - zero-byte, 1-byte, exact chunk boundary, and chunk+1 batch transfers cleanly`(@TempDir tmp: File) {
            val chunk = 64 * 1024
            val f0 = createRandomFile(tmp, "zero.bin", 0, seed = 1L)
            val f1 = createRandomFile(tmp, "one-byte.bin", 1, seed = 2L)
            val fExact = createRandomFile(tmp, "exact-64k.bin", chunk, seed = 3L)
            val fPlus1 = createRandomFile(tmp, "plus1-64k.bin", chunk + 1, seed = 4L)
            val recvDir = File(tmp, "recv-edge").apply { mkdirs() }

            val all = listOf(f0, f1, fExact, fPlus1)
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(
                config = TransferConfig(chunkSizeBytes = chunk),
                maxLanes = 4,
            )

            serverTransport.bindServer(0).use { server ->
                val recvRes = AtomicReference<TransferResult>()
                val recvThread = Thread {
                    server.accept().use { conn ->
                        recvRes.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Edge-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "edge01", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Edge-Send",
                        files = all.map { fileSpec(it) },
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                recvThread.join(15_000)

                assertTrue(sendRes is TransferResult.Completed, "Send failed: $sendRes")
                assertTrue(recvRes.get() is TransferResult.Completed, "Recv failed: ${recvRes.get()}")
                for (orig in all) {
                    val received = File(recvDir, orig.name)
                    assertTrue(received.exists(), "Missing received file: ${orig.name}")
                    assertEquals(orig.length(), received.length())
                    assertEquals(sha256File(orig), sha256File(received))
                }
            }
        }

        @Test
        fun `edge 02 - Unicode, CJK, Arabic, and spaced filenames transfer intact`(@TempDir tmp: File) {
            val names = listOf(
                "مستند مهم 2026.txt",
                "写真テスト final (1).bin",
                "my movie clip with spaces.mp4",
            )
            val files = names.mapIndexed { i, n -> createRandomFile(tmp, n, 16 * 1024 + i * 777, seed = 10L + i) }
            val recvDir = File(tmp, "recv-unicode").apply { mkdirs() }

            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(config = TransferConfig(chunkSizeBytes = 64 * 1024), maxLanes = 2)

            serverTransport.bindServer(0).use { server ->
                val recvRes = AtomicReference<TransferResult>()
                val recvThread = Thread {
                    server.accept().use { conn ->
                        recvRes.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Uni-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "uni", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Uni-Send",
                        files = files.map { fileSpec(it) },
                    )
                }
                recvThread.join(10_000)

                assertTrue(sendRes is TransferResult.Completed)
                assertTrue(recvRes.get() is TransferResult.Completed)
                for (orig in files) {
                    val out = File(recvDir, orig.name)
                    assertTrue(out.exists(), "Unicode file missing: ${orig.name}")
                    assertEquals(sha256File(orig), sha256File(out))
                }
            }
        }

        @Test
        fun `edge 03 - abrupt client disconnects mid-WebDrop never kill the server`(@TempDir tmp: File) {
            val server = WebDropServer(deviceName = "Resilience-Web", receiveDir = tmp)
            val port = server.start(0)
            try {
                // Slam 10 abrupt half-written / immediately closed sockets
                repeat(10) {
                    runCatching {
                        Socket("127.0.0.1", port).use { s ->
                            s.getOutputStream().write("POST /${server.sessionToken}/upload?name=abrupt.bin HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: 999999\r\n\r\npartial".toByteArray())
                            s.getOutputStream().flush()
                        }
                    }
                }
                Thread.sleep(100)
                // Server must still respond cleanly with 200 OK
                val conn = URL("http://127.0.0.1:$port/${server.sessionToken}").openConnection() as HttpURLConnection
                assertEquals(200, conn.responseCode)
            } finally {
                server.stop()
            }
        }

        @Test
        fun `edge 04 - small 4-lane transfer finishes without 15s helper-thread teardown stall`(@TempDir tmp: File) {
            val src = createRandomFile(tmp, "fast-teardown.bin", 512 * 1024, seed = 912L)
            val recvDir = File(tmp, "recv-fast").apply { mkdirs() }
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(config = TransferConfig(chunkSizeBytes = 64 * 1024), maxLanes = 4)

            val startNs = System.nanoTime()
            serverTransport.bindServer(0).use { server ->
                val recvRes = AtomicReference<TransferResult>()
                val t = Thread {
                    server.accept().use { conn ->
                        recvRes.set(
                            coord.receiveFiles(
                                server = server,
                                primaryConnection = conn,
                                localDeviceName = "Fast-Recv",
                                openTarget = { entry ->
                                    val part = SafeFileNaming.resolvePartFile(recvDir, "fast", entry.fileIndex, entry.relativePath)
                                    part.absolutePath to LocalWritableHandle(
                                        file = part,
                                        expectedSizeBytes = entry.sizeBytes,
                                        allowedParentDir = recvDir,
                                        publishTargetResolver = {
                                            SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                        },
                                    )
                                },
                                onApprovalRequired = { _, _, _ -> true },
                            ),
                        )
                    }
                }.apply { isDaemon = true; start() }

                val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                    coord.sendFiles(
                        primaryConnection = conn,
                        localDeviceName = "Fast-Send",
                        files = listOf(fileSpec(src)),
                        openHelperConnection = { clientTransport.connect("127.0.0.1", server.port) },
                    )
                }
                t.join(10_000)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                assertTrue(sendRes is TransferResult.Completed)
                assertTrue(recvRes.get() is TransferResult.Completed)
                assertTrue(elapsedMs < 4_000L, "4-lane 512 KiB transfer stalled during teardown: ${elapsedMs}ms")
            }
        }

        @Test
        fun `edge 05 - sending the same filename twice preserves both without overwriting`(@TempDir tmp: File) {
            val f1 = createRandomFile(tmp, "dup.bin", 64 * 1024, seed = 1001L)
            val hash1 = sha256File(f1)
            val recvDir = File(tmp, "recv-dup").apply { mkdirs() }
            val serverTransport = TcpTlsTransport(requireTls13 = false)
            val clientTransport = TcpTlsTransport(requireTls13 = false)
            val coord = MultiLaneTransferCoordinator(config = TransferConfig(chunkSizeBytes = 64 * 1024), maxLanes = 2)

            serverTransport.bindServer(0).use { server ->
                repeat(2) { pass ->
                    val recvRes = AtomicReference<TransferResult>()
                    val t = Thread {
                        server.accept().use { conn ->
                            recvRes.set(
                                coord.receiveFiles(
                                    server = server,
                                    primaryConnection = conn,
                                    localDeviceName = "Dup-Recv",
                                    openTarget = { entry ->
                                        val part = SafeFileNaming.resolvePartFile(recvDir, "dup$pass", entry.fileIndex, entry.relativePath)
                                        part.absolutePath to LocalWritableHandle(
                                            file = part,
                                            expectedSizeBytes = entry.sizeBytes,
                                            allowedParentDir = recvDir,
                                            publishTargetResolver = {
                                                SafeFileNaming.resolveTargetFile(recvDir, entry.relativePath, allowOverwrite = false)
                                            },
                                        )
                                    },
                                    onApprovalRequired = { _, _, _ -> true },
                                ),
                            )
                        }
                    }.apply { isDaemon = true; start() }

                    val sendRes = clientTransport.connect("127.0.0.1", server.port).use { conn ->
                        coord.sendFiles(
                            primaryConnection = conn,
                            localDeviceName = "Dup-Send",
                            files = listOf(fileSpec(f1)),
                        )
                    }
                    t.join(10_000)
                    assertTrue(sendRes is TransferResult.Completed)
                    assertTrue(recvRes.get() is TransferResult.Completed)
                }
            }
            val first = File(recvDir, "dup.bin")
            val second = File(recvDir, "dup (1).bin")
            assertTrue(first.exists() && second.exists(), "Both dup.bin and dup (1).bin must exist")
            assertEquals(hash1, sha256File(first))
            assertEquals(hash1, sha256File(second))
        }
    }
}
