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

    /**
     * Process-per-bot slot service class names declared in the runtime companion manifest. Each
     * slot runs in its own private Android process (":bot0" .. ":bot3") with its own CPython
     * interpreter; prepend [PACKAGE_NAME] to build a full component name.
     */
    val SLOT_SERVICE_CLASSES = listOf(
        "${SERVICE_NAME}0",
        "${SERVICE_NAME}1",
        "${SERVICE_NAME}2",
        "${SERVICE_NAME}3"
    )

    /** Process slots currently leased to running Python bots. */
    val slots = SlotPool(SLOT_SERVICE_CLASSES.size)

    fun requestDeleteBotData(context: Context, botId: String) {
        val app = context.applicationContext
        if (app.packageManager.checkSignatures(app.packageName, PACKAGE_NAME) != PackageManager.SIGNATURE_MATCH) {
            return
        }
        // Any slot runs the same code; target slot 0 so the delete request lands in a real process.
        val intent = Intent(ACTION_DELETE_BOT)
            .setComponent(ComponentName(PACKAGE_NAME, "${SERVICE_NAME}0"))
            .putExtra(EXTRA_BOT_ID, botId)
        runCatching { app.startService(intent) }.onFailure {
            Log.w("RuntimeCompanion", "Could not request deletion of bot runtime data", it)
        }
    }
}
