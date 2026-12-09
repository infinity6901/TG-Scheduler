package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/**
 * Admins forward posts to the bot's DM; the bot stores them and flushes [QueuePosterConfig.postsPerBatch]
 * posts every [QueuePosterConfig.intervalHours], honouring quiet hours and manual commands.
 */
class QueuePosterModule(
    private val config: QueuePosterConfig,
    workDir: File,
    private val clock: () -> Long = System::currentTimeMillis
) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("message")

    private val queue = PostQueue(File(File(workDir, "data").apply { mkdirs() }, "queue.json"))
    private var paused = false
    private var lastFlushMs: Long = clock()

    /** Serializes the regular ticker and heartbeat nudges so a due batch is never flushed twice. */
    private val tickMutex = Mutex()

    private val intervalMs: Long get() = config.intervalHours.coerceAtLeast(1) * 3_600_000L

    /** Wall-clock time of the next scheduled flush (before quiet hours / pause are considered). */
    val nextPostAtMs: Long get() = lastFlushMs + intervalMs

    /** True when a scheduled flush is due at [nowMs] by the wall clock (ignores monotonic `delay()` drift). */
    fun isFlushDue(nowMs: Long): Boolean {
        if (paused) return false
        if (nowMs < nextPostAtMs) return false
        return !isQuietHour(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).hour)
    }

    override fun tickIntervalMs(): Long = 60_000L

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val message = update.obj("message") ?: return
        val chatId = message.obj("chat")?.number("id")?.toString() ?: return
        val userId = message.obj("from")?.number("id") ?: 0L
        val isAdmin = config.adminUserIds.contains(userId)
        val text = message.text("text").orEmpty()

        if (text.startsWith("/")) {
            if (!isAdmin) {
                log("WARN", "Ignored admin command from non-admin $userId.")
                return
            }
            handleCommand(client, chatId, text, log)
            return
        }

        if (!isAdmin) {
            log("WARN", "Ignored message from non-admin $userId in queue DM.")
            return
        }

        val messageId = message.number("message_id") ?: return
        queue.add(QueuedPost(chatId, messageId, message.text("media_group_id")))
        log("INFO", "Queued post $messageId (pending=${queue.size()}).")
        runCatching { client.sendMessage(chatId, "Queued. Pending: ${queue.size()}") }
    }

    override suspend fun onTick(client: TelegramBotApiClient, log: (String, String) -> Unit) {
        tickMutex.withLock {
            val now = clock()
            if (!isFlushDue(now)) return
            flush(client, config.postsPerBatch, log)
            lastFlushMs = now
        }
    }

    override suspend fun onHeartbeat(client: TelegramBotApiClient, log: (String, String) -> Unit, nowMs: Long) {
        if (isFlushDue(nowMs)) {
            log("INFO", "Heartbeat: scheduled post was overdue (device slept); flushing now.")
        }
        onTick(client, log)
    }

    private suspend fun handleCommand(
        client: TelegramBotApiClient,
        chatId: String,
        text: String,
        log: (String, String) -> Unit
    ) {
        val command = text.trim().substringBefore(' ').substringBefore('@').lowercase()
        val reply: String = when (command) {
            "/stats" -> "Pending: ${queue.size()} | paused=$paused | batch=${config.postsPerBatch} | every ${config.intervalHours}h"
            "/pause" -> { paused = true; "Queue paused." }
            "/resume" -> { paused = false; "Queue resumed." }
            "/clear" -> "Cleared ${queue.clear()} queued posts."
            "/flush" -> {
                val sent = flush(client, config.postsPerBatch, log)
                lastFlushMs = clock()
                "Flushed $sent post(s). Pending: ${queue.size()}"
            }
            else -> "Commands: /stats /flush /pause /resume /clear"
        }
        log("INFO", "Admin command $command handled.")
        runCatching { client.sendMessage(chatId, reply) }
    }

    private suspend fun flush(
        client: TelegramBotApiClient,
        count: Int,
        log: (String, String) -> Unit
    ): Int {
        if (config.targetChatId.isBlank()) {
            log("WARN", "Queue target chat is not configured; flush skipped.")
            return 0
        }
        val batch = queue.takeNext(count, config.shuffleQueue)
        if (batch.isEmpty()) return 0
        var sent = 0
        batch.groupBy { it.fromChatId to it.mediaGroupId }.forEach { (key, posts) ->
            val (fromChatId, mediaGroupId) = key
            val ok = runCatching {
                if (mediaGroupId != null && posts.size > 1) {
                    client.copyMessages(config.targetChatId, fromChatId, posts.map { it.messageId })
                } else {
                    posts.forEach { client.copyMessage(config.targetChatId, fromChatId, it.messageId) }
                }
            }
            if (ok.isSuccess) {
                sent += posts.size
                log("INFO", "Flushed ${posts.size} post(s) from $fromChatId to ${config.targetChatId}.")
            } else {
                log("ERROR", "Flush failed for $fromChatId: ${ok.exceptionOrNull()?.message}")
            }
        }
        return sent
    }

    internal fun isQuietHour(hour: Int): Boolean {
        val start = config.quietHoursStart.coerceIn(0, 23)
        val end = config.quietHoursEnd.coerceIn(0, 23)
        if (start == end) return false
        return if (start < end) hour in start until end else hour >= start || hour < end
    }
}
