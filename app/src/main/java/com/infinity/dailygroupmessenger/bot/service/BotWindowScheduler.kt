package com.infinity.dailygroupmessenger.bot.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.data.window
import com.infinity.dailygroupmessenger.bot.data.windowAllows
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import com.infinity.dailygroupmessenger.ui.MainActivity
import java.time.ZonedDateTime

/**
 * Starts and stops bots at the edges of their daily run windows. One alarm is kept for the nearest
 * window start/end among enabled bots; when it fires [apply] re-syncs every windowed bot and arms the next.
 *
 * A bot started by hand outside its window keeps running until the next window edge fires.
 */
object BotWindowScheduler {
    const val ACTION = "com.infinity.dailygroupmessenger.bot.ACTION_RUN_WINDOW"
    private const val REQUEST_CODE = 43041
    private const val SHOW_REQUEST_CODE = 43042

    /** Arms (or cancels) the alarm for the next window edge. Safe to call often. */
    fun reschedule(context: Context, now: ZonedDateTime = ZonedDateTime.now()) {
        val appContext = context.applicationContext
        val next = BotStore(appContext).loadBots()
            .filter { it.enabled }
            .mapNotNull { it.window?.nextBoundaryMs(now) }
            .minOrNull()
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(appContext)
        if (next == null) {
            am.cancel(pi)
            return
        }
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (canExact) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pi)
                return
            } catch (_: SecurityException) {
                // Permission revoked between the check and the call: use the alarm-clock fallback.
            }
        }
        // Inexact alarms cannot start a foreground service from the background on Android 12+;
        // alarm-clock alarms are exempt (they show the alarm icon until they fire).
        val show = PendingIntent.getActivity(
            appContext, SHOW_REQUEST_CODE, Intent(appContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setAlarmClock(AlarmManager.AlarmClockInfo(next, show), pi)
    }

    /** Starts windowed bots that are inside their window and stops those outside, then re-arms. */
    fun apply(context: Context, now: ZonedDateTime = ZonedDateTime.now()) {
        val appContext = context.applicationContext
        val windowed = BotStore(appContext).loadBots().filter { it.enabled && it.window != null }
        val (due, outside) = windowed.partition { it.windowAllows(now) }
        outside.forEach { BotManager.stop(it.id) }
        if (due.isNotEmpty()) {
            BotHostService.start(appContext, due.map { it.id })
            due.forEach { BotManager.start(appContext, it) }
        }
        reschedule(appContext, now)
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, BotWindowReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
