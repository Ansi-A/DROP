package dev.drop.desktop

import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.WebDropServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.Random

/**
 * Phase 4 Forensic Repair Regression Tests:
 * - FOR-12: WebDrop Host-header DNS rebinding defense & security headers
 * - FOR-05: WebDrop invokes prepareBeforeSend for lazy split-APK (.apks) downloads so Content-Length is exact
 */
class ForensicRepairPhase4Test {

    @Test
    fun `FOR-12 - WebDrop rejects external DNS Host headers (DNS rebinding) and sets security headers`() {
        val dir = Files.createTempDirectory("drop-for12").toFile()
        val server = WebDropServer("HostGuard", File(dir, "recv"))
        val port = server.start(0)
        try {
            // External domain Host header must be rejected with 403 Forbidden
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val req = "GET /${server.sessionToken} HTTP/1.1\r\n" +
                    "Host: attacker.evil.example:$port\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray())
                sock.getOutputStream().flush()
                val statusLine = sock.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue(statusLine.contains("403"), "External Host header must be rejected with 403, got: $statusLine")
            }

            // Local IP Host header must succeed and include X-Content-Type-Options: nosniff + Cache-Control: no-store
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val req = "GET /${server.sessionToken} HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray())
                sock.getOutputStream().flush()
                val resp = sock.getInputStream().bufferedReader().readText()
                assertTrue(resp.startsWith("HTTP/1.1 200 OK"), "Valid local IP Host must return 200 OK")
                assertTrue(resp.contains("X-Content-Type-Options: nosniff"), "Missing nosniff header")
                assertTrue(resp.contains("Cache-Control: no-store"), "Missing Cache-Control: no-store header")
            }

            assertFalse(server.isAllowedHostHeader("evil.com:8080"))
            assertTrue(server.isAllowedHostHeader("192.168.43.1:51234"))
            assertTrue(server.isAllowedHostHeader("localhost:51234"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `FOR-05 - WebDrop download invokes prepareBeforeSend so split-APK bundles have exact Content-Length`() {
        val dir = Files.createTempDirectory("drop-for05").toFile()
        val bundledFile = File(dir, "MyApp.apks")
        val bundleBytes = ByteArray(512 * 1024).also { Random(505L).nextBytes(it) }
        bundledFile.writeBytes(bundleBytes)

        // Simulate an un-materialized split-APK spec whose initial sizeBytes estimate (100) is smaller than the real bundle (512 KiB)
        val lazySpec = OutgoingFileSpec(
            displayName = "MyApp.apks",
            sizeBytes = 100L,
            prepareBeforeSend = {
                OutgoingFileSpec(
                    displayName = bundledFile.name,
                    sizeBytes = bundledFile.length(),
                    openHandle = { LocalReadableHandle(bundledFile) },
                )
            },
            openHandle = { error("Raw openHandle should not be called before prepareBeforeSend") },
        )

        val server = WebDropServer("SplitApkHost", File(dir, "recv"))
        server.setSharedFiles(listOf(lazySpec))
        val port = server.start(0)
        try {
            val downloaded = URL("http://127.0.0.1:$port/${server.sessionToken}/download/0").readBytes()
            assertEquals(bundleBytes.size, downloaded.size, "Download must NOT truncate to stale estimate")
            assertArrayEquals(bundleBytes, downloaded, "Downloaded .apks bundle must match byte-for-byte")
        } finally {
            server.stop()
        }
    }
}
