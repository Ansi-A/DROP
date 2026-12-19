package dev.drop.app.ui

import java.util.Locale

object Formatters {

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var idx = 0
        while (value >= 1024.0 && idx < units.lastIndex) {
            value /= 1024.0
            idx++
        }
        return if (idx == 0) {
            "$bytes B"
        } else {
            String.format(Locale.US, "%.2f %s", value, units[idx])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val mbPerSec = bytesPerSec.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB/s", mbPerSec)
    }

    fun formatDuration(elapsedMs: Long): String {
        val secs = (elapsedMs / 1000L).coerceAtLeast(0L)
        return when {
            secs < 60L -> "${secs}s"
            secs < 3600L -> "${secs / 60L}m ${secs % 60L}s"
            else -> "${secs / 3600L}h ${(secs % 3600L) / 60L}m"
        }
    }
}
