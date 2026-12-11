package com.infinity.dailygroupmessenger.bot.pythonengine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/** Constants and small management hooks for the separately signed Python runtime package. */
object RuntimeCompanion {
    const val PACKAGE_NAME = "com.infinity.dailygroupmessenger.botruntime"
    const val SERVICE_NAME = "com.infinity.dailygroupmessenger.runtime.PythonRuntimeService"
    const val ACTION_DELETE_BOT = "com.infinity.dailygroupmessenger.botruntime.DELETE_BOT"
    const val EXTRA_BOT_ID = "bot_id"

    fun requestDeleteBotData(context: Context, botId: String) {
        val app = context.applicationContext
        if (app.packageManager.checkSignatures(app.packageName, PACKAGE_NAME) != PackageManager.SIGNATURE_MATCH) {
            return
        }
        val intent = Intent(ACTION_DELETE_BOT)
            .setComponent(ComponentName(PACKAGE_NAME, SERVICE_NAME))
            .putExtra(EXTRA_BOT_ID, botId)
        runCatching { app.startService(intent) }.onFailure {
            Log.w("RuntimeCompanion", "Could not request deletion of bot runtime data", it)
        }
    }
}
