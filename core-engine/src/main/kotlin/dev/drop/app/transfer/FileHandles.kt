package dev.drop.app.transfer

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption

interface ReadableFileHandle : Closeable {
    val length: Long
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
}

interface WritableFileHandle : Closeable {
    fun writeAt(offset: Long, buffer: ByteArray, length: Int)
    fun sync()

    /** Existing file byte length on disk (used for resume verification before skipping chunks). */
    val existingLengthBytes: Long get() = -1L

    /** Reads back previously written bytes for on-disk SHA-256 resume verification. */
    fun readBackAt(offset: Long, buffer: ByteArray, length: Int): Int = -1

    /**
     * Publishes a staged `.drop.part` file to its final destination after complete SHA-256 verification.
     * Returns the final published path if renamed/published, or null if already at final path.
     */
    fun commitFinal(): String? = null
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

class LocalWritableHandle @JvmOverloads constructor(
    private val file: File,
    expectedSizeBytes: Long? = null,
    allowedParentDir: File? = null,
    private val publishTargetResolver: (() -> File)? = null,
) : WritableFileHandle {
    private val raf: RandomAccessFile
    private val channel get() = raf.channel
    override val existingLengthBytes: Long
    private var closed = false

    init {
        file.parentFile?.mkdirs()
        if (allowedParentDir != null) {
            SafeFileNaming.assertSafeInsideDir(allowedParentDir, file)
        } else if (Files.isSymbolicLink(file.toPath())) {
            throw SecurityException("Refusing to write through symbolic link: ${file.name}")
        }
        existingLengthBytes = if (file.exists()) file.length() else 0L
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

    override fun readBackAt(offset: Long, buffer: ByteArray, length: Int): Int {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var totalRead = 0
        while (totalRead < length) {
            val n = channel.read(bb, offset + totalRead)
            if (n <= 0) break
            totalRead += n
        }
        return totalRead
    }

    override fun sync() {
        runCatching { raf.fd.sync() }
    }

    override fun commitFinal(): String? {
        val resolver = publishTargetResolver ?: return null
        sync()
        close()
        val finalTarget = resolver()
        finalTarget.parentFile?.let { SafeFileNaming.assertSafeInsideDir(it, finalTarget) }
        try {
            Files.move(file.toPath(), finalTarget.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Throwable) {
            Files.move(file.toPath(), finalTarget.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return finalTarget.absolutePath
    }

    override fun close() {
        if (!closed) {
            closed = true
            runCatching { raf.close() }
        }
    }
}

/**
 * Cross-platform safe filename sanitizer, symlink guard, `.drop.part` staging resolver,
 * and non-overwriting file publisher for Windows, Linux, macOS, and Android.
 */
object SafeFileNaming {

    const val PART_SUFFIX = ".drop.part"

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
            .take(200)

        if (leaf.isEmpty()) return "drop_file_${System.currentTimeMillis()}"
        val baseUpper = leaf.substringBefore('.').uppercase()
        return if (baseUpper in WINDOWS_RESERVED) "_$leaf" else leaf
    }

    /** Rejects symlinks and verifies [target] resolves strictly inside [allowedDir]. */
    fun assertSafeInsideDir(allowedDir: File, target: File) {
        allowedDir.mkdirs()
        if (Files.isSymbolicLink(target.toPath())) {
            throw SecurityException("Symbolic link target rejected: ${target.name}")
        }
        val dirCanon = allowedDir.canonicalFile.toPath()
        val targetCanon = target.canonicalFile.toPath()
        if (!targetCanon.startsWith(dirCanon) || targetCanon == dirCanon) {
            throw SecurityException("Destination path escapes receive directory: ${target.name}")
        }
    }

    /** Creates a unique, resumable `.drop.part` staging file bound to a specific transfer & file index. */
    fun resolvePartFile(dir: File, transferIdHex: String, fileIndex: Int, rawName: String): File {
        val safe = sanitizeFileName(rawName)
        val tidPrefix = transferIdHex.take(12).ifBlank { "0" }
        val part = File(dir, ".$safe.$tidPrefix.$fileIndex$PART_SUFFIX")
        assertSafeInsideDir(dir, part)
        return part
    }

    /**
     * Resolves a target file inside [dir]. When [allowOverwrite] is false (new transfer, not resuming),
     * appends ` (1)`, ` (2)`, ... so existing files in Downloads/DROP are never silently overwritten.
     */
    fun resolveTargetFile(dir: File, rawName: String, allowOverwrite: Boolean): File {
        val safe = sanitizeFileName(rawName)
        val initial = File(dir, safe)
        assertSafeInsideDir(dir, initial)
        if (allowOverwrite || !initial.exists()) return initial
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        for (i in 1..9_999) {
            val candidate = File(dir, "$stem ($i)$ext")
            if (!candidate.exists()) {
                assertSafeInsideDir(dir, candidate)
                return candidate
            }
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext").also { assertSafeInsideDir(dir, it) }
    }
}
