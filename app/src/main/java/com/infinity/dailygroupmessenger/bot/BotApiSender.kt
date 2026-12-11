package com.infinity.dailygroupmessenger.bot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI
import java.security.SecureRandom

data class BotSendResult(
    val delivered: Int = 0,
    val failed: Int = 0,
    val errors: List<String> = emptyList()
)

/**
 * Sends scheduled messages through the Telegram Bot API (token-based bots) so this app can act as a
 * backend host for multiple independent Telegram bots. `sendMessage` is synchronous: an HTTP 200
 * response means Telegram accepted the message for delivery.
 */
class BotApiSender {
    private val secureRandom = SecureRandom()

    suspend fun sendToChats(
        token: String,
        chatIds: List<String>,
        message: String,
        minDelaySec: Int = 3,
        maxDelaySec: Int = 8,
        shuffle: Boolean = false,
        onLog: (String, String) -> Unit = { _, _ -> }
    ): BotSendResult = withContext(Dispatchers.IO) {
        val sentChats = if (shuffle && chatIds.isNotEmpty()) chatIds.shuffled() else chatIds
        var delivered = 0
        var failed = 0
        val errors = mutableListOf<String>()
        sentChats.forEachIndexed { index, chatId ->
            if (index > 0) {
                val span = (maxDelaySec - minDelaySec).coerceAtLeast(0)
                delay((minDelaySec * 1_000L) + secureRandom.nextInt(span + 1).toLong())
            }
            val ok = try {
                sendOne(token, chatId, message)
                delivered += 1
                true
            } catch (e: Exception) {
                failed += 1
                val reason = e.message ?: e.javaClass.simpleName
                errors.add("chat $chatId: $reason")
                false
            }
            onLog(
                if (ok) "INFO" else "ERROR",
                if (ok) "Sent daily bot message to chat $chatId." else "Failed to send bot message to chat $chatId: ${errors.last()}"
            )
        }
        BotSendResult(delivered = delivered, failed = failed, errors = errors)
    }

    /** Sends as HTML; if Telegram cannot parse the markup (e.g. a stray "<"), re-sends the text as plain text. */
    private suspend fun sendOne(token: String, chatId: String, text: String) {
        try {
            sendOnce(token, chatId, text, html = true)
        } catch (e: Exception) {
            if (e.message.orEmpty().contains("parse entities", ignoreCase = true)) {
                sendOnce(token, chatId, text, html = false)
            } else {
                throw e
            }
        }
    }

    private suspend fun sendOnce(token: String, chatId: String, text: String, html: Boolean) {
        val url = "https://api.telegram.org/bot${token}/sendMessage"
        val conn = URI.create(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        val body = StringBuilder().apply {
            append("{\"chat_id\":")
            append(jsonString(chatId))
            append(",\"text\":")
            append(jsonString(text))
            append(if (html) ",\"parse_mode\":\"HTML\"}" else "}")
        }
        conn.outputStream.use { os ->
            os.write(body.toString().toByteArray(Charsets.UTF_8))
            os.flush()
        }
        val code = conn.responseCode
        val errorBody: String = if (code >= 400) {
            conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
        } else {
            ""
        }
        check(code == 200) { "Telegram Bot API error $code: $errorBody" }
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (c.code < 0x20) append("\\u").append(String.format("%04x", c.code)) else append(c)
                }
            }
        }
        append('"')
    }
}
