package com.infinity.dailygroupmessenger.bot.pythonengine

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/** Callback implemented in Kotlin and invoked from Python to stream log lines into the UI. */
interface PythonLogSink {
    fun log(level: String, text: String)
}

/**
 * Lazy entry point to the embedded CPython interpreter. The interpreter is only started the first
 * time a Python bot actually runs, so pure-Kotlin users pay zero Python startup cost or memory.
 */
object PythonRuntimeBridge {

    @Volatile
    private var started = false

    @Synchronized
    fun ensureStarted(context: Context) {
        if (started || Python.isStarted()) {
            started = true
            return
        }
        Python.start(AndroidPlatform(context.applicationContext))
        started = true
    }

    /**
     * Runs `bot_host.run_bot(...)` on the calling (background) thread. Blocks until the user script
     * returns; [stopScript] flips a thread-local stop event so cooperative scripts exit promptly.
     */
    fun runScript(
        botId: String,
        scriptPath: String,
        envJson: String,
        workDir: String,
        dataDir: String,
        extraDir: String,
        sink: PythonLogSink
    ) {
        val host = Python.getInstance().getModule("bot_host")
        host.callAttr(
            "run_bot",
            botId,
            scriptPath,
            envJson,
            workDir,
            dataDir,
            extraDir,
            sink
        )
    }

    /** Threads of this bot that are still alive in the shared interpreter (0 when none or Python is off). */
    fun liveThreadCount(botId: String): Int = runCatching {
        if (Python.isStarted()) {
            Python.getInstance().getModule("bot_host").callAttr("live_thread_count", botId).toInt()
        } else {
            0
        }
    }.getOrDefault(0)

    /** Best-effort stop signal; safe to call when the bot was never started. */
    fun stopScript(botId: String) {
        runCatching {
            if (Python.isStarted()) {
                Python.getInstance().getModule("bot_host").callAttr("stop_bot", botId)
            }
        }
    }
}
