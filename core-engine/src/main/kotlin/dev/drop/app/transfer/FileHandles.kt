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

    /**
     * Deletes an uncommitted staged file or pending MediaStore entry when a transfer/upload is
     * permanently aborted or discarded. No-op once [commitFinal] has succeeded.
     */
    fun discardUncommitted() {}
}

data class OutgoingFileSpec(
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String = "application/octet-stream",
    val prepareBeforeSend: (() -> OutgoingFileSpec)? = null,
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
    private var committed = false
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
        committed = true
        return finalTarget.absolutePath
    }

    override fun discardUncommitted() {
        close()
        if (!committed && publishTargetResolver != null) {
            runCatching { file.delete() }
        }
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
            .filter { ch ->
                ch >= ' ' &&
                    ch != '\u007F' &&
                    ch !in '\u202A'..'\u202E' &&
                    ch !in '\u2066'..'\u2069' &&
                    ch != '\u200E' &&
                    ch != '\u200F'
            }
            .replace("..", "_")
            .replace(Regex("""[<>:"|?*]"""), "_")
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')
            .take(200)

        if (leaf.isEmpty()) return "drop_file_${System.currentTimeMillis()}"
        val capped = capUtf8Bytes(leaf, maxBytes = 180)
        val baseUpper = capped.substringBefore('.').uppercase()
        return if (baseUpper in WINDOWS_RESERVED) "_$capped" else capped
    }

    /**
     * Sanitizes a relative folder/file path (e.g. `Photos/2026/img.jpg`) while preserving safe
     * subdirectories and rejecting traversal (`..`), absolute paths, backslashes, and reserved names.
     */
    fun sanitizeRelativePath(raw: String): String {
        val normalized = raw.replace('\u0000', '_').replace('\\', '/').trim('/')
        val segments = normalized.split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { seg -> sanitizeFileName(seg) }
            .filter { it.isNotEmpty() }
        return if (segments.isEmpty()) sanitizeFileName(raw) else segments.joinToString("/")
    }

    /** Caps a filename to [maxBytes] UTF-8 bytes while preserving its extension and full Unicode code points (emojis). */
    private fun capUtf8Bytes(name: String, maxBytes: Int): String {
        if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        val stemBudget = (maxBytes - extBytes).coerceAtLeast(16)
        val stem = if (ext.isNotEmpty()) name.substring(0, dot) else name
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < stem.length) {
            val cp = Character.codePointAt(stem, i)
            val cpLen = Character.charCount(cp)
            val piece = stem.substring(i, i + cpLen)
            val b = piece.toByteArray(Charsets.UTF_8).size
            if (used + b > stemBudget) break
            sb.append(piece)
            used += b
            i += cpLen
        }
        return (sb.toString().trimEnd('.', ' ').ifEmpty { "drop_file" }) + ext
    }

    /** Deletes abandoned `.drop.part`, `.resume`, and `.digests` files older than [maxAgeMs] (default 24h). */
    fun cleanupStalePartials(dir: File, maxAgeMs: Long = 24L * 60 * 60 * 1000L, nowMs: Long = System.currentTimeMillis()): Int {
        if (!dir.isDirectory) return 0
        val cutoff = nowMs - maxAgeMs
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !Files.isSymbolicLink(f.toPath())) {
                val n = f.name
                val isTemp = n.endsWith(PART_SUFFIX) || n.endsWith(".resume") || n.endsWith(".digests")
                if (isTemp && f.lastModified() in 1L until cutoff) {
                    if (runCatching { f.delete() }.getOrDefault(false)) removed++
                }
            }
        }
        return removed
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
        val safeRel = sanitizeRelativePath(rawName)
        val subPath = safeRel.substringBeforeLast('/', "")
        val leaf = safeRel.substringAfterLast('/')
        val targetDir = if (subPath.isNotBlank()) File(dir, subPath).also { it.mkdirs() } else dir
        if (targetDir != dir) assertSafeInsideDir(dir, targetDir)
        val initial = File(targetDir, leaf)
        assertSafeInsideDir(dir, initial)
        if (allowOverwrite || !initial.exists()) return initial
        val dot = leaf.lastIndexOf('.')
        val stem = if (dot > 0) leaf.substring(0, dot) else leaf
        val ext = if (dot > 0) leaf.substring(dot) else ""
        for (i in 1..9_999) {
            val candidate = File(targetDir, "$stem ($i)$ext")
            if (!candidate.exists()) {
                assertSafeInsideDir(dir, candidate)
                return candidate
            }
        }
        return File(targetDir, "${stem}_${System.currentTimeMillis()}$ext").also { assertSafeInsideDir(dir, it) }
    }

    /**
     * Recursively expands a list of files and/or directories into [OutgoingFileSpec] entries
     * with safe relative paths (e.g. `MyFolder/Sub/file.txt`), skipping symbolic links.
     */
    fun expandFilesAndFolders(inputs: List<File>): List<OutgoingFileSpec> {
        val specs = mutableListOf<OutgoingFileSpec>()
        for (input in inputs) {
            if (Files.isSymbolicLink(input.toPath())) continue
            if (input.isFile && input.canRead()) {
                specs += OutgoingFileSpec(
                    displayName = sanitizeFileName(input.name),
                    sizeBytes = input.length(),
                ) { LocalReadableHandle(input) }
            } else if (input.isDirectory) {
                val rootName = sanitizeFileName(input.name)
                val basePath = input.canonicalFile.toPath()
                input.walkTopDown()
                    .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) }
                    .filter { f -> f.isFile && f.canRead() && !Files.isSymbolicLink(f.toPath()) }
                    .forEach { file ->
                        val rel = basePath.relativize(file.canonicalFile.toPath())
                            .toString()
                            .replace('\\', '/')
                        val safeRel = sanitizeRelativePath("$rootName/$rel")
                        specs += OutgoingFileSpec(
                            displayName = safeRel,
                            sizeBytes = file.length(),
                        ) { LocalReadableHandle(file) }
                    }
            }
        }
        return specs
    }
}
