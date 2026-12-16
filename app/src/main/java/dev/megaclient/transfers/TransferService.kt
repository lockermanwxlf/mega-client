package dev.megaclient.transfers

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.megaclient.MainActivity
import dev.megaclient.MegaClientApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while batches are active and shows aggregate progress. It reads the
 * engine's sampled snapshot, so notification updates never depend on per-file callbacks.
 */
class TransferService : LifecycleService() {

    /** Whether a private download has shown in the notification since the service started. */
    @Volatile private var showedPrivate = false

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(TransfersSnapshot()),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        val engine = (application as MegaClientApp).graph.transfers
        val manager = getSystemService(NotificationManager::class.java)
        lifecycleScope.launch {
            engine.snapshot.collectLatest { snapshot ->
                if (snapshot.activeBatches == 0) {
                    val finishedPrivate = showedPrivate
                    if (finishedPrivate) manager.notify(NOTIFICATION_ID, finishedNotification())
                    delay(IDLE_STOP_DELAY_MS)
                    // A private download's "Finished" stays after the service stops; it is
                    // replaced by the next transfer's notification.
                    ServiceCompat.stopForeground(
                        this@TransferService,
                        if (finishedPrivate) ServiceCompat.STOP_FOREGROUND_DETACH else ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                    stopSelf()
                }
            }
        }
        lifecycleScope.launch {
            while (true) {
                val snapshot = engine.snapshot.value
                if (snapshot.activeBatches > 0) manager.notify(NOTIFICATION_ID, buildNotification(snapshot))
                delay(NOTIFY_INTERVAL_MS)
            }
        }
    }

    private fun buildNotification(snapshot: TransfersSnapshot): Notification {
        val running = snapshot.batches.filter { !it.phase.isFinished }
        val totalFiles = running.sumOf { it.totalFiles }
        val doneFiles = running.sumOf { it.doneFiles }
        val totalBytes = running.sumOf { it.totalBytes }
        val doneBytes = running.sumOf { it.doneBytes }
        val speed = running.sumOf { it.bytesPerSecond }

        val progress = if (totalBytes > 0) (doneBytes * 1000 / totalBytes).toInt() else 0
        // Private downloads show only that something is downloading and how fast: no names,
        // counts or progress. The app has the rest.
        val private = running.any { it.isPrivate }
        if (private) showedPrivate = true
        val title = when {
            running.isEmpty() -> "Transfers"
            private -> if (snapshot.paused) "Paused" else "Downloading..."
            snapshot.paused -> "Transfers paused"
            running.size == 1 -> running[0].title
            else -> "${running.size} transfers"
        }
        val text = when {
            private -> "${Formatter.formatShortFileSize(this, speed)}/s"
            totalFiles > 0 -> "$doneFiles / $totalFiles files · ${Formatter.formatShortFileSize(this, speed)}/s"
            else -> running.firstOrNull()?.detail ?: "Preparing"
        }
        val openApp = openAppIntent()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp)
            .apply { if (!private) setProgress(1000, progress, totalBytes == 0L) }
            .build()
    }

    /** Left in place of a private download's notification once everything has finished. */
    private fun finishedNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Finished")
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        private const val TAG = "TransferService"
        private const val CHANNEL_ID = "transfers"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFY_INTERVAL_MS = 1000L
        private const val IDLE_STOP_DELAY_MS = 3000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
            }.onFailure {
                // Starting a foreground service from the background is restricted; transfers still
                // run while the app is open, and the service starts next time it is.
                Log.w(TAG, "Could not start transfer service", it)
            }
        }

        fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Transfers", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
    }
}
