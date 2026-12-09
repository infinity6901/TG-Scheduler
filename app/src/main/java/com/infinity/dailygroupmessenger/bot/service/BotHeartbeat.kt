package com.infinity.dailygroupmessenger.bot.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import com.infinity.dailygroupmessenger.bot.data.HeartbeatMode

/**
 * Schedules the Doze keep-alive alarm for [BotHeartbeatReceiver]. Uses an elapsed-realtime base so
 * wall-clock changes cannot push the next heartbeat far into the future.
 *
 * Note: while the device is in deep Doze, Android rate-limits `*AndroidWhileIdle` alarms to roughly
 * one per 9 minutes per app, so a 5-minute setting may fire less often than that overnight.
 */
object BotHeartbeat {
    const val ACTION = "com.infinity.dailygroupmessenger.bot.ACTION_HEARTBEAT"
    private const val REQUEST_CODE = 43031

    /** Returns true when an exact alarm was scheduled, false for inexact fallback or when [mode] is OFF. */
    fun schedule(context: Context, mode: HeartbeatMode): Boolean {
        val triggerAt = mode.triggerAt(SystemClock.elapsedRealtime())
        if (triggerAt == null) {
            cancel(context)
            return false
        }
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (canExact) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                return true
            } catch (_: SecurityException) {
                // Permission revoked between the check and the call: fall through to inexact.
            }
        }
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        return false
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, BotHeartbeatReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}
