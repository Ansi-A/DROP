package dev.drop.app.transfer

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Android SAF ParcelFileDescriptor random-access readable handle using FileChannel positional I/O.
 */
class SafReadableHandle(
    private val pfd: ParcelFileDescriptor,
    override val length: Long,
) : ReadableFileHandle {
    private val fis = FileInputStream(pfd.fileDescriptor)
    private val channel = fis.channel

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
        runCatching { fis.close() }
        runCatching { pfd.close() }
    }
}

/**
 * Android SAF ParcelFileDescriptor random-access writable handle for in-place resumable writes.
 */
class SafWritableHandle(
    private val pfd: ParcelFileDescriptor,
) : WritableFileHandle {
    private val fos = FileOutputStream(pfd.fileDescriptor)
    private val channel = fos.channel

    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var pos = offset
        while (bb.hasRemaining()) {
            val written = channel.write(bb, pos)
            if (written <= 0) throw IllegalStateException("Zero bytes written to SAF channel at $pos")
            pos += written
        }
    }

    override fun sync() {
        runCatching { channel.force(false) }
    }

    override fun close() {
        runCatching { fos.close() }
        runCatching { pfd.close() }
    }
}

/**
 * Android 10+ (API 29+) direct pending MediaStore.Downloads writable handle.
 * Writes parallel chunks directly into the final MediaStore entry (`IS_PENDING = 1`) via
 * `FileChannel` positional I/O — eliminating the 2× disk space copy and post-transfer UI freeze.
 * On `commitFinal()`, syncs and atomically flips `IS_PENDING = 0` so the file appears in `Downloads/DROP`.
 */
