package dev.drop.app.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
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
        allowOverwrite: Boolean = false,
    ): Pair<File, WritableFileHandle> {
        val safeName = sanitizeRelativeName(relativeName)
        val target = resolveWritableTargetFile(context, safeName, allowOverwrite)
        target.parentFile?.mkdirs()
        if (!target.exists()) target.createNewFile()
        val pfd = ParcelFileDescriptor.open(
            target,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE,
        )
        return target to SafWritableHandle(pfd)
    }

    private fun resolveWritableTargetFile(context: Context, safeName: String, allowOverwrite: Boolean): File {
        @Suppress("DEPRECATION")
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (publicDownloads != null) {
            val dropDir = File(publicDownloads, "DROP")
            val candidate = SafeFileNaming.resolveTargetFile(dropDir, safeName, allowOverwrite)
            val created = runCatching {
                dropDir.mkdirs()
                if (!candidate.exists()) candidate.createNewFile()
                candidate.canWrite()
            }.getOrDefault(false)
            if (created) return candidate
        }
        val appDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "received")
        return SafeFileNaming.resolveTargetFile(appDir, safeName, allowOverwrite)
    }

    fun sanitizeRelativeName(raw: String): String = SafeFileNaming.sanitizeFileName(raw)
}
