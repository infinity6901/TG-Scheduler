package com.infinity.dailygroupmessenger.bot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Fires at a bot run-window edge and re-syncs which bots should be running. */
class BotWindowReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BotWindowScheduler.ACTION) return
        val pending = goAsync()
        val appContext = context.applicationContext
        // Bot config is read from files, so keep it off the main thread.
        Thread {
            try {
                BotWindowScheduler.apply(appContext)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
