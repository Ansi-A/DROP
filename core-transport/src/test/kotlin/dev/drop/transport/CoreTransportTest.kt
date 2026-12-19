package dev.drop.transport

import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.DropFrame
import dev.drop.protocol.FrameCodec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CoreTransportTest {

    @Test
    fun `establishes mutual-auth TLS 1_3 loopback connection with matching SAS and streams frames`() {
        val serverTransport = TcpTlsTransport(requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)

        val executor = Executors.newSingleThreadExecutor()
        serverTransport.bindServer(port = 0, bindAddress = InetAddress.getLoopbackAddress()).use { server ->
            val serverFuture = executor.submit<Triple<String, SasCode, Pair<ByteArray, DropFrame>>> {
                server.accept().use { conn ->
                    val frame = FrameCodec.readFrame(DataInputStream(conn.inputStream))
                    FrameCodec.writeFrame(
                        DataOutputStream(conn.outputStream),
                        DropFrame.Hello(deviceName = "Receiver-Test"),
                    )
                    Triple(conn.tlsProtocol, conn.sasCode, conn.peerFingerprintSha256 to frame)
                }
            }

            val clientTls: String
            val clientSas: SasCode
            val clientSeenServerFp: ByteArray
            val reply: DropFrame.Hello
            clientTransport.connect("127.0.0.1", server.port, readTimeoutMs = 5_000).use { clientConn ->
                FrameCodec.writeFrame(
                    DataOutputStream(clientConn.outputStream),
                    DropFrame.Hello(deviceName = "Sender-Test"),
                )
                reply = FrameCodec.readFrame(DataInputStream(clientConn.inputStream)) as DropFrame.Hello
                clientTls = clientConn.tlsProtocol
                clientSas = clientConn.sasCode
                clientSeenServerFp = clientConn.peerFingerprintSha256
            }
            val (serverTls, serverSas, fpAndFrame) = serverFuture.get(10, TimeUnit.SECONDS)
            val (serverSeenClientFp, received) = fpAndFrame

            assertEquals("TLSv1.3", clientTls)
            assertEquals("TLSv1.3", serverTls)
            assertEquals(clientSas, serverSas)
            assertArrayEquals(serverTransport.localFingerprintSha256, clientSeenServerFp)
            assertArrayEquals(clientTransport.localFingerprintSha256, serverSeenClientFp)
            assertEquals("Sender-Test", (received as DropFrame.Hello).deviceName)
            assertEquals("Receiver-Test", reply.deviceName)
        }
        executor.shutdownNow()
    }

    @Test
    fun `SAS derivation is symmetric and detects MITM certificate substitution`() {
        val a = EphemeralTlsIdentity.generate("PeerA").fingerprintSha256
        val b = EphemeralTlsIdentity.generate("PeerB").fingerprintSha256
        val mitm = EphemeralTlsIdentity.generate("MITM").fingerprintSha256

        val sasAB = SasPairing.derive(a, b)
        val sasBA = SasPairing.derive(b, a)
        val sasMitm = SasPairing.derive(a, mitm)

        assertEquals(sasAB, sasBA)
        assertTrue(sasAB.numeric.matches(Regex("\\d{3}-\\d{3}")))
        assertEquals(4, sasAB.words.size)
        assertNotEquals(sasAB, sasMitm)

        val prefix = ChunkHasher.toHex(b).substring(0, 16)
        assertTrue(SasPairing.matchesFingerprintPrefix(prefix, b))
        assertFalse(SasPairing.matchesFingerprintPrefix(prefix, mitm))
    }

    @Test
    fun `rejects expired ephemeral X509 certificates during TLS 1_3 handshake`() {
        val now = System.currentTimeMillis()
        val expiredServerId = EphemeralTlsIdentity.generate(
            commonName = "Expired-Peer",
            notBeforeMs = now - 48 * 60 * 60_000L,
            notAfterMs = now - 24 * 60 * 60_000L,
        )
        val serverTransport = TcpTlsTransport(identity = expiredServerId, requireTls13 = true)
        val clientTransport = TcpTlsTransport(requireTls13 = true)

        val executor = Executors.newSingleThreadExecutor()
        try {
            serverTransport.bindServer(port = 0, bindAddress = InetAddress.getLoopbackAddress()).use { server ->
                val serverFuture = executor.submit {
                    runCatching { server.accept().close() }
                }
                var threw = false
                try {
                    clientTransport.connect("127.0.0.1", server.port, connectTimeoutMs = 3_000, readTimeoutMs = 3_000).close()
                } catch (_: Throwable) {
                    threw = true
                }
                assertTrue(threw, "Expired server certificate must be rejected by X509TrustManager")
                serverFuture.get(5, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
