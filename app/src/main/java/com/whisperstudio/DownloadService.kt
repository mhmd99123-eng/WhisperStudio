package com.whisperstudio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/** Keeps model downloads running with the screen off or the app in the background.
 * The downloads themselves live in [Models]; this service only holds the process
 * in the foreground, keeps CPU and Wi-Fi awake, and shows progress. */
@OptIn(kotlinx.coroutines.FlowPreview::class)
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_CANCEL = "com.whisperstudio.CANCEL_DOWNLOADS"
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var watching = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Models.cancelAll()
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "تنزيل النماذج", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(NOTIFICATION_ID, notification("تنزيل النموذج", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: RuntimeException) {
            // Not allowed right now (e.g. started from the background); downloads still run while the app is open.
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperStudio:download")
                .apply { setReferenceCounted(false); acquire(3 * 60 * 60 * 1000L) }
            wifiLock = runCatching { highPerformanceWifiLock() }.getOrNull()
        }
        if (!watching) {
            watching = true
            scope.launch {
                Models.transfers.sample(1000).collect { map ->
                    val busy = map.entries.filter { it.value.busy }
                    if (busy.isEmpty()) { stopSelf(); return@collect }
                    val (name, t) = busy.first()
                    val title = Models.label(name) + if (busy.size > 1) " (+${busy.size - 1})" else ""
                    if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                        manager.notify(NOTIFICATION_ID, notification("$title · ${t.message}", (t.progress * 100).toInt()))
                    }
                }
            }
        }
        if (!Models.anyBusy()) stopSelf()
        return START_NOT_STICKY
    }

    // Keeps Wi-Fi from dropping to power-save with the screen off.
    @Suppress("DEPRECATION")
    private fun highPerformanceWifiLock(): WifiManager.WifiLock =
        (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WhisperStudio:download")
            .apply { setReferenceCounted(false); acquire() }

    private fun notification(text: String, progress: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 3, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("WhisperStudio · تنزيل")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress <= 0)
            .addAction(0, "إلغاء", cancel)
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 daily data-sync limit: stop cleanly; partial files are kept for resuming.
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock = null; wifiLock = null
        super.onDestroy()
    }
}
