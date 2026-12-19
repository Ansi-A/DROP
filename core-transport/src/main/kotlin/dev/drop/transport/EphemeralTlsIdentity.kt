package dev.drop.transport

import dev.drop.protocol.ChunkHasher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generates an ephemeral EC P-256 self-signed X.509v3 certificate using ONLY standard JCA
 * primitives and a minimal ASN.1 DER encoder (zero BouncyCastle / zero external crypto deps).
 * Works identically on JVM 17+ and Android API 26–35.
 */
data class EphemeralTlsIdentity(
    val keyPair: KeyPair,
    val certificate: X509Certificate,
    val fingerprintSha256: ByteArray,
    val keyStore: KeyStore,
    val keyStorePassword: CharArray,
) {
    val fingerprintHex: String get() = ChunkHasher.toHex(fingerprintSha256)

    companion object {
        private val RANDOM = SecureRandom()

        // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
        private val OID_ECDSA_WITH_SHA256 = byteArrayOf(
            0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02,
        )

        // OID 2.5.4.3 (commonName)
        private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

        // OID 2.5.29.19 (basicConstraints)
        private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13)

        // OID 2.5.29.15 (keyUsage)
        private val OID_KEY_USAGE = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x0F)

        @JvmOverloads
        fun generate(
            commonName: String = "DROP-P2P",
            notBeforeMs: Long = System.currentTimeMillis() - 24 * 60 * 60_000L,
            notAfterMs: Long = System.currentTimeMillis() + 48 * 60 * 60_000L,
        ): EphemeralTlsIdentity {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), RANDOM)
            val keyPair = kpg.generateKeyPair()

            val serialBytes = ByteArray(16).also { RANDOM.nextBytes(it) }
            val serial = BigInteger(1, serialBytes).max(BigInteger.ONE)

            val notBefore = Date(notBeforeMs)
            val notAfter = Date(notAfterMs)

            val algId = derSequence(OID_ECDSA_WITH_SHA256)
            val name = buildCommonName(commonName)
            val validity = derSequence(
                derUtcTime(notBefore),
                derUtcTime(notAfter),
            )
            val extensions = buildExtensions()

            val tbsCertificate = derSequence(
                derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // v3
                derInteger(serial),
                algId,
                name, // issuer
                validity,
                name, // subject
                keyPair.public.encoded, // already a DER SubjectPublicKeyInfo SEQUENCE
                derExplicitTag(3, extensions),
            )

            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private, RANDOM)
            signer.update(tbsCertificate)
            val signatureBytes = signer.sign()

            val certDer = derSequence(
                tbsCertificate,
                algId,
                derBitString(signatureBytes),
            )

            val cf = CertificateFactory.getInstance("X.509")
            val x509 = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
            val fingerprint = ChunkHasher.sha256(x509.encoded)

            val password = "drop".toCharArray()
            val ks = KeyStore.getInstance(KeyStore.getDefaultType())
            ks.load(null, null)
            ks.setKeyEntry("drop-ephemeral", keyPair.private, password, arrayOf(x509))

            return EphemeralTlsIdentity(
                keyPair = keyPair,
                certificate = x509,
                fingerprintSha256 = fingerprint,
                keyStore = ks,
                keyStorePassword = password,
            )
        }

        private fun buildCommonName(cn: String): ByteArray {
            val cnBytes = cn.toByteArray(StandardCharsets.UTF_8)
            val utf8String = derTlv(0x0C, cnBytes)
            val attrTypeAndValue = derSequence(OID_COMMON_NAME, utf8String)
            val rdn = derTlv(0x31, attrTypeAndValue) // SET
            return derSequence(rdn)
        }

        private fun buildExtensions(): ByteArray {
            // BasicConstraints: critical=true, SEQUENCE {} (cA=false default)
            val bcValue = derTlv(0x04, derSequence())
            val bcExt = derSequence(OID_BASIC_CONSTRAINTS, derBoolean(true), bcValue)

            // KeyUsage: critical=true, BIT STRING digitalSignature (bit 0 = 0x80, 7 unused bits)
            val kuBitString = derTlv(0x03, byteArrayOf(0x07, 0x80.toByte()))
            val kuValue = derTlv(0x04, kuBitString)
            val kuExt = derSequence(OID_KEY_USAGE, derBoolean(true), kuValue)

            return derSequence(bcExt, kuExt)
        }

        private fun derSequence(vararg elements: ByteArray): ByteArray {
            val body = ByteArrayOutputStream()
            for (el in elements) body.write(el)
            return derTlv(0x30, body.toByteArray())
        }

        private fun derExplicitTag(tagNumber: Int, content: ByteArray): ByteArray =
            derTlv(0xA0 or tagNumber, content)

        private fun derInteger(value: BigInteger): ByteArray =
            derTlv(0x02, value.toByteArray())

        private fun derBoolean(value: Boolean): ByteArray =
            derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

        private fun derBitString(bytes: ByteArray): ByteArray {
            val content = ByteArray(bytes.size + 1)
            content[0] = 0x00 // 0 unused bits
            System.arraycopy(bytes, 0, content, 1, bytes.size)
            return derTlv(0x03, content)
        }

        private fun derUtcTime(date: Date): ByteArray {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return derTlv(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
        }

        private fun derTlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(2 + content.size)
            out.write(tag)
            val len = content.size
            if (len < 0x80) {
                out.write(len)
            } else {
                val lenBytes = ByteArrayOutputStream()
                var tmp = len
                while (tmp > 0) {
                    lenBytes.write(tmp and 0xFF)
                    tmp = tmp ushr 8
                }
                val reversed = lenBytes.toByteArray().reversedArray()
                out.write(0x80 or reversed.size)
                out.write(reversed)
            }
            out.write(content)
            return out.toByteArray()
        }
    }
}
