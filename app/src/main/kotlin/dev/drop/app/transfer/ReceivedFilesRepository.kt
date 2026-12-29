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
                    val isApk = ext == "apk" || ext == "apks"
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
        val isApk = file.extension.equals("apk", ignoreCase = true) ||
            file.extension.equals("apks", ignoreCase = true)

        if (isApk && !dev.drop.app.BuildConfig.ALLOW_IN_APP_APK_INSTALL) {
            val downloadsIntent = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(downloadsIntent) }
            return "Tap the file in your system Files app to install."
        }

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

        if (file.extension.equals("apks", ignoreCase = true)) {
            return installSplitApksBundle(file)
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

    /**
     * Installs a received `.apks` split-APK bundle atomically via Android's `PackageInstaller.Session`
     * (only invoked on the `direct` flavor where `ALLOW_IN_APP_APK_INSTALL == true`).
     */
    private fun installSplitApksBundle(bundleFile: File): String? {
        return try {
            val installer = context.packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            )
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                val buf = ByteArray(128 * 1024)
                var apkCount = 0
                java.util.zip.ZipInputStream(java.io.BufferedInputStream(java.io.FileInputStream(bundleFile), 128 * 1024)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                            val safeEntry = SafeFileNaming.sanitizeFileName(entry.name)
                            session.openWrite(safeEntry, 0, -1).use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                                session.fsync(out)
                            }
                            apkCount++
                        }
                        zis.closeEntry()
                    }
                }
                if (apkCount == 0) {
                    session.abandon()
                    return "No APK entries found inside ${bundleFile.name}"
                }
                val callbackIntent = Intent(context.packageName + ".INSTALL_COMPLETE")
                val pending = android.app.PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
            "Installing split app bundle (${bundleFile.name}) — follow the system prompt."
        } catch (t: Throwable) {
            "Split APK install failed: ${t.message}"
        }
    }

    fun deleteFile(file: File): Boolean = runCatching { file.delete() }.getOrDefault(false)
}