class MediaStorePendingWritableHandle(
    private val context: Context,
    private val mediaUri: Uri,
    private val pfd: ParcelFileDescriptor,
    private val expectedPublicPath: String,
    private val onFinalizing: (() -> Unit)? = null,
) : WritableFileHandle {
    private val fos = FileOutputStream(pfd.fileDescriptor)
    private val fis = FileInputStream(pfd.fileDescriptor)
    private val writeChannel = fos.channel
    private val readChannel = fis.channel
    override val existingLengthBytes: Long = runCatching { pfd.statSize.coerceAtLeast(0L) }.getOrDefault(0L)
    private var committed = false
    private var closed = false

    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var pos = offset
        while (bb.hasRemaining()) {
            val written = writeChannel.write(bb, pos)
            if (written <= 0) throw IllegalStateException("Zero bytes written to MediaStore channel at $pos")
            pos += written
        }
    }

    override fun readBackAt(offset: Long, buffer: ByteArray, length: Int): Int {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var totalRead = 0
        while (totalRead < length) {
            val n = readChannel.read(bb, offset + totalRead)
            if (n <= 0) break
            totalRead += n
        }
        return totalRead
    }

    override fun sync() {
        runCatching { writeChannel.force(false) }
    }

    override fun commitFinal(): String {
        onFinalizing?.invoke()
        sync()
        closeStreamsOnly()
        val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        context.contentResolver.update(mediaUri, done, null, null)
        committed = true
        // FOR-14: Query actual system-assigned DISPLAY_NAME in case MediaStore renamed a collision (e.g. file (1).ext).
        val expectedFile = File(expectedPublicPath)
        val actualDisplayName = runCatching {
            context.contentResolver.query(
                mediaUri,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
        val resolvedFile = if (actualDisplayName != null && expectedFile.parentFile != null) {
            File(expectedFile.parentFile, actualDisplayName)
        } else {
            expectedFile
        }
        return if (resolvedFile.exists()) resolvedFile.absolutePath else mediaUri.toString()
    }

    private fun closeStreamsOnly() {
        if (!closed) {
            closed = true
            runCatching { fos.close() }
            runCatching { fis.close() }
            runCatching { pfd.close() }
        }
    }

    override fun discardUncommitted() {
        closeStreamsOnly()
        if (!committed) {
            runCatching { context.contentResolver.delete(mediaUri, null, null) }
        }
    }

    override fun close() {
        closeStreamsOnly()
    }
}

/**
 * Staged Android receiver handle (Android 8-9 or MediaStore fallback):
 * 1. Writes parallel chunks into an isolated `.drop.part` staging file with full random-access
 *    `readBackAt` support for on-disk SHA-256 resume verification (`AUD-CRIT-01`).
 * 2. On `commitFinal()`, publishes the verified file into public `Downloads/DROP` via
 *    `MediaStore.Downloads` on Android 10+ (API 29+) so it survives app uninstall (`AUD-MED-03`),
 *    and atomically moves it into public `Downloads/DROP` on Android 8-9 (API 26-28).
 */
class AndroidStagedWritableHandle(
    private val context: Context,
    private val stagingDir: File,
    private val partFile: File,
    private val rawDisplayName: String,
    expectedSizeBytes: Long,
) : WritableFileHandle {

    private val delegate = LocalWritableHandle(
        file = partFile,
        expectedSizeBytes = expectedSizeBytes,
        allowedParentDir = stagingDir,
    )

    private var committed = false

    override val existingLengthBytes: Long get() = delegate.existingLengthBytes

    override fun writeAt(offset: Long, buffer: ByteArray, length: Int) {
        delegate.writeAt(offset, buffer, length)
    }

    override fun readBackAt(offset: Long, buffer: ByteArray, length: Int): Int =
        delegate.readBackAt(offset, buffer, length)

    override fun sync() {
        delegate.sync()
    }

    override fun commitFinal(): String {
        delegate.sync()
        delegate.close()

        val safeName = SafeFileNaming.sanitizeFileName(rawDisplayName)

        // Android 10+ (API 29+): Publish to public Downloads/DROP via MediaStore.Downloads so files survive uninstall
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val publishedPublic = publishViaMediaStoreDownloads(safeName)
            if (publishedPublic != null) {
                // Also keep a clean local reference in app Downloads if public path isn't directly readable as File
                partFile.delete()
                committed = true
                return publishedPublic
            }
        }

        // Android 8-9 (API 26-28) or fallback: atomic move to public Downloads/DROP or app Downloads
        val targetDir = resolveBestDirectDirectory(context)
        val finalTarget = SafeFileNaming.resolveTargetFile(targetDir, safeName, allowOverwrite = false)
        if (!partFile.renameTo(finalTarget)) {
            partFile.copyTo(finalTarget, overwrite = false)
            partFile.delete()
        }
        committed = true
        return finalTarget.absolutePath
    }

    private fun publishViaMediaStoreDownloads(safeName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DROP")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(partFile).use { inp -> inp.copyTo(out, 256 * 1024) }
            } ?: throw IllegalStateException("Unable to open MediaStore output stream")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            @Suppress("DEPRECATION")
            val publicFile = File(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DROP"),
                safeName,
            )
            if (publicFile.exists()) publicFile.absolutePath else uri.toString()
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    override fun discardUncommitted() {
        delegate.close()
        if (!committed) {
            runCatching { partFile.delete() }
        }
    }

    override fun close() {
        delegate.close()
    }

    private fun resolveBestDirectDirectory(context: Context): File {
        @Suppress("DEPRECATION")
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (publicDownloads != null) {
            val dropDir = File(publicDownloads, "DROP")
            if (dropDir.mkdirs() || dropDir.isDirectory) {
                if (dropDir.canWrite()) return dropDir
            }
        }
        val appDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "received")
        appDir.mkdirs()
        return appDir
    }
}

object SafUriHelper {

    fun resolveOutgoingSpec(contentResolver: ContentResolver, uri: Uri): OutgoingFileSpec? {
        var name = "file"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }

