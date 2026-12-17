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
import com.infinity.dailygroupmessenger.bot.data.window
import com.infinity.dailygroupmessenger.bot.data.windowAllows
import com.infinity.dailygroupmessenger.bot.service.BotWindowScheduler
import com.infinity.dailygroupmessenger.bot.service.BotHostService
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in VALID_ACTIONS) return

        // Rescheduling and reading the bot config touch files, so keep them off the main thread.
        val pending = goAsync()
        val appContext = context.applicationContext
        // Only a real boot may (try to) start the host. Time/timezone changes and app updates are
        // background contexts where the start is refused and would just spam the resume notification.
        val isBoot = intent.action == Intent.ACTION_BOOT_COMPLETED
        Thread {
            try {
                AlarmScheduler(appContext).scheduleAll(forceRepick = false)
                BotWindowScheduler.reschedule(appContext)
            } finally {
                try {
                    if (isBoot) maybeStartBotHost(appContext)
                } finally {
                    pending.finish()
                }
            }
        }.start()
    }

    private fun maybeStartBotHost(context: Context) {
        // A bot with a run window starts at boot only inside its window; others follow auto-start.
        val bots = BotStore(context).loadBots().filter {
            it.enabled && (if (it.window != null) it.windowAllows() else it.autoStartOnBoot)
        }
        if (bots.isEmpty()) return
        val ids = bots.map { it.id }
        if (!BotHostService.start(context, ids)) {
            // Android 15+ BOOT_COMPLETED foreground-service-start restriction: post a tap-to-resume
            // notification so the user can start the bot host with one tap.
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel("bot_boot_resume_channel", "Bot Host", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(channel)
            // Tapping a notification is a user interaction, so it may start the foreground service directly.
            val pi = PendingIntent.getForegroundService(
                context,
                43022,
                Intent(context, BotHostService::class.java).setAction(BotHostService.ACTION_START)
                    .putExtra(BotHostService.EXTRA_BOT_IDS, ids.toTypedArray()),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, "bot_boot_resume_channel")
                .setContentTitle("Bot Host")
                .setContentText("Tap to resume ${bots.size} auto-start ${if (bots.size == 1) "bot" else "bots"} after reboot")
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            try {
                nm.notify(43022, n)
            } catch (_: SecurityException) {
                // POST_NOTIFICATIONS denied
            }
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
