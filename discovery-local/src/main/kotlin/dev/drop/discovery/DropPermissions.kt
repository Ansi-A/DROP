package dev.drop.discovery

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * SDK-gated runtime permissions for local peer discovery (Wi-Fi Aware / Wi-Fi Direct / LAN)
 * and foreground service notifications.
 */
object DropPermissions {

    const val PERM_NEARBY_WIFI_DEVICES = "android.permission.NEARBY_WIFI_DEVICES"
    const val PERM_ACCESS_FINE_LOCATION = Manifest.permission.ACCESS_FINE_LOCATION
    const val PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    const val PERM_READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val PERM_READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val PERM_READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
    const val PERM_READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    const val PERM_READ_EXTERNAL_STORAGE = Manifest.permission.READ_EXTERNAL_STORAGE
    const val PERM_WRITE_EXTERNAL_STORAGE = Manifest.permission.WRITE_EXTERNAL_STORAGE
    const val PERM_BLUETOOTH_ADVERTISE = "android.permission.BLUETOOTH_ADVERTISE"
    const val PERM_BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    const val PERM_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"

    /**
     * Returns the runtime permissions needed for Wi-Fi Aware and Wi-Fi Direct discovery
     * at the given Android API level.
     *
     * - API 33+ (Android 13+): NEARBY_WIFI_DEVICES (neverForLocation, no location permission needed)
     * - API 26..32 (Android 8.0–12L): ACCESS_FINE_LOCATION
     */
    fun requiredDiscoveryPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(PERM_NEARBY_WIFI_DEVICES)
        } else {
            listOf(PERM_ACCESS_FINE_LOCATION)
        }

    /**
     * Returns notification permission required for ForegroundService progress notifications.
     */
    fun requiredNotificationPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(PERM_POST_NOTIFICATIONS)
        } else {
            emptyList()
        }

    fun requiredMediaPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        when {
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> listOf(
                PERM_READ_MEDIA_IMAGES,
                PERM_READ_MEDIA_VIDEO,
                PERM_READ_MEDIA_AUDIO,
                PERM_READ_MEDIA_VISUAL_USER_SELECTED,
            )
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> listOf(
                PERM_READ_MEDIA_IMAGES,
                PERM_READ_MEDIA_VIDEO,
                PERM_READ_MEDIA_AUDIO,
            )
            sdkInt <= Build.VERSION_CODES.P -> listOf(
                PERM_READ_EXTERNAL_STORAGE,
                PERM_WRITE_EXTERNAL_STORAGE,
            )
            else -> listOf(PERM_READ_EXTERNAL_STORAGE)
        }

    fun requiredBlePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(PERM_BLUETOOTH_ADVERTISE, PERM_BLUETOOTH_SCAN, PERM_BLUETOOTH_CONNECT)
        } else {
            emptyList()
        }

    fun requiredRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        requiredDiscoveryPermissions(sdkInt) +
            requiredBlePermissions(sdkInt) +
            requiredNotificationPermissions(sdkInt) +
            requiredMediaPermissions(sdkInt)

    fun hasBlePermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = requiredBlePermissions(sdkInt).all { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun hasMediaPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = requiredMediaPermissions(sdkInt).any { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    /** True on Android 14+ (API 34+) when user granted partial photo/video selection instead of full gallery access. */
    fun hasPartialMediaAccess(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val hasVisualSelected = ContextCompat.checkSelfPermission(
            context,
            PERM_READ_MEDIA_VISUAL_USER_SELECTED,
        ) == PackageManager.PERMISSION_GRANTED
        val hasFullImages = ContextCompat.checkSelfPermission(
            context,
            PERM_READ_MEDIA_IMAGES,
        ) == PackageManager.PERMISSION_GRANTED
        val hasFullVideos = ContextCompat.checkSelfPermission(
            context,
            PERM_READ_MEDIA_VIDEO,
        ) == PackageManager.PERMISSION_GRANTED
        return hasVisualSelected && !(hasFullImages && hasFullVideos)
    }

    fun hasDiscoveryPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = requiredDiscoveryPermissions(sdkInt).all { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }
}
