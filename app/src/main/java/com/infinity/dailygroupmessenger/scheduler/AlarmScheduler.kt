package com.infinity.dailygroupmessenger.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.receiver.DailyAlarmReceiver
import com.infinity.dailygroupmessenger.ui.MainActivity
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class AlarmScheduler(private val context: Context) {

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val store = ConfigStore(appContext)
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun canScheduleExactAlarms(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
    }

    fun scheduleAll(forceRepick: Boolean = false) {
        val cfg = store.loadConfig()
        val states = store.loadStates()
        val now = ZonedDateTime.now(ZoneId.systemDefault())

        for (acc in cfg.accounts) {
            if (cfg.paused || !acc.enabled || !acc.authorized) {
                cancelForAccount(acc.id)
                if (cfg.paused) {
                    store.updateState(acc.id) { it.copy(plannedDay = null, plannedEpochMs = null) }
                }
                continue
            }
            val startStr = acc.windowStartOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: cfg.windowStart
            val endStr = acc.windowEndOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: cfg.windowEnd
            if (!ScheduleCalculator.isValidTime(startStr) || !ScheduleCalculator.isValidTime(endStr)) {
                store.appendLog(acc.name, "Invalid timeframe ($startStr–$endStr).", "ERROR")
                continue
            }

            val prev = states[acc.id]
            val planned = ScheduleCalculator.resolveNextRun(
                now = now,
                windowStart = startStr,
                windowEnd = endStr,
                lastSentDay = prev?.lastSentDay,
                savedPlannedEpochMs = if (forceRepick) null else prev?.plannedEpochMs
            )
            store.updateState(acc.id) {
                it.copy(plannedDay = planned.runDay, plannedEpochMs = planned.epochMs, retryCount = 0)
            }
            setAlarm(acc, planned.runDay, planned.epochMs)
            store.appendLog(acc.name, "Scheduled for ${pretty(planned.epochMs)}")
        }
    }

    fun scheduleNextForAccount(accountId: String) {
        val cfg = store.loadConfig()
        val acc = cfg.accounts.firstOrNull { it.id == accountId } ?: return
        if (cfg.paused || !acc.enabled || !acc.authorized) {
            cancelForAccount(accountId)
            return
        }
        val startStr = acc.windowStartOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: cfg.windowStart
        val endStr = acc.windowEndOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: cfg.windowEnd
        if (!ScheduleCalculator.isValidTime(startStr) || !ScheduleCalculator.isValidTime(endStr)) return

        val prev = store.loadStates()[accountId]
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val planned = ScheduleCalculator.resolveNextRun(
            now = now,
            windowStart = startStr,
            windowEnd = endStr,
            lastSentDay = prev?.lastSentDay,
            savedPlannedEpochMs = null
        )
        store.updateState(accountId) {
            it.copy(plannedDay = planned.runDay, plannedEpochMs = planned.epochMs)
        }
        setAlarm(acc, planned.runDay, planned.epochMs)
        store.appendLog(acc.name, "Next run scheduled for ${pretty(planned.epochMs)}")
    }

    /** Re-arms the alarm for the SAME day at [atMillis] (used to retry a failed run). */
    fun scheduleRetry(accountId: String, runDay: String, atMillis: Long) {
        val cfg = store.loadConfig()
        val acc = cfg.accounts.firstOrNull { it.id == accountId } ?: return
        if (cfg.paused || !acc.enabled || !acc.authorized) {
            cancelForAccount(accountId)
            return
        }
        store.updateState(accountId) { it.copy(plannedDay = runDay, plannedEpochMs = atMillis) }
        setAlarm(acc, runDay, atMillis)
    }

    fun cancelForAccount(accountId: String) {
        val pi = buildPendingIntent(accountId, runDay = "")
        alarmManager.cancel(pi)
        pi.cancel()
    }

    private fun pretty(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(fmt)

    private fun setAlarm(acc: AccountConfig, runDay: String, triggerAtMillis: Long) {
        val pi = buildPendingIntent(acc.id, runDay)
        if (canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        } else {
            // Inexact alarms are NOT exempt from the Android 12+ background foreground-service-start
            // restriction, so the receiver could crash when it fires. An alarm-clock alarm is exempt and
            // needs no special permission (it shows the alarm icon in the status bar until it fires).
            val showIntent = PendingIntent.getActivity(
                appContext,
                SHOW_REQUEST_CODE,
                Intent(appContext, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent), pi)
        }
    }

    private fun buildPendingIntent(accountId: String, runDay: String): PendingIntent {
        val intent = Intent(appContext, DailyAlarmReceiver::class.java).apply {
            action = DailyAlarmReceiver.ACTION_SEND_DAILY
            putExtra(DailyAlarmReceiver.EXTRA_ACCOUNT_ID, accountId)
            putExtra(DailyAlarmReceiver.EXTRA_RUN_DAY, runDay)
        }
        val reqCode = accountId.hashCode() and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            appContext,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private companion object {
        const val SHOW_REQUEST_CODE = 0x5148
    }
}
