package com.infinity.dailygroupmessenger.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.model.AccountState
import com.infinity.dailygroupmessenger.model.AppConfig
import com.infinity.dailygroupmessenger.model.BotConfig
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
        cfg.accounts.forEach { scheduleAccount(it, cfg, states, now, forceRepick) }
        cfg.bots.forEach { scheduleBot(it, cfg.paused, states, now, forceRepick) }
    }

    private fun scheduleAccount(
        account: AccountConfig,
        config: AppConfig,
        states: Map<String, AccountState>,
        now: ZonedDateTime,
        forceRepick: Boolean
    ) {
        if (config.paused || !account.enabled || !account.authorized) {
            cancelForAccount(account.id)
            // Paused, disabled or logged-out: no run is planned, so the UI must not show a stale "next run".
            if (states[account.id]?.plannedEpochMs != null) {
                store.updateState(account.id) { it.copy(plannedDay = null, plannedEpochMs = null) }
            }
            return
        }
        val start = account.windowStartOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: config.windowStart
        val end = account.windowEndOverride?.takeIf { ScheduleCalculator.isValidTime(it) } ?: config.windowEnd
        if (!ScheduleCalculator.isValidTime(start) || !ScheduleCalculator.isValidTime(end)) {
            store.appendLog(account.name, "Invalid timeframe ($start–$end).", "ERROR")
            return
        }
        val planned = ScheduleCalculator.resolveNextRun(
            now = now,
            windowStart = start,
            windowEnd = end,
            lastSentDay = states[account.id]?.lastSentDay,
            savedPlannedEpochMs = if (forceRepick) null else states[account.id]?.plannedEpochMs
        )
        store.updateState(account.id) {
            it.copy(
                plannedDay = planned.runDay,
                plannedEpochMs = planned.epochMs,
                // Same plan re-armed (reboot / time change): keep the retry count so the cap holds.
                retryCount = if (it.plannedDay == planned.runDay && it.plannedEpochMs == planned.epochMs) it.retryCount else 0
            )
        }
        setAlarm(account.id, planned.runDay, planned.epochMs, DailyAlarmReceiver.ACTION_SEND_DAILY, DailyAlarmReceiver.EXTRA_ACCOUNT_ID)
        store.appendLog(account.name, "Scheduled for ${pretty(planned.epochMs)}")
    }

    private fun scheduleBot(
        bot: BotConfig,
        paused: Boolean,
        states: Map<String, AccountState>,
        now: ZonedDateTime,
        forceRepick: Boolean
    ) {
        if (paused || !bot.enabled || bot.token.isBlank() || bot.chatIds.isEmpty()) {
            cancelBot(bot.id)
            if (paused) store.updateState(bot.id) { it.copy(plannedDay = null, plannedEpochMs = null) }
            return
        }
        if (!ScheduleCalculator.isValidTime(bot.windowStart) || !ScheduleCalculator.isValidTime(bot.windowEnd)) {
            store.appendLog(bot.name, "Invalid timeframe (${bot.windowStart}–${bot.windowEnd}).", "ERROR")
            return
        }
        val planned = ScheduleCalculator.resolveNextRun(
            now = now,
            windowStart = bot.windowStart,
            windowEnd = bot.windowEnd,
            lastSentDay = states[bot.id]?.lastSentDay,
            savedPlannedEpochMs = if (forceRepick) null else states[bot.id]?.plannedEpochMs
        )
        store.updateState(bot.id) {
            it.copy(
                plannedDay = planned.runDay,
                plannedEpochMs = planned.epochMs,
                // Same plan re-armed (reboot / time change): keep the retry count so the cap holds.
                retryCount = if (it.plannedDay == planned.runDay && it.plannedEpochMs == planned.epochMs) it.retryCount else 0
            )
        }
        setAlarm(bot.id, planned.runDay, planned.epochMs, DailyAlarmReceiver.ACTION_SEND_DAILY_BOT, DailyAlarmReceiver.EXTRA_BOT_ID)
        store.appendLog(bot.name, "Scheduled for ${pretty(planned.epochMs)}")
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
        setAlarm(acc.id, planned.runDay, planned.epochMs, DailyAlarmReceiver.ACTION_SEND_DAILY, DailyAlarmReceiver.EXTRA_ACCOUNT_ID)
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
        setAlarm(acc.id, runDay, atMillis, DailyAlarmReceiver.ACTION_SEND_DAILY, DailyAlarmReceiver.EXTRA_ACCOUNT_ID)
    }

    /** Schedules a Telegram Bot API bot run (backend host scheduling). */
    fun scheduleBot(botId: String, runDay: String, triggerAtMillis: Long) {
        setAlarm(botId, runDay, triggerAtMillis, DailyAlarmReceiver.ACTION_SEND_DAILY_BOT, DailyAlarmReceiver.EXTRA_BOT_ID)
    }

    fun cancelBot(botId: String) {
        val pi = buildPendingIntent(botId, "", DailyAlarmReceiver.ACTION_SEND_DAILY_BOT, DailyAlarmReceiver.EXTRA_BOT_ID)
        alarmManager.cancel(pi)
        pi.cancel()
    }

    fun scheduleNextBot(botId: String) {
        val cfg = store.loadConfig()
        val bot = cfg.bots.firstOrNull { it.id == botId } ?: return
        if (cfg.paused || !bot.enabled || bot.token.isBlank() || bot.chatIds.isEmpty()) {
            cancelBot(botId)
            return
        }
        val startStr = bot.windowStart
        val endStr = bot.windowEnd
        if (!ScheduleCalculator.isValidTime(startStr) || !ScheduleCalculator.isValidTime(endStr)) {
            store.appendLog(bot.name, "Invalid timeframe ($startStr–$endStr).", "ERROR")
            return
        }
        val prev = store.loadStates()[botId]
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val planned = ScheduleCalculator.resolveNextRun(
            now = now,
            windowStart = startStr,
            windowEnd = endStr,
            lastSentDay = prev?.lastSentDay,
            savedPlannedEpochMs = prev?.plannedEpochMs
        )
        store.updateState(botId) {
            // A reboot / time change re-plans the SAME run: keep its retry count so the cap cannot be bypassed.
            val samePlan = it.plannedDay == planned.runDay && it.plannedEpochMs == planned.epochMs
            it.copy(
                plannedDay = planned.runDay,
                plannedEpochMs = planned.epochMs,
                retryCount = if (samePlan) it.retryCount else 0
            )
        }
        setAlarm(botId, planned.runDay, planned.epochMs, DailyAlarmReceiver.ACTION_SEND_DAILY_BOT, DailyAlarmReceiver.EXTRA_BOT_ID)
        store.appendLog(bot.name, "Next run scheduled for ${pretty(planned.epochMs)}")
    }

    fun scheduleRetryBot(botId: String, runDay: String, atMillis: Long) {
        store.updateState(botId) { it.copy(plannedDay = runDay, plannedEpochMs = atMillis) }
        setAlarm(botId, runDay, atMillis, DailyAlarmReceiver.ACTION_SEND_DAILY_BOT, DailyAlarmReceiver.EXTRA_BOT_ID)
    }

    fun cancelForAccount(accountId: String) {
        val pi = buildPendingIntent(accountId, runDay = "")
        alarmManager.cancel(pi)
        pi.cancel()
    }

    private fun pretty(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(fmt)

    private fun setAlarm(key: String, runDay: String, triggerAtMillis: Long, action: String, extraKey: String) {
        val pi = buildPendingIntent(key, runDay, action, extraKey)
        val exactOk = canScheduleExactAlarms() && try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            true
        } catch (_: SecurityException) {
            false // exact-alarm permission revoked between the check and the call
        }
        if (!exactOk) {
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

    private fun buildPendingIntent(key: String, runDay: String, action: String, extraKey: String): PendingIntent {
        val intent = Intent(appContext, DailyAlarmReceiver::class.java).apply {
            this.action = action
            putExtra(extraKey, key)
            putExtra(DailyAlarmReceiver.EXTRA_RUN_DAY, runDay)
        }
        val reqCode = key.hashCode() and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            appContext,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildPendingIntent(accountId: String, runDay: String): PendingIntent =
        buildPendingIntent(accountId, runDay, DailyAlarmReceiver.ACTION_SEND_DAILY, DailyAlarmReceiver.EXTRA_ACCOUNT_ID)

    private companion object {
        const val SHOW_REQUEST_CODE = 0x5148
    }
}
