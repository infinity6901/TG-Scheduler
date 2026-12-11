package com.infinity.dailygroupmessenger.bot.nativeengine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

/** Non-retryable Bot API error (bad request, forbidden, invalid token, ...). */
class TelegramApiException(val code: Int, message: String) : Exception(message)

/** HTTP 409: the same bot token is being polled by another instance (PC / another phone). */
class TelegramConflictException(message: String) : Exception(message)

/** HTTP 429: Telegram asked us to wait [retryAfterSec] seconds. */
class TelegramRateLimitException(val retryAfterSec: Long) :
    Exception("Rate limited; retry after ${retryAfterSec}s")

data class TelegramUser(val id: Long, val username: String?, val firstName: String?)

/**
 * Lightweight, zero-extra-dependency Telegram Bot API client built on [HttpURLConnection].
 *
 * Long-polling requests register a cancellation hook that disconnects the socket, so stopping a
 * bot (or a network change) unblocks the call immediately instead of waiting for the read timeout.
 */
class TelegramBotApiClient(
    private val token: String,
    private val baseUrl: String = "https://api.telegram.org"
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val currentConnection = AtomicReference<HttpURLConnection?>(null)

    /** Aborts any in-flight request (called on stop or when connectivity is restored). */
    fun cancelCurrent() {
        currentConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
    }

    suspend fun getMe(): TelegramUser {
        val result = call("getMe").jsonObject
        return TelegramUser(
            id = result["id"]?.jsonPrimitive?.longOrNull ?: 0L,
            username = result["username"]?.jsonPrimitive?.contentOrNull,
            firstName = result["first_name"]?.jsonPrimitive?.contentOrNull
        )
    }

    suspend fun getUpdates(
        offset: Long? = null,
        timeoutSec: Int = 25,
        allowedUpdates: List<String>? = null
    ): List<JsonObject> {
        val payload = buildJsonObject {
            if (offset != null) put("offset", offset)
            put("timeout", timeoutSec)
            if (!allowedUpdates.isNullOrEmpty()) {
                put("allowed_updates", buildJsonArray { allowedUpdates.forEach { add(JsonPrimitive(it)) } })
            }
        }
        val result = call("getUpdates", payload, readTimeoutMs = (timeoutSec + 15) * 1_000)
        return (result as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    suspend fun sendMessage(
        chatId: String,
        text: String,
        parseMode: String? = "HTML",
        replyToMessageId: Long? = null
    ): JsonObject {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("text", text)
            if (!parseMode.isNullOrBlank()) put("parse_mode", parseMode)
            if (replyToMessageId != null) put("reply_to_message_id", replyToMessageId)
            put("disable_web_page_preview", true)
        }
        return call("sendMessage", payload).jsonObject
    }

    suspend fun copyMessage(
        chatId: String,
        fromChatId: String,
        messageId: Long,
        caption: String? = null
    ): JsonObject {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("from_chat_id", fromChatId)
            put("message_id", messageId)
            if (caption != null) put("caption", caption)
        }
        return call("copyMessage", payload).jsonObject
    }

    suspend fun copyMessages(chatId: String, fromChatId: String, messageIds: List<Long>): JsonObject {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("from_chat_id", fromChatId)
            put("message_ids", buildJsonArray { messageIds.forEach { add(JsonPrimitive(it)) } })
        }
        return call("copyMessages", payload).jsonObject
    }

    suspend fun deleteMessage(chatId: String, messageId: Long): Boolean {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
        }
        return call("deleteMessage", payload).jsonPrimitive.booleanOrNull == true
    }

    suspend fun approveChatJoinRequest(chatId: String, userId: Long): Boolean {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("user_id", userId)
        }
        return call("approveChatJoinRequest", payload).jsonPrimitive.booleanOrNull == true
    }

    suspend fun declineChatJoinRequest(chatId: String, userId: Long): Boolean {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("user_id", userId)
        }
        return call("declineChatJoinRequest", payload).jsonPrimitive.booleanOrNull == true
    }

    suspend fun getChat(chatId: String): JsonObject {
        val payload = buildJsonObject { put("chat_id", chatId) }
        return call("getChat", payload).jsonObject
    }

    suspend fun sendPhoto(chatId: String, photoUrl: String, caption: String? = null): JsonObject {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("photo", photoUrl)
            if (!caption.isNullOrBlank()) put("caption", caption)
        }
        return call("sendPhoto", payload).jsonObject
    }

    /** Calls any Bot API method with a JSON payload (used for methods without a dedicated wrapper). */
    suspend fun api(method: String, payload: JsonObject): JsonElement = call(method, payload)

    suspend fun getChatMember(chatId: String, userId: Long): JsonObject {
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("user_id", userId)
        }
        return call("getChatMember", payload).jsonObject
    }

    /**
     * Calls a Bot API method. On HTTP 429 every method except `getUpdates` waits out `retry_after`
     * and retries (a few times), so a burst of sends/approvals is slowed down instead of dropped.
     * `getUpdates` still throws: the polling loop owns that wait.
     */
    private suspend fun call(
        method: String,
        payload: JsonObject = buildJsonObject { },
        readTimeoutMs: Int = 30_000
    ): JsonElement {
        var attempts = 0
        while (true) {
            try {
                return callOnce(method, payload, readTimeoutMs)
            } catch (e: TelegramRateLimitException) {
                if (method == "getUpdates" || ++attempts > MAX_RATE_LIMIT_RETRIES) throw e
                delay(e.retryAfterSec.coerceAtMost(MAX_RETRY_AFTER_SEC) * 1_000L)
            }
        }
    }

    private suspend fun callOnce(
        method: String,
        payload: JsonObject,
        readTimeoutMs: Int
    ): JsonElement = withContext(Dispatchers.IO) {
        ensureActive()
        val connection = (URI.create("$baseUrl/bot$token/$method").toURL().openConnection() as HttpURLConnection)
        currentConnection.set(connection)
        val cancelHook = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause is CancellationException) runCatching { connection.disconnect() }
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = readTimeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }
                .orEmpty()
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            val description = root?.get("description")?.jsonPrimitive?.contentOrNull
                ?: "HTTP $code"
            val retryAfterValue = root?.get("parameters")?.jsonObject?.get("retry_after")?.jsonPrimitive
            val retryAfter = retryAfterValue?.longOrNull
                ?: retryAfterValue?.intOrNull?.toLong()
                ?: 5L

            when {
                code == 409 -> throw TelegramConflictException(description)
                code == 429 -> throw TelegramRateLimitException(retryAfter.coerceAtLeast(1L))
                code !in 200..299 ->
                    throw TelegramApiException(code, description)
            }
            val successfulResponse = root?.takeIf {
                it["ok"]?.jsonPrimitive?.booleanOrNull == true
            } ?: throw TelegramApiException(code, description)
            successfulResponse["result"] ?: JsonNull
        } finally {
            cancelHook.dispose()
            currentConnection.compareAndSet(connection, null)
            runCatching { connection.disconnect() }
        }
    }

    companion object {
        const val MAX_RATE_LIMIT_RETRIES = 3
        const val MAX_RETRY_AFTER_SEC = 120L
    }
}
