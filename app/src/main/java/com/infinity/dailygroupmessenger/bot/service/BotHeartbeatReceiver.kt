package com.infinity.dailygroupmessenger.bot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.infinity.dailygroupmessenger.bot.data.BotHostSettingsStore
import com.infinity.dailygroupmessenger.bot.runtime.BotManager

/**
 * Fires from the Doze-proof keep-alive alarm: briefly wakes the CPU, lets [BotManager] unstick
 * stalled pollers and run overdue scheduled work, then schedules the next heartbeat.
 */
class BotHeartbeatReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BotHeartbeat.ACTION) return
        val appContext = context.applicationContext

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailyGroupMessenger:BotHeartbeat")
        wakeLock.setReferenceCounted(false)
        // Timed acquire: the lock frees itself even if we are killed before the finally block runs.
        wakeLock.acquire(WAKE_LOCK_MS)
        try {
            BotManager.onHeartbeat()
            if (BotManager.runningCount.value > 0) {
                BotHeartbeat.schedule(appContext, BotHostSettingsStore.get(appContext).settings.value.heartbeat)
            }
        } finally {
            if (wakeLock.isHeld) {
                try {
                    wakeLock.release()
                } catch (_: RuntimeException) {
                    // Already released by timeout.
                }
            }
        }
    }

    companion object {
        const val WAKE_LOCK_MS = 5_000L
    }
}
