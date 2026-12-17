package com.infinity.dailygroupmessenger.bot.runtime

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.nio.file.Files

/**
 * Appends bot log lines to `<dir>/<botId>.log` and rotates it at [maxBytes] (the previous file is kept as
 * `.log.1`, so at most about twice that size is stored per bot). Used for "export log" and survives restarts.
 */
class BotLogFile(private val dir: File, private val maxBytes: Long = DEFAULT_MAX_BYTES) {

    private val format = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US) }

    @Synchronized
    fun append(botId: String, level: String, text: String, timestampMs: Long = System.currentTimeMillis()) {
        runCatching {
            dir.mkdirs()
            val file = fileFor(botId)
            if (file.exists() && file.length() >= maxBytes) {
                val old = File(dir, file.name + ".1")
                if (old.exists()) Files.delete(old.toPath())
                Files.move(file.toPath(), old.toPath())
            }
            file.appendText("${format.get()!!.format(Date(timestampMs))} $level ${text.replace('\n', ' ')}\n")
        }
    }

    /** Both files, oldest first, limited to the last [maxChars] characters. */
    @Synchronized
    fun read(botId: String, maxChars: Int = 200_000): String {
        val file = fileFor(botId)
        val old = File(dir, file.name + ".1")
        val text = (if (old.exists()) old.readText() else "") + (if (file.exists()) file.readText() else "")
        return if (text.length > maxChars) text.takeLast(maxChars) else text
    }

    @Synchronized
    fun delete(botId: String) {
        val file = fileFor(botId)
        if (file.exists()) Files.delete(file.toPath())
        val rotated = File(dir, file.name + ".1")
        if (rotated.exists()) Files.delete(rotated.toPath())
    }

    // Bot ids are [A-Za-z0-9_-]; keep the underscore so "a_b" and "ab" never share a log file.
    private fun fileFor(botId: String) = File(dir, botId.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".log")

    companion object {
        const val DEFAULT_MAX_BYTES = 256L * 1024L
    }
}
