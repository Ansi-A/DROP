package dev.drop.transport

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import javax.net.SocketFactory

/**
 * Pluggable transport abstraction for DROP v1.
 * Implementations provide encrypted, authenticated byte streams (TCP+TLS 1.3 by default).
 */
interface Transport {
    val localFingerprintSha256: ByteArray

    fun bindServer(
        port: Int = 0,
        bindAddress: InetAddress? = null,
    ): TransportServer

    fun connect(
        host: String,
        port: Int,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 60_000,
        baseSocketFactory: SocketFactory? = null,
    ): TransportConnection
}

interface TransportServer : Closeable {
    val port: Int
    val localFingerprintSha256: ByteArray

    /** Blocks until a peer connects and completes TLS mutual handshake. */
    fun accept(): TransportConnection

    /** Blocks up to [timeoutMs] waiting for a peer connection, returning null on timeout. */
    fun acceptWithTimeout(timeoutMs: Int): TransportConnection? = accept()
}

interface TransportConnection : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    val localFingerprintSha256: ByteArray
    val peerFingerprintSha256: ByteArray
    val tlsProtocol: String
    val cipherSuite: String
    val sasCode: SasCode
    val remoteAddress: String
}
