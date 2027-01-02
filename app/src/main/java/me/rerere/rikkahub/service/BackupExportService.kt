package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.sync.LocalBackupExport
import me.rerere.rikkahub.utils.NotificationConfig
import me.rerere.rikkahub.utils.NotificationUtil
import org.koin.android.ext.android.inject

class BackupExportService : Service() {
    companion object {
        internal const val NOTIFICATION_ID = 2003
        private const val CHANNEL_ID = "backup_export"
    }

    private val exporter: LocalBackupExport by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var exportJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (exportJob?.isActive == true) return START_NOT_STICKY
        val target = intent?.data
        if (target == null) {
            exporter.fail(IllegalArgumentException("Missing export destination"))
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                },
            )
        } catch (error: Exception) {
            exporter.fail(error)
            finishExport()
            return START_NOT_STICKY
        }
        exportJob = scope.launch {
            try {
                exporter.export(target)
            } finally {
                finishExport()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        exportJob?.cancel(CancellationException("Backup export foreground service timed out"))
        finishExport()
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun finishExport() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): android.app.Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.backup_page_local_backup_export))
                .setVibrationEnabled(false)
                .build(),
        )
        val openApp = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationUtil.buildNotification(
            this,
            CHANNEL_ID,
            NotificationConfig().apply {
                title = getString(R.string.backup_page_local_backup_export)
                content = getString(R.string.backup_page_exporting)
                ongoing = true
                onlyAlertOnce = true
                category = NotificationCompat.CATEGORY_PROGRESS
                contentIntent = openApp
            },
        ).setProgress(0, 0, true).build()
    }
}
