package dev.drop.protocol

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class CoreProtocolTest {

    private fun transferId(seed: Byte = 7): ByteArray =
        ByteArray(ProtocolConstants.TRANSFER_ID_BYTES) { (it + seed).toByte() }

    @Test
    fun `round trips all control frames and chunk data with reusable buffer`() {
        val id = transferId(1)
        val manifest = DropFrame.Manifest(
            transferId = id,
            chunkSizeBytes = ProtocolConstants.DEFAULT_CHUNK_SIZE,
            compression = CompressionMode.NONE,
            files = listOf(
                DropFrame.FileEntry(0, "video/clip.mp4", 600_000L, 3, "video/mp4"),
                DropFrame.FileEntry(1, "notes.txt", 0L, 0, "text/plain"),
            ),
        )
        val resume = ResumeState.emptyForManifest(manifest).also {
            it.fileBitmaps[0]!!.markVerified(0)
        }
        val chunkPayload = ByteArray(1024) { (it * 31).toByte() }
        val chunkHash = ChunkHasher.sha256(chunkPayload)
        val frames: List<DropFrame> = listOf(
            DropFrame.Hello(deviceName = "Pixel-8"),
            manifest,
            DropFrame.ManifestAck(accepted = true, resumeState = resume),
            DropFrame.ChunkData(
                header = DropFrame.ChunkHeader(0, 1, 262_144L, chunkPayload.size, chunkHash),
                buffer = chunkPayload,
            ),
            DropFrame.ChunkAck(0, 1, ChunkAckStatus.OK),
            DropFrame.TransferComplete(id, 2, 600_000L),
            DropFrame.Cancel(2, "User cancelled"),
            DropFrame.ErrorFrame(500, "Disk full"),
        )

        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        frames.forEach { FrameCodec.writeFrame(out, it, flush = false) }
        out.flush()

        val reusable = ByteArray(ProtocolConstants.DEFAULT_CHUNK_SIZE)
        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))

        assertEquals(frames[0], FrameCodec.readFrame(input, reusable))
        assertEquals(frames[1], FrameCodec.readFrame(input, reusable))
        assertEquals(frames[2], FrameCodec.readFrame(input, reusable))

        val decodedChunk = FrameCodec.readFrame(input, reusable) as DropFrame.ChunkData
        assertSame(reusable, decodedChunk.buffer)
        assertEquals((frames[3] as DropFrame.ChunkData).header, decodedChunk.header)
        assertArrayEquals(chunkPayload, decodedChunk.copyData())
        assertTrue(decodedChunk.verifyHash())

        assertEquals(frames[4], FrameCodec.readFrame(input, reusable))
        assertEquals(frames[5], FrameCodec.readFrame(input, reusable))
        assertEquals(frames[6], FrameCodec.readFrame(input, reusable))
        assertEquals(frames[7], FrameCodec.readFrame(input, reusable))
    }

    @Test
    fun `detects single-bit chunk tampering via SHA-256`() {
        val data = ByteArray(4096) { it.toByte() }
        val hash = ChunkHasher.sha256(data)
        assertTrue(ChunkHasher.verifySha256(data, 0, data.size, hash))

        data[2048] = (data[2048].toInt() xor 0x01).toByte()
        assertFalse(ChunkHasher.verifySha256(data, 0, data.size, hash))
    }

    @Test
    fun `resume bitmap and binary codec track partial offsets accurately`() {
        val id = transferId(9)
        val chunkSize = ProtocolConstants.DEFAULT_CHUNK_SIZE // 256 KiB
        val fileSize = chunkSize.toLong() * 3 + 1234L // 4 chunks, tail = 1234 bytes
        val entry = DropFrame.FileEntry(
            fileIndex = 0,
            relativePath = "archive.tar",
            sizeBytes = fileSize,
            chunkCount = DropFrame.FileEntry.calculateChunkCount(fileSize, chunkSize),
        )
        assertEquals(4, entry.chunkCount)
        assertEquals(1234, entry.chunkLength(3, chunkSize))
        assertEquals(chunkSize.toLong() * 3, entry.chunkOffset(3, chunkSize))

        val bitmap = ChunkBitmap.empty(entry.chunkCount)
        bitmap.markVerified(0)
        bitmap.markVerified(3) // tail chunk verified out of order

        assertEquals(listOf(1, 2), bitmap.missingChunkIndices())
        assertEquals(1, bitmap.nextMissingChunk())
        assertEquals(chunkSize.toLong() + 1234L, bitmap.verifiedByteCount(fileSize, chunkSize))
        assertFalse(bitmap.isComplete())

        val state = ResumeState(id, chunkSize, mapOf(0 to bitmap))
        val encoded = ResumeStateCodec.encode(state)
        val decoded = ResumeStateCodec.decode(encoded)
        assertEquals(state, decoded)
        assertEquals(2, decoded.totalVerifiedChunks())
        assertEquals(4, decoded.totalChunks())
    }

    @Test
    fun `rejects invalid magic, unsupported version, and oversized frames`() {
        val badMagic = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0x12345678)
                writeByte(1)
                writeByte(1)
                writeShort(0)
                writeInt(0)
            }
        }.toByteArray()
        assertThrows(ProtocolException::class.java) {
            FrameCodec.readFrame(DataInputStream(ByteArrayInputStream(badMagic)))
        }

        val badVersion = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(ProtocolConstants.MAGIC)
                writeByte(99)
                writeByte(1)
                writeShort(0)
                writeInt(0)
            }
        }.toByteArray()
        assertThrows(ProtocolException::class.java) {
            FrameCodec.readFrame(DataInputStream(ByteArrayInputStream(badVersion)))
        }

        val hugePayload = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(ProtocolConstants.MAGIC)
                writeByte(1)
                writeByte(FrameType.HELLO.code.toInt())
                writeShort(0)
                writeInt(ProtocolConstants.MAX_CONTROL_PAYLOAD_BYTES + 1)
            }
        }.toByteArray()
        assertThrows(ProtocolException::class.java) {
            FrameCodec.readFrame(DataInputStream(ByteArrayInputStream(hugePayload)))
        }
    }
}
