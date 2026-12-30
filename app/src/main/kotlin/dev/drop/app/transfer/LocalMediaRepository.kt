package dev.drop.app.transfer

import android.content.ContentUris
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import java.io.File
import java.util.Locale

enum class ShareCategory(val label: String) {
    APPS("Apps"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    FILES("Files"),
}

data class ShareableItem(
    val id: String,
    val category: ShareCategory,
    val title: String,
    val subtitle: String,
    val sizeBytes: Long,
    val mimeType: String,
    val packageName: String? = null,
    val contentUri: Uri? = null,
    val outgoingSpec: OutgoingFileSpec,
)

/**
 * Lightweight, zero-dependency device browser for SHAREit-style tabbed selection:
 * Installed Apps (APK), Photos, Videos, Audio, and Documents/Files.
 */
class LocalMediaRepository(private val context: Context) {

    private val resolver = context.contentResolver
    private val pm = context.packageManager

    // Strictly bounded in-memory thumbnail & icon caches (max 64 small 96px/128px bitmaps each)
    private val iconCache = LruCache<String, Bitmap>(64)
    private val thumbCache = LruCache<String, Bitmap>(64)

    fun loadApps(includeSystem: Boolean = false): List<ShareableItem> {
        val byPackage = LinkedHashMap<String, ApplicationInfo>()

        // 1. Query all installed applications (including debug/sideloaded Flutter & Android apps)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            }
        }.getOrDefault(emptyList()).forEach { info ->
            byPackage[info.packageName] = info
        }

        // 2. Also union all launcher activities (guarantees visibility on strict OEM ROMs)
        runCatching {
            val launcherIntent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            resolved.forEach { ri ->
                ri.activityInfo?.applicationInfo?.let { info ->
                    byPackage.putIfAbsent(info.packageName, info)
                }
            }
        }

        val result = ArrayList<ShareableItem>(byPackage.size)
        for (appInfo in byPackage.values) {
            // Always exclude invisible background services, overlays, and stubs with no launcher icon
            if (pm.getLaunchIntentForPackage(appInfo.packageName) == null) continue
            if (!includeSystem) {
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem) continue
            }

            val sourcePath = appInfo.publicSourceDir ?: appInfo.sourceDir ?: continue
            val apkFile = File(sourcePath)
            if (!apkFile.exists() || !apkFile.canRead()) continue
            val apkSize = apkFile.length()
            if (apkSize <= 0L) continue

            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(appInfo.packageName)
            val version = runCatching {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appInfo.packageName, 0).versionName.orEmpty()
            }.getOrDefault("")
            val splitPaths = (appInfo.splitPublicSourceDirs ?: appInfo.splitSourceDirs)
                ?.map { File(it) }
                ?.filter { it.exists() && it.canRead() }
                .orEmpty()
            val hasSplits = splitPaths.isNotEmpty()
            val totalApkSize = apkSize + splitPaths.sumOf { it.length() }

            val safeFileName = SafUriHelper.sanitizeRelativeName(
                when {
                    hasSplits && version.isNotBlank() -> "${label}_v$version.apks"
                    hasSplits -> "$label.apks"
                    version.isNotBlank() -> "${label}_v$version.apk"
                    else -> "$label.apk"
                },
            ).replace(' ', '_')

            val sub = buildString {
                if (version.isNotBlank()) append("v").append(version).append(" · ")
                append(appInfo.packageName)
                if (hasSplits) append(" · split bundle (${splitPaths.size + 1} APKs)")
            }

