package com.infinity.dailygroupmessenger.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.infinity.dailygroupmessenger.ui.MainActivity

/** Heads-up notifications for bots that stopped for good (fatal error or too many crashes). */
object BotAlerts {
    const val CHANNEL_ID = "bot_alerts"

    fun message(botName: String, reason: String?): String {
        val name = botName.ifBlank { "A bot" }
        val why = reason?.takeIf { it.isNotBlank() }?.take(160)
        return if (why != null) "$name stopped: $why" else "$name stopped and will not restart on its own."
    }

    fun notifyStopped(context: Context, botId: String, botName: String, reason: String?) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Bot alerts", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val open = PendingIntent.getActivity(
                context,
                botId.hashCode(),
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val text = message(botName, reason)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Bot stopped")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                @Suppress("MissingPermission")
                NotificationManagerCompat.from(context).notify(ALERT_ID_BASE + (botId.hashCode() and 0xFFFF), notification)
            }
        }
    }

    private const val ALERT_ID_BASE = 7_000_000
}
