package dev.drop.desktop

import dev.drop.app.transfer.LocalReadableHandle
import dev.drop.app.transfer.OutgoingFileSpec
import dev.drop.app.transfer.WebDropServer
import dev.drop.app.transfer.WebDropServer.WebDropPhase
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Phase 3 Forensic Repair Regression Tests:
 * Full WebDrop state machine, honest browser-connection detection, dynamic /files.json,
 * /heartbeat, zero-CDN offline HTML, live upload/download progress, and clean stop.
 */
class ForensicRepairPhase3Test {

    @Test
    fun `Phase 3 - WebDrop reports WAITING_FOR_BROWSER until a browser connects, serves zero-CDN HTML, live progress, and dynamic files`() {
        val dir = Files.createTempDirectory("drop-phase3-webdrop").toFile()
        val recvDir = File(dir, "recv").apply { mkdirs() }
        val sharedFile = File(dir, "sample_doc.bin")
        val sharedBytes = ByteArray(256 * 1024).also { Random(303L).nextBytes(it) }
        sharedFile.writeBytes(sharedBytes)

        val states = CopyOnWriteArrayList<WebDropServer.WebDropStateSnapshot>()
        val server = WebDropServer(
            deviceName = "TestHost",
            receiveDir = recvDir,
            onStateChanged = { states += it },
        )
        val port = server.start(0)
        try {
            // 1. Server starts in WAITING_FOR_BROWSER with 0 connected browsers (never fake connected)
            val initial = server.currentSnapshot()
            assertEquals(WebDropPhase.WAITING_FOR_BROWSER, initial.phase)
            assertEquals(0, initial.activeBrowsers)

            // 2. Opening GET /<token> returns valid zero-CDN HTML and transitions to BROWSER_CONNECTED
            val html = URL("http://127.0.0.1:$port/${server.sessionToken}").readText()
            assertTrue(html.contains("DROP"), "HTML must contain DROP header")
            assertTrue(html.contains("/${server.sessionToken}/upload"), "HTML must wire session-scoped upload endpoint")
            assertTrue(html.contains("/${server.sessionToken}/files.json"), "HTML must wire live files.json refresh")
            assertFalse(html.contains("https://"), "Offline WebDrop HTML must have ZERO external HTTPS CDN links")
            assertFalse(html.contains("http://"), "Offline WebDrop HTML must have ZERO external HTTP CDN links")
            assertEquals(WebDropPhase.BROWSER_CONNECTED, server.currentSnapshot().phase)
            assertEquals(1, server.currentSnapshot().activeBrowsers)

            // 3. Heartbeat keeps browser connected and returns accurate JSON
            val hb = URL("http://127.0.0.1:$port/${server.sessionToken}/heartbeat?cid=safari1").readText()
            assertTrue(hb.contains("\"ok\":true"))
            assertTrue(hb.contains("\"sharedCount\":0"))

            // 4. Dynamically adding shared files reflects immediately in /files.json & download
            server.setSharedFiles(listOf(OutgoingFileSpec(sharedFile.name, sharedFile.length()) { LocalReadableHandle(sharedFile) }))
            val filesJson = URL("http://127.0.0.1:$port/${server.sessionToken}/files.json?cid=safari1").readText()
            assertTrue(filesJson.contains("sample_doc.bin"))

            val downloaded = URL("http://127.0.0.1:$port/${server.sessionToken}/download/0?cid=safari1").readBytes()
            assertArrayEquals(sharedBytes, downloaded, "Downloaded bytes must match source exactly")
            assertTrue(states.any { it.phase == WebDropPhase.DOWNLOADING }, "Host must receive live DOWNLOADING progress")

            // 5. Upload from browser emits UPLOADING state and saves exact bytes
            val uploadBytes = ByteArray(192 * 1024).also { Random(404L).nextBytes(it) }
            val upConn = URL("http://127.0.0.1:$port/${server.sessionToken}/upload?cid=safari1&name=iphone_pic.jpg")
                .openConnection() as HttpURLConnection
            upConn.requestMethod = "POST"
            upConn.doOutput = true
            upConn.setFixedLengthStreamingMode(uploadBytes.size)
            upConn.outputStream.use { it.write(uploadBytes) }
            assertEquals(200, upConn.responseCode)
            upConn.disconnect()

            val saved = File(recvDir, "iphone_pic.jpg")
            assertTrue(saved.isFile)
            assertArrayEquals(uploadBytes, saved.readBytes())
            assertTrue(states.any { it.phase == WebDropPhase.UPLOADING }, "Host must receive live UPLOADING progress")
        } finally {
            server.stop()
        }
        assertEquals(WebDropPhase.STOPPED, server.currentSnapshot().phase)
    }

    @Test
    fun `Phase 3 - Short root URL serves offline 6-digit PIN gate with rate-limiting and HttpOnly session cookie`() {
        val dir = Files.createTempDirectory("drop-phase3-pin").toFile()
        val server = WebDropServer("PinHost", File(dir, "recv"))
        val port = server.start(0)
        try {
            // 1. Root GET / returns zero-CDN monochrome PIN entry page (no file metadata leaked)
            val pinHtml = URL("http://127.0.0.1:$port/").readText()
            assertTrue(pinHtml.contains("6-digit PIN"), "Root must prompt for 6-digit PIN")
            assertFalse(pinHtml.contains("https://"), "PIN page must have zero external HTTPS CDNs")
            assertFalse(pinHtml.contains(server.sessionToken), "PIN page must NEVER leak the session token")

            // 2. Wrong PIN returns 401
            val wrongConn = URL("http://127.0.0.1:$port/auth").openConnection() as HttpURLConnection
            wrongConn.requestMethod = "POST"
            wrongConn.doOutput = true
            val badPin = if (server.sessionPin == "000000") "111111" else "000000"
            wrongConn.outputStream.use { it.write(badPin.toByteArray()) }
            assertEquals(401, wrongConn.responseCode)
            wrongConn.disconnect()

            // 3. Correct 6-digit PIN returns 200 + HttpOnly cookie + redirect path
            val okConn = URL("http://127.0.0.1:$port/auth").openConnection() as HttpURLConnection
            okConn.requestMethod = "POST"
            okConn.doOutput = true
            okConn.outputStream.use { it.write(server.sessionPin.toByteArray()) }
            assertEquals(200, okConn.responseCode)
            val setCookie = okConn.getHeaderField("Set-Cookie").orEmpty()
            assertTrue(setCookie.contains("drop_session=${server.sessionToken}"), "Missing session cookie")
            assertTrue(setCookie.contains("HttpOnly"), "Session cookie must be HttpOnly")
            val body = okConn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("\"redirect\":\"/${server.sessionToken}\""))
            okConn.disconnect()

            // 4. 5 consecutive wrong PINs trigger 429 lockout
            repeat(5) {
                val c = URL("http://127.0.0.1:$port/auth").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.use { it.write(badPin.toByteArray()) }
                assertEquals(401, c.responseCode)
                c.disconnect()
            }
            val locked = URL("http://127.0.0.1:$port/auth").openConnection() as HttpURLConnection
            locked.requestMethod = "POST"
            locked.doOutput = true
            locked.outputStream.use { it.write(server.sessionPin.toByteArray()) }
            assertEquals(429, locked.responseCode, "6th attempt after 5 wrong PINs must be locked out with 429")
            locked.disconnect()
        } finally {
            server.stop()
        }
    }
}
