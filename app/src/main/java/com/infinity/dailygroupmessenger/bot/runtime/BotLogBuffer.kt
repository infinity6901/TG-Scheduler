package com.infinity.dailygroupmessenger.bot.runtime

import com.infinity.dailygroupmessenger.bot.model.BotLogLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe per-bot log ring buffer (last [MAX_LINES] lines) exposed as a StateFlow so a log
 * console can render live output. Every line is token-scrubbed before it is stored.
 */
class BotLogBuffer {

    /** When set, every line is also appended to a rotating per-bot file (see [BotLogFile]). */
    @Volatile
    var file: BotLogFile? = null

    private val buffers = ConcurrentHashMap<String, MutableStateFlow<List<BotLogLine>>>()

    fun stream(botId: String): StateFlow<List<BotLogLine>> =
        buffers.getOrPut(botId) { MutableStateFlow(emptyList()) }

    fun log(botId: String, level: String, text: String) {
        val flow = buffers.getOrPut(botId) { MutableStateFlow(emptyList()) }
        val line = BotLogLine(botId = botId, level = level, text = TokenScrubber.scrub(text))
        synchronized(flow) {
            flow.value = (flow.value + line).takeLast(MAX_LINES)
        }
        file?.append(botId, level, line.text, line.timestampMs)
    }

    fun clear(botId: String) {
        buffers[botId]?.value = emptyList()
        file?.delete(botId)
    }

    fun remove(botId: String) {
        buffers.remove(botId)
    }

    companion object {
        const val MAX_LINES = 500
    }
}