            result += ShareableItem(
                id = "app:${appInfo.packageName}",
                category = ShareCategory.APPS,
                title = label,
                subtitle = sub,
                sizeBytes = totalApkSize,
                mimeType = if (hasSplits) "application/zip" else "application/vnd.android.package-archive",
                packageName = appInfo.packageName,
                outgoingSpec = OutgoingFileSpec(
                    displayName = safeFileName,
                    sizeBytes = totalApkSize,
                    mimeType = if (hasSplits) "application/zip" else "application/vnd.android.package-archive",
                    prepareBeforeSend = if (hasSplits) {
                        {
                            val bundle = buildSplitApksBundle(appInfo.packageName, apkFile, splitPaths)
                            OutgoingFileSpec(
                                displayName = safeFileName,
                                sizeBytes = bundle.length(),
                                mimeType = "application/zip",
                                openHandle = { LocalReadableHandle(bundle) },
                            )
                        }
                    } else {
                        null
                    },
                    openHandle = {
                        if (hasSplits) {
                            LocalReadableHandle(buildSplitApksBundle(appInfo.packageName, apkFile, splitPaths))
                        } else {
                            LocalReadableHandle(apkFile)
                        }
                    },
                ),
            )
        }
        return result.sortedBy { it.title.lowercase(Locale.US) }
    }

    fun loadPhotos(limit: Int = 300): List<ShareableItem> {
        val items = ArrayList<ShareableItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val bucketCol = c.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)

                while (c.moveToNext() && items.size < limit) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "image_$id.jpg"
                    val size = c.getLong(sizeCol)
                    if (size <= 0L) continue
                    val mime = c.getString(mimeCol) ?: "image/*"
                    val folder = if (bucketCol >= 0) c.getString(bucketCol).orEmpty() else ""
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

                    items += ShareableItem(
                        id = "photo:$id",
                        category = ShareCategory.PHOTOS,
                        title = name,
                        subtitle = folder.ifBlank { "Photo" },
                        sizeBytes = size,
                        mimeType = mime,
                        contentUri = uri,
                        outgoingSpec = buildSafSpec(uri, name, size, mime),
                    )
                }
            }
        }
        return items
    }

    fun loadVideos(limit: Int = 200): List<ShareableItem> {
        val items = ArrayList<ShareableItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DURATION,
        )
        runCatching {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
                val durCol = c.getColumnIndex(MediaStore.Video.Media.DURATION)

                while (c.moveToNext() && items.size < limit) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "video_$id.mp4"
                    val size = c.getLong(sizeCol)
                    if (size <= 0L) continue
                    val mime = c.getString(mimeCol) ?: "video/*"
                    val durMs = if (durCol >= 0) c.getLong(durCol) else 0L
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)

                    items += ShareableItem(
                        id = "video:$id",
                        category = ShareCategory.VIDEOS,
                        title = name,
                        subtitle = formatMediaDuration(durMs),
                        sizeBytes = size,
                        mimeType = mime,
                        contentUri = uri,
                        outgoingSpec = buildSafSpec(uri, name, size, mime),
                    )
                }
            }
        }
        return items
    }

    fun loadAudio(limit: Int = 300): List<ShareableItem> {
        val items = ArrayList<ShareableItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
        )
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndex(MediaStore.Audio.Media.DURATION)

                while (c.moveToNext() && items.size < limit) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "audio_$id.mp3"
                    val size = c.getLong(sizeCol)
                    if (size <= 0L) continue
                    val mime = c.getString(mimeCol) ?: "audio/*"
                    val artist = if (artistCol >= 0) c.getString(artistCol).orEmpty() else ""
                    val durMs = if (durCol >= 0) c.getLong(durCol) else 0L
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

                    val sub = buildString {
                        if (artist.isNotBlank() && artist != "<unknown>") append(artist).append(" · ")
                        append(formatMediaDuration(durMs))
                    }
                    items += ShareableItem(
                        id = "audio:$id",
                        category = ShareCategory.AUDIO,
                        title = name,
                        subtitle = sub,
                        sizeBytes = size,
                        mimeType = mime,
                        contentUri = uri,
                        outgoingSpec = buildSafSpec(uri, name, size, mime),
                    )
                }
            }
        }
        return items
    }

    fun loadDocuments(limit: Int = 200): List<ShareableItem> {
        val items = ArrayList<ShareableItem>()
        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
        )
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_NONE} AND ${MediaStore.Files.FileColumns.SIZE} > 0"
        runCatching {
            resolver.query(
                filesUri,
                projection,
                selection,
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)

                while (c.moveToNext() && items.size < limit) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: continue
                    val size = c.getLong(sizeCol)
                    if (size <= 0L) continue
                    val mime = c.getString(mimeCol) ?: "application/octet-stream"
                    val uri = ContentUris.withAppendedId(filesUri, id)
                    val ext = name.substringAfterLast('.', "").uppercase(Locale.US)

                    items += ShareableItem(
                        id = "file:$id",
                        category = ShareCategory.FILES,
                        title = name,
                        subtitle = if (ext.isNotBlank()) "$ext document" else "File",
                        sizeBytes = size,
                        mimeType = mime,
                        contentUri = uri,
                        outgoingSpec = buildSafSpec(uri, name, size, mime),
                    )
                }
            }
        }
        return items
    }

    fun loadAppIcon(packageName: String): Bitmap? {
        iconCache.get(packageName)?.let { return it }
        return runCatching {
            val drawable = pm.getApplicationIcon(packageName)
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, 96, 96, true)
            } else {
                Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).also { canvasBmp ->
                    val canvas = Canvas(canvasBmp)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            iconCache.put(packageName, bmp)
            bmp
        }.getOrNull()
    }

    fun loadMediaThumbnail(uri: Uri): Bitmap? {
        val key = uri.toString()
        thumbCache.get(key)?.let { return it }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.loadThumbnail(uri, Size(128, 128), null).also {
                    thumbCache.put(key, it)
                }
            } else {
                null
            }
        }.getOrNull()
    }

    private fun buildSafSpec(uri: Uri, name: String, size: Long, mime: String): OutgoingFileSpec =
        OutgoingFileSpec(
            displayName = SafUriHelper.sanitizeRelativeName(name),
            sizeBytes = size,
            mimeType = mime,
            openHandle = {
                val pfd = resolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Unable to open media URI: $uri")
                SafReadableHandle(pfd, size)
            },
        )

    private val apksBundleLock = Any()

    /**
     * Packages `base.apk` + all split APKs into a standard ZIP-stored `.apks` bundle in `cacheDir/drop-apks`
     * on demand (ONLY when the user actually sends that app — never during app-list browsing).
     */
    private fun buildSplitApksBundle(packageKey: String, baseApk: File, splits: List<File>): File = synchronized(apksBundleLock) {
        val bundleDir = File(context.cacheDir, "drop-apks").apply { mkdirs() }
        val safeKey = SafeFileNaming.sanitizeFileName(packageKey)
        val outFile = File(bundleDir, "$safeKey.apks")
        val latestMod = maxOf(baseApk.lastModified(), splits.maxOfOrNull { it.lastModified() } ?: 0L)
        if (outFile.isFile && outFile.length() > 0L && outFile.lastModified() >= latestMod) {
            return@synchronized outFile
        }
        val tmp = File.createTempFile("drop_apks_", ".tmp", bundleDir)
        try {
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp), 128 * 1024)).use { zos ->
                zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                val allApks = listOf("base.apk" to baseApk) + splits.mapIndexed { i, f ->
                    val name = f.name.takeIf { it.endsWith(".apk", ignoreCase = true) } ?: "split_$i.apk"
                    name to f
                }
                val buf = ByteArray(128 * 1024)
                for ((entryName, apk) in allApks) {
                    zos.putNextEntry(java.util.zip.ZipEntry(entryName))
                    java.io.FileInputStream(apk).use { fis ->
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            zos.write(buf, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
            outFile
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun formatMediaDuration(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", mins, secs)
    }
}
