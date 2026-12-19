package dev.drop.desktop

import dev.drop.app.transfer.TransferResult
import dev.drop.protocol.ChunkHasher
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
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
}