        if (size < 0L) {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                size = pfd.statSize.coerceAtLeast(0L)
            } ?: return null
        }

        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return OutgoingFileSpec(
            displayName = sanitizeRelativeName(name),
            sizeBytes = size,
            mimeType = mime,
            openHandle = {
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Unable to open SAF URI for read: $uri")
                SafReadableHandle(pfd, size)
            },
        )
    }

    fun openReceiveTarget(
        context: Context,
        relativeName: String,
        expectedSizeBytes: Long,
        transferIdHex: String = "",
        fileIndex: Int = 0,
        onFinalizing: (() -> Unit)? = null,
        existingPendingUri: String? = null,
        onPendingUriCreated: ((String) -> Unit)? = null,
    ): Pair<File, WritableFileHandle> {
        // Android 10+ (API 29+): Write directly into a pending MediaStore.Downloads entry (IS_PENDING = 1)
        // to avoid 2x disk space usage and post-transfer copy stalls on multi-GB files.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val direct = tryOpenPendingMediaStoreHandle(
                context = context,
                relativeName = relativeName,
                onFinalizing = onFinalizing,
                existingPendingUri = existingPendingUri,
                onPendingUriCreated = onPendingUriCreated,
            )
            if (direct != null) return direct
        }

        val stagingDir = File(context.cacheDir, "drop-staging").apply { mkdirs() }
        val partFile = SafeFileNaming.resolvePartFile(stagingDir, transferIdHex, fileIndex, relativeName)
        val handle = AndroidStagedWritableHandle(
            context = context,
            stagingDir = stagingDir,
            partFile = partFile,
            rawDisplayName = relativeName,
            expectedSizeBytes = expectedSizeBytes,
        )
        return partFile to handle
    }

    private fun tryOpenPendingMediaStoreHandle(
        context: Context,
        relativeName: String,
        onFinalizing: (() -> Unit)?,
        existingPendingUri: String? = null,
        onPendingUriCreated: ((String) -> Unit)? = null,
    ): Pair<File, WritableFileHandle>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val safeRel = SafeFileNaming.sanitizeRelativePath(relativeName)
            val subDir = safeRel.substringBeforeLast('/', "")
            val leafName = safeRel.substringAfterLast('/')
            val relPath = if (subDir.isNotBlank()) {
                "${Environment.DIRECTORY_DOWNLOADS}/DROP/$subDir"
            } else {
                "${Environment.DIRECTORY_DOWNLOADS}/DROP"
            }
            val resolver = context.contentResolver
            @Suppress("DEPRECATION")
            val expectedFile = File(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), if (subDir.isNotBlank()) "DROP/$subDir" else "DROP"),
                leafName,
            )

            // FOR-03: Re-open existing pending MediaStore URI on resume instead of inserting an orphan row.
            if (!existingPendingUri.isNullOrBlank()) {
                val reusedUri = runCatching { Uri.parse(existingPendingUri) }.getOrNull()
                if (reusedUri != null) {
                    val reusedPfd = runCatching { resolver.openFileDescriptor(reusedUri, "rw") }.getOrNull()
                    if (reusedPfd != null) {
                        return@runCatching expectedFile to MediaStorePendingWritableHandle(
                            context = context,
                            mediaUri = reusedUri,
                            pfd = reusedPfd,
                            expectedPublicPath = expectedFile.absolutePath,
                            onFinalizing = onFinalizing,
                        )
                    }
                }
            }

            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, leafName)
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            val pfd = resolver.openFileDescriptor(uri, "rw") ?: run {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            onPendingUriCreated?.invoke(uri.toString())
            expectedFile to MediaStorePendingWritableHandle(
                context = context,
                mediaUri = uri,
                pfd = pfd,
                expectedPublicPath = expectedFile.absolutePath,
                onFinalizing = onFinalizing,
            )
        }.getOrNull()
    }

    fun sanitizeRelativeName(raw: String): String = SafeFileNaming.sanitizeFileName(raw)
}
