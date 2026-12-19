package app.gstreminder.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo
import app.gstreminder.R
import app.gstreminder.ui.MainActivity

/** Notifications for background sending: an ongoing progress notification and alerts when it stops. */
object Notifier {
    private const val CH_PROGRESS = "sending"
    private const val CH_ALERTS = "alerts"
    private const val CH_INFO = "info"
    const val ID_PROGRESS = 1001
    private const val ID_ALERT = 1002

    fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Sending progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, "Sending stopped / problems", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(NotificationChannel(CH_INFO, "Sending finished", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun progressNotification(context: Context, sent: Int, current: String?): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle("Sending GST reminders – $sent sent")
            .setContentText(current?.let { "Now: $it" } ?: "Starting…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(openApp(context))
            .build()
    }

    /** Keeps the sending job in the foreground so the phone doesn't stop it after a few minutes. */
    fun foregroundInfo(context: Context, sent: Int, current: String?): ForegroundInfo {
        val n = progressNotification(context, sent, current)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(ID_PROGRESS, n)
    }

    /** [problem] = sending stopped or is blocked (high priority); otherwise a normal "finished" notice. */
    fun alert(context: Context, title: String, text: String, problem: Boolean) {
        if (!canNotify(context)) return
        ensureChannels(context)
        val n = NotificationCompat.Builder(context, if (problem) CH_ALERTS else CH_INFO)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(if (problem) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()
        runCatching { context.getSystemService(NotificationManager::class.java).notify(ID_ALERT, n) }
    }
}
