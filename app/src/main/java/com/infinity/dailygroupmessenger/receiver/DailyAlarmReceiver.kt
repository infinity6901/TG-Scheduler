package com.infinity.dailygroupmessenger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.infinity.dailygroupmessenger.data.ConfigStore
import com.infinity.dailygroupmessenger.service.BotWorkerService
import com.infinity.dailygroupmessenger.service.SendWorkerService

class DailyAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_SEND_DAILY) {
            val accountId = intent.getStringExtra(EXTRA_ACCOUNT_ID) ?: return
            val runDay = intent.getStringExtra(EXTRA_RUN_DAY) ?: ""

            val serviceIntent = Intent(context, SendWorkerService::class.java).apply {
                putExtra(EXTRA_ACCOUNT_ID, accountId)
                putExtra(EXTRA_RUN_DAY, runDay)
                putExtra(EXTRA_MANUAL, false)
            }
            startServiceQuietly(context, serviceIntent)
            return
        }
        if (intent.action == ACTION_SEND_DAILY_BOT) {
            val botId = intent.getStringExtra(EXTRA_BOT_ID) ?: return
            val runDay = intent.getStringExtra(EXTRA_RUN_DAY) ?: ""

            val serviceIntent = Intent(context, BotWorkerService::class.java).apply {
                putExtra(EXTRA_BOT_ID, botId)
                putExtra(EXTRA_RUN_DAY, runDay)
                putExtra(EXTRA_MANUAL, false)
            }
            startServiceQuietly(context, serviceIntent)
            return
        }
    }

    private fun startServiceQuietly(context: Context, serviceIntent: Intent) {
        // Keep the CPU awake until the service has taken over (it holds its own, longer lock).
        runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger::AlarmHandoff")
                .acquire(30_000L)
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException when background starts are restricted
            ConfigStore(context).appendLog(
                "System",
                "Could not start the sender at alarm time: ${e.javaClass.simpleName}: ${e.message}",
                "ERROR"
            )
        }
    }

    companion object {
        const val ACTION_SEND_DAILY = "com.infinity.dailygroupmessenger.ACTION_SEND_DAILY"
        const val ACTION_SEND_DAILY_BOT = "com.infinity.dailygroupmessenger.ACTION_SEND_DAILY_BOT"
        const val EXTRA_ACCOUNT_ID = "extra_account_id"
        const val EXTRA_BOT_ID = "extra_bot_id"
        const val EXTRA_RUN_DAY = "extra_run_day"
        const val EXTRA_MANUAL = "extra_manual"
    }
}
