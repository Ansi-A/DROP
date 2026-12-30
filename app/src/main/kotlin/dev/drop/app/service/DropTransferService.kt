package dev.drop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Lightweight ForegroundService (`dataSync`) that keeps active transfers alive when the screen
 * locks or the user switches apps, with zero background polling when idle.
 */
class DropTransferService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                foregroundStarted = false
                isServiceRunning = false
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE -> {
                acquireOrRenewLocks()
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "DROP Transfer"
                val subtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: "Transferring…"
                val percent = intent.getIntExtra(EXTRA_PERCENT, 0).coerceIn(0, 100)
                val notification = buildNotification(title, subtitle, percent)
                if (!foregroundStarted) {
                    val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    } else {
                        0
                    }
                    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
                    foregroundStarted = true
                    isServiceRunning = true
                } else {
                    getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 (API 35) enforces a 6-hour rolling timeout on dataSync foreground services. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        foregroundStarted = false
        isServiceRunning = false
        releaseLocks()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        foregroundStarted = false
        isServiceRunning = false
        releaseLocks()
        super.onDestroy()
    }

    /** Acquires or renews WakeLock (15 min rolling window) so long multi-GB transfers never time out. */
    private fun acquireOrRenewLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "drop:transfer")?.apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(15 * 60 * 1000L)
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "drop:wifi")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DROP File Transfers",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active offline file transfer progress"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, subtitle: String, percent: Int): Notification {
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = openIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, percent == 0)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "drop_transfer_channel"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_UPDATE = "dev.drop.app.action.UPDATE_TRANSFER"
        const val ACTION_STOP = "dev.drop.app.action.STOP_TRANSFER"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_PERCENT = "percent"

        @Volatile
        private var isServiceRunning = false

        fun updateProgress(context: Context, title: String, subtitle: String, percent: Int) {
            // If already running in foreground, update notification directly without re-calling startForegroundService()
            if (isServiceRunning) {
                val mgr = context.getSystemService(NotificationManager::class.java)
                if (mgr != null) {
                    val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_download)
                        .setContentTitle(title)
                        .setContentText(subtitle)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setProgress(100, percent.coerceIn(0, 100), percent == 0)
                        .build()
                    runCatching { mgr.notify(NOTIFICATION_ID, notification) }
                    return
                }
            }
            val intent = Intent(context, DropTransferService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
                putExtra(EXTRA_PERCENT, percent)
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Throwable) {
                android.util.Log.w("DropTransferService", "Foreground service start blocked by OS: ${e.message}")
            }
        }

        fun stop(context: Context) {
            isServiceRunning = false
            val intent = Intent(context, DropTransferService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.stopService(intent) }
        }
    }
}
