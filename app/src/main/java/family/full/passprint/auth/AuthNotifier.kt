package family.full.passprint.auth

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import family.full.passprint.R
import family.full.passprint.ui.MainActivity

/** Posts and clears deduplicated notifications when an OIDC refresh token expires or is revoked. */
class AuthNotifier(private val context: Context) {
    fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_auth_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notification_channel_auth_description)
        }
        manager.createNotificationChannel(channel)
    }

    fun notifySessionExpired() {
        ensureChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_SESSION_EXPIRED, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_EXPIRED,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_print)
            .setContentTitle(context.getString(R.string.notification_auth_expired_title))
            .setContentText(context.getString(R.string.notification_auth_expired_text))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_EXPIRED, notification)
        } catch (_: SecurityException) {
            // Ignored if notification permission was revoked between check and post.
        }
    }

    fun cancelExpiredNotification() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_EXPIRED)
    }

    companion object {
        const val CHANNEL_ID: String = "auth_expired"
        const val NOTIFICATION_ID_EXPIRED: Int = 1001
        private const val REQUEST_CODE_EXPIRED: Int = 1001
    }
}
