package dev.drop.transport

import dev.drop.protocol.ChunkHasher
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * TCP + TLS 1.3 mutual-authentication socket transport.
 *
 * Security model:
 * - Ephemeral EC P-256 X.509v3 certs generated per session (forward-secret TLS 1.3 ECDHE).
 * - Mutual client+server certificates exchanged during handshake (`needClientAuth = true`).
 * - Offline peers have no central CA; authenticity is established via the symmetrical SAS code
 *   bound to both certs' SHA-256 fingerprints and/or QR out-of-band fingerprint pinning.
 */
class TcpTlsTransport(
    private val identity: EphemeralTlsIdentity = EphemeralTlsIdentity.generate(),
    private val requireTls13: Boolean = true,
    private val socketBufferBytes: Int = 4 * 1024 * 1024,
) : Transport {

    override val localFingerprintSha256: ByteArray
        get() = identity.fingerprintSha256.copyOf()

    private val sslContext: SSLContext = buildSslContext()

    override fun bindServer(port: Int, bindAddress: InetAddress?): TransportServer {
        val factory = sslContext.serverSocketFactory
        val serverSocket = factory.createServerSocket() as SSLServerSocket
        serverSocket.reuseAddress = true
        serverSocket.receiveBufferSize = socketBufferBytes
        serverSocket.bind(InetSocketAddress(bindAddress, port))
        configureProtocols(serverSocket.supportedProtocols) { serverSocket.enabledProtocols = it }
        serverSocket.needClientAuth = true
        return TcpTlsServer(serverSocket)
    }

    override fun connect(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        baseSocketFactory: SocketFactory?,
    ): TransportConnection {
        val factory = sslContext.socketFactory
        val rawSocket = baseSocketFactory?.createSocket()?.also { s ->
            s.tcpNoDelay = true
            s.receiveBufferSize = socketBufferBytes
            s.sendBufferSize = socketBufferBytes
            s.soTimeout = readTimeoutMs
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        }
        val socket = if (rawSocket != null) {
            factory.createSocket(rawSocket, host, port, true) as SSLSocket
        } else {
            (factory.createSocket() as SSLSocket).also { s ->
                s.tcpNoDelay = true
                s.receiveBufferSize = socketBufferBytes
                s.sendBufferSize = socketBufferBytes
                s.soTimeout = readTimeoutMs
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            }
        }
        try {
            configureProtocols(socket.supportedProtocols) { socket.enabledProtocols = it }
            socket.startHandshake()
            return buildConnection(socket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    private fun buildSslContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(identity.keyStore, identity.keyStorePassword)

        // Offline P2P trust manager: allows ephemeral self-signed peer cert through the handshake
        // so both endpoints can derive and verify the SAS / QR fingerprint before accepting data.
        val trustManagers = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    require(!chain.isNullOrEmpty()) { "Peer presented empty client certificate chain" }
                    // AUD-MED-01: Reject expired or not-yet-valid ephemeral certificates
                    chain[0].checkValidity()
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    require(!chain.isNullOrEmpty()) { "Peer presented empty server certificate chain" }
                    // AUD-MED-01: Reject expired or not-yet-valid ephemeral certificates
                    chain[0].checkValidity()
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )

        val ctx = try {
            SSLContext.getInstance("TLSv1.3")
        } catch (e: Exception) {
            if (requireTls13) throw IllegalStateException("TLSv1.3 SSLContext unavailable", e)
            SSLContext.getInstance("TLS")
        }
        ctx.init(kmf.keyManagers, trustManagers, SecureRandom())
        return ctx
    }

    private fun configureProtocols(supported: Array<String>, apply: (Array<String>) -> Unit) {
        if (requireTls13) {
            if ("TLSv1.3" in supported) {
                apply(arrayOf("TLSv1.3"))
            } else {
                throw IllegalStateException("TLSv1.3 not supported by provider (supported=${supported.joinToString()})")
            }
        } else {
            val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
            if (preferred.isNotEmpty()) {
                apply(preferred.toTypedArray())
            }
        }
    }

    private fun buildConnection(socket: SSLSocket): TcpTlsConnection {
        val session = socket.session
        val peerCert = session.peerCertificates.firstOrNull() as? X509Certificate
            ?: throw IllegalStateException("TLS handshake succeeded without peer X.509 certificate")
        val peerFp = ChunkHasher.sha256(peerCert.encoded)
        val localFp = localFingerprintSha256
        val sas = SasPairing.derive(localFp, peerFp)
        return TcpTlsConnection(
            socket = socket,
            localFingerprintSha256 = localFp,
            peerFingerprintSha256 = peerFp,
            tlsProtocol = session.protocol,
            cipherSuite = session.cipherSuite,
            sasCode = sas,
            remoteAddress = socket.remoteSocketAddress?.toString() ?: "",
        )
    }

    private inner class TcpTlsServer(
        private val serverSocket: SSLServerSocket,
    ) : TransportServer {
        override val port: Int get() = serverSocket.localPort
        override val localFingerprintSha256: ByteArray get() = this@TcpTlsTransport.localFingerprintSha256

        override fun accept(): TransportConnection {
            serverSocket.soTimeout = 0
            return acceptInternal()
        }

        override fun acceptWithTimeout(timeoutMs: Int): TransportConnection? {
            serverSocket.soTimeout = timeoutMs.coerceAtLeast(1)
            return try {
                acceptInternal()
            } catch (_: SocketTimeoutException) {
                null
            } finally {
                runCatching { serverSocket.soTimeout = 0 }
            }
        }

        private fun acceptInternal(): TransportConnection {
            val client = serverSocket.accept() as SSLSocket
            try {
                client.tcpNoDelay = true
                client.receiveBufferSize = socketBufferBytes
                client.sendBufferSize = socketBufferBytes
                // Short handshake timeout (5s) prevents stalled raw TCP connections from blocking port 44589
                client.soTimeout = 5_000
                client.startHandshake()
                client.soTimeout = 60_000
                return buildConnection(client)
            } catch (t: Throwable) {
                runCatching { client.close() }
                throw t
            }
        }

        override fun close() {
            serverSocket.close()
        }
    }

    private class TcpTlsConnection(
        private val socket: SSLSocket,
        override val localFingerprintSha256: ByteArray,
        override val peerFingerprintSha256: ByteArray,
        override val tlsProtocol: String,
        override val cipherSuite: String,
        override val sasCode: SasCode,
        override val remoteAddress: String,
    ) : TransportConnection {
        override val inputStream: InputStream = socket.inputStream
        override val outputStream: OutputStream = socket.outputStream

        override fun close() {
            socket.close()
        }
    }
}
