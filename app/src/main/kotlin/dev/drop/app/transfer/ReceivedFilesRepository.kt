package dev.drop.app.transfer

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

data class ReceivedFileItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isApk: Boolean,
    val mimeType: String,
)

/**
 * Manages received DROP files across public Downloads/DROP and app Downloads fallback,
 * providing one-click APK install and native file opening via FileProvider.
 */
class ReceivedFilesRepository(private val context: Context) {

    fun receiveDirectories(): List<File> {
        val dirs = mutableListOf<File>()
        @Suppress("DEPRECATION")
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (publicDownloads != null) {
            dirs += File(publicDownloads, "DROP")
        }
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { dirs += it }
        dirs += File(context.filesDir, "received")
        return dirs.distinctBy { it.absolutePath }
    }

    fun listReceivedFiles(): List<ReceivedFileItem> {
        val items = mutableListOf<ReceivedFileItem>()
        for (dir in receiveDirectories()) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles()?.forEach { file ->
                val isIncomplete = file.name.endsWith(SafeFileNaming.PART_SUFFIX) ||
                    file.name.endsWith(".tmp") ||
                    file.name.endsWith(".resume") ||
                    file.name.endsWith(".digests")
                // AUD-LOW-01: Allow legitimate 0-byte completed files; exclude incomplete .drop.part / .tmp files
                if (file.isFile && !isIncomplete) {
                    val ext = file.extension.lowercase(Locale.US)
                    val isApk = ext == "apk"
                    val mime = if (isApk) {
                        "application/vnd.android.package-archive"
                    } else {
                        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                    }
                    items += ReceivedFileItem(
                        file = file,
                        name = file.name,
                        sizeBytes = file.length(),
                        lastModifiedMs = file.lastModified(),
                        isApk = isApk,
                        mimeType = mime,
                    )
                }
            }
        }
        return items.sortedByDescending { it.lastModifiedMs }
    }

    fun scanReceivedPaths(paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        }
    }

    /**
     * Launches Android's package installer for APKs or default viewer for other files.
     * Returns an optional status/hint message for the UI if user action is required.
     */
    fun openOrInstall(file: File): String? {
        if (!file.exists()) return "File no longer exists."
        val isApk = file.extension.equals("apk", ignoreCase = true)

        if (isApk && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(permIntent) }
            return "Enable \"Allow from this source\" for DROP, then tap Install again."
        }

        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse {
            return "Unable to share file URI: ${it.message}"
        }

        val mime = if (isApk) {
            "application/vnd.android.package-archive"
        } else {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.US)) ?: "*/*"
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            null
        } catch (_: Throwable) {
            "No app found on device to open ${file.name}"
        }
    }

    fun deleteFile(file: File): Boolean = runCatching { file.delete() }.getOrDefault(false)
}
