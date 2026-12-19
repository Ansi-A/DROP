package dev.drop.app.transfer

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

interface ReadableFileHandle : Closeable {
    val length: Long
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
}

interface WritableFileHandle : Closeable {
    fun writeAt(offset: Long, buffer: ByteArray, length: Int)
    fun sync()
}

data class OutgoingFileSpec(
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val openHandle: () -> ReadableFileHandle,
)

/**
 * Pure-JVM FileChannel-backed random-access handles for Desktop (Windows/Linux/macOS),
 * Android direct files, JVM tests, and benchmarks.
 */
class LocalReadableHandle(file: File) : ReadableFileHandle {
    private val raf = RandomAccessFile(file, "r")
    private val channel = raf.channel
    override val length: Long = raf.length()

    override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var totalRead = 0
        while (totalRead < length) {
            val n = channel.read(bb, offset + totalRead)
            if (n <= 0) break
            totalRead += n
        }
        return totalRead
    }

    override fun close() {
        raf.close()
    }
}

class LocalWritableHandle(file: File, expectedSizeBytes: Long? = null) : WritableFileHandle {
    private val raf: RandomAccessFile
    private val channel get() = raf.channel

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        if (expectedSizeBytes != null && expectedSizeBytes >= 0L && raf.length() < expectedSizeBytes) {
            raf.setLength(expectedSizeBytes)
        }
    }

    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var pos = offset
        while (bb.hasRemaining()) {
            val written = channel.write(bb, pos)
            if (written <= 0) throw IllegalStateException("Zero bytes written at $pos")
            pos += written
        }
    }

    override fun sync() {
        runCatching { raf.fd.sync() }
    }

    override fun close() {
        raf.close()
    }
}
