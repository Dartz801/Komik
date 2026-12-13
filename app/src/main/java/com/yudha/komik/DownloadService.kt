package com.yudha.komik

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Menjaga unduhan tetap berjalan di latar belakang (aplikasi ditutup / layar mati),
 * dengan notifikasi berisi garis progres persen dan tombol Hentikan.
 */
class DownloadService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val listener: () -> Unit = { refresh() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nhentai:unduhan").apply {
            setReferenceCounted(false)
            acquire(3 * 60 * 60 * 1000L) // maks 3 jam
        }
        Downloads.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Downloads.stopAll()
        }
        val n = build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
        refresh()
        return START_NOT_STICKY
    }

    private fun build(): android.app.Notification {
        val active = Downloads.activeIds()
        val first = active.firstOrNull()
        val title = first?.let { Downloads.item(it)?.title } ?: "Menyiapkan unduhan"
        val st = first?.let { Downloads.status(it) }
        val more = if (active.size > 1) " (+${active.size - 1} lainnya)" else ""
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra("tab", 3),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title + more)
            .setContentText(st?.text ?: "Mengunduh…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "Hentikan", stop)
        if (st != null && (st.percent > 0 || st.totalBytes > 0)) b.setProgress(100, st.percent, false)
        else b.setProgress(100, 0, true)
        return b.build()
    }

    private var lastUpdate = 0L

    private fun refresh() {
        if (Downloads.activeIds().isEmpty()) {
            finishAll()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastUpdate < 700) return // jangan terlalu sering memperbarui notifikasi
        lastUpdate = now
        if (canNotify(this)) NotificationManagerCompat.from(this).notify(NOTIF_ID, build())
    }

    private fun finishAll() {
        Downloads.removeListener(listener)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (canNotify(this)) {
            val n = NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle("Unduhan selesai")
                .setContentText("Buka tab Unduhan untuk membaca offline.")
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        this, 2, Intent(this, MainActivity::class.java).putExtra("tab", 3),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
            NotificationManagerCompat.from(this).notify(NOTIF_DONE, n)
        }
        stopSelf()
    }

    override fun onDestroy() {
        Downloads.removeListener(listener)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "unduhan"
        private const val NOTIF_ID = 41
        private const val NOTIF_DONE = 42
        private const val ACTION_STOP = "stop"

        private fun createChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(CHANNEL, "Unduhan", NotificationManager.IMPORTANCE_LOW)
                ch.description = "Progres unduhan galeri"
                ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
            }
        }

        private fun canNotify(ctx: Context) =
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        /** Minta izin notifikasi (Android 13+) supaya garis progres terlihat di notifikasi. */
        fun askPermission(activity: Activity) {
            if (Build.VERSION.SDK_INT >= 33 && !canNotify(activity)) {
                ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
            }
        }

        /** Jalankan service latar belakang (dipanggil saat unduhan dimulai). */
        fun ensureStarted(ctx: Context) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) }
        }
    }
}
