package com.infinity.dailygroupmessenger.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.service.BotHostService
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler
import com.infinity.dailygroupmessenger.ui.MainActivity

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in VALID_ACTIONS) return

        maybeStartBotHost(context)

        // Rescheduling reads/writes files, so keep it off the main thread.
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                AlarmScheduler(appContext).scheduleAll(forceRepick = false)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun maybeStartBotHost(context: Context) {
        val bots = BotStore(context).loadBots().filter { it.enabled && it.autoStartOnBoot }
        if (bots.isEmpty()) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, BotHostService::class.java))
        } catch (e: Exception) {
            // Android 15+ BOOT_COMPLETED foreground-service-start restriction: post a tap-to-resume
            // notification so the user can start the bot host with one tap.
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel("bot_boot_resume_channel", "Bot Host", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(channel)
            val pi = PendingIntent.getActivity(
                context,
                43022,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, "bot_boot_resume_channel")
                .setContentTitle("Bot Host")
                .setContentText("Tap to start hosted Telegram bots after reboot")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentIntent(pi)
                .build()
            nm.notify(43022, n)
        }
    }

    private companion object {
        // Sent when the user grants/revokes "Alarms & reminders": re-arm with the right alarm type.
        const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

        val VALID_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_EXACT_ALARM_PERMISSION_CHANGED
        )
    }
}
