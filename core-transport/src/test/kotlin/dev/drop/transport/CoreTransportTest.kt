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
            val serverFuture = executor.submit<Pair<TransportConnection, DropFrame>> {
                val conn = server.accept()
                val frame = FrameCodec.readFrame(DataInputStream(conn.inputStream))
                FrameCodec.writeFrame(
                    DataOutputStream(conn.outputStream),
                    DropFrame.Hello(deviceName = "Receiver-Test"),
                )
                conn to frame
            }

            clientTransport.connect("127.0.0.1", server.port).use { clientConn ->
                FrameCodec.writeFrame(
                    DataOutputStream(clientConn.outputStream),
                    DropFrame.Hello(deviceName = "Sender-Test"),
                )
                val reply = FrameCodec.readFrame(DataInputStream(clientConn.inputStream)) as DropFrame.Hello
                val (serverConn, received) = serverFuture.get(10, TimeUnit.SECONDS)

                serverConn.use {
                    assertEquals("TLSv1.3", clientConn.tlsProtocol)
                    assertEquals("TLSv1.3", serverConn.tlsProtocol)
                    assertEquals(clientConn.sasCode, serverConn.sasCode)
                    assertArrayEquals(serverTransport.localFingerprintSha256, clientConn.peerFingerprintSha256)
                    assertArrayEquals(clientTransport.localFingerprintSha256, serverConn.peerFingerprintSha256)
                    assertEquals("Sender-Test", (received as DropFrame.Hello).deviceName)
                    assertEquals("Receiver-Test", reply.deviceName)
                }
            }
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
}
