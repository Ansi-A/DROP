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

/**
 * Cross-platform safe filename sanitizer & non-overwriting file resolver for Windows, Linux, macOS, and Android.
 */
object SafeFileNaming {

    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun sanitizeFileName(raw: String): String {
        val leaf = raw
            .replace('\u0000', '_')
            .replace('\\', '/')
            .substringAfterLast('/')
            .filter { it >= ' ' && it != '\u007F' }
            .replace("..", "_")
            .replace(Regex("""[<>:"|?*]"""), "_")
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')

        if (leaf.isEmpty()) return "drop_file_${System.currentTimeMillis()}"
        val baseUpper = leaf.substringBefore('.').uppercase()
        return if (baseUpper in WINDOWS_RESERVED) "_$leaf" else leaf
    }

    /**
     * Resolves a target file inside [dir]. When [allowOverwrite] is false (new transfer, not resuming),
     * appends ` (1)`, ` (2)`, ... so existing files in Downloads/DROP are never silently overwritten.
     */
    fun resolveTargetFile(dir: File, rawName: String, allowOverwrite: Boolean): File {
        val safe = sanitizeFileName(rawName)
        val initial = File(dir, safe)
        if (allowOverwrite || !initial.exists()) return initial
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        for (i in 1..9_999) {
            val candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) return candidate
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
    }
}
