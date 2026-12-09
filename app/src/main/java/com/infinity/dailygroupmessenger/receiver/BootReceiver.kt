package com.infinity.dailygroupmessenger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.infinity.dailygroupmessenger.scheduler.AlarmScheduler

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in VALID_ACTIONS) return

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
