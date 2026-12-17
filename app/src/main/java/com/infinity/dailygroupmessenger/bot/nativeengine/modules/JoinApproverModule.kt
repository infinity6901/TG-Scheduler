package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.JoinApproverConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramApiException
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * One join request waiting for its (optional) delay to pass. Persisted so that an acknowledged update is
 * never lost when the process dies during the delay.
 */
@Serializable
internal data class PendingJoin(
    val chatId: String,
    val userId: Long,
    val userName: String,
    val dmChatId: String,
    val dueAtMs: Long,
    val dmSent: Boolean = false,
    val attempts: Int = 0
)

/**
 * Approves (or declines) Telegram chat join requests, optionally after a delay and with a welcome DM.
 *
 * The poll loop is never stalled: [onUpdate] only records the request (durably when a work dir is
 * given) and handles it inline when no delay is configured; delayed requests are drained from [onTick]
 * (granularity: the ticker interval, 15 s). The welcome DM is sent BEFORE the request is approved,
 * because `user_chat_id` is only usable until the request has been processed.
 */
class JoinApproverModule(
    private val config: JoinApproverConfig,
    workDir: File? = null,
    private val clock: () -> Long = System::currentTimeMillis
) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("chat_join_request")

    private val json = Json { ignoreUnknownKeys = true }
    private val pendingFile: File? = workDir?.let { File(File(it, "data").apply { mkdirs() }, "join_pending.json") }
    private val lock = Mutex()
    private val pending: MutableList<PendingJoin> = loadPending()

    override fun tickIntervalMs(): Long = 15_000L

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val request = update.obj("chat_join_request") ?: return
        val chat = request.obj("chat") ?: return
        val chatId = chat.number("id")?.toString() ?: return
        val chatUsername = chat.text("username")
        if (config.targetChatIds.isNotEmpty() &&
            config.targetChatIds.none { it == chatId || it.removePrefix("@").equals(chatUsername, ignoreCase = true) }
        ) {
            return
        }

        val from = request.obj("from")
        val userId = from?.number("id")
        val userName = listOfNotNull(from?.text("first_name"), from?.text("last_name"))
            .joinToString(" ").ifBlank { from?.text("username") ?: userId?.toString() ?: "unknown" }
        if (userId == null) {
            log("WARN", "Join request without a user id in chat $chatId; skipped.")
            return
        }

        val dmChatId = request.number("user_chat_id")?.toString() ?: userId.toString()
        val item = PendingJoin(chatId, userId, userName, dmChatId, clock() + config.delaySec.coerceAtLeast(0) * 1_000L)
        lock.withLock {
            // Same request delivered twice (e.g. replay after a failed handler): keep the first.
            if (pending.none { it.chatId == chatId && it.userId == userId }) {
                pending.add(item)
                persist()
            }
        }
        if (config.delaySec <= 0) drain(client, log)
    }

    override suspend fun onTick(client: TelegramBotApiClient, log: (String, String) -> Unit) {
        drain(client, log)
    }

    private suspend fun drain(client: TelegramBotApiClient, log: (String, String) -> Unit) {
        lock.withLock {
            val now = clock()
            for (item in pending.filter { it.dueAtMs <= now }) {
                val outcome = process(client, item, log)
                val index = pending.indexOfFirst { it.chatId == item.chatId && it.userId == item.userId }
                if (index >= 0) {
                    when (outcome) {
                        is Outcome.Done -> pending.removeAt(index)
                        is Outcome.Retry -> pending[index] = outcome.item
                    }
                }
                persist()
            }
        }
    }

    private sealed class Outcome {
        object Done : Outcome()
        class Retry(val item: PendingJoin) : Outcome()
    }

    private suspend fun process(client: TelegramBotApiClient, item: PendingJoin, log: (String, String) -> Unit): Outcome {
        val decline = config.mode == JoinApproverConfig.MODE_DECLINE_ALL
        var current = item
        // DM first: after approve/decline Telegram revokes the user_chat_id window and the DM would 403.
        if (!decline && !current.dmSent && config.welcomeDmText.isNotBlank()) {
            try {
                client.sendMessage(current.dmChatId, config.welcomeDmText)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("WARN", "Welcome DM to ${current.userId} failed: ${e.message}")
            }
            current = current.copy(dmSent = true)
        }
        try {
            if (decline) {
                client.declineChatJoinRequest(current.chatId, current.userId)
                log("INFO", "Declined join request from ${current.userName} (${current.userId}) in ${current.chatId}.")
            } else {
                client.approveChatJoinRequest(current.chatId, current.userId)
                log("INFO", "Approved join request from ${current.userName} (${current.userId}) in ${current.chatId}.")
            }
            return Outcome.Done
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val permanent = e is TelegramApiException && e.code in 400..499
            val attempts = current.attempts + 1
            if (permanent || attempts >= MAX_ATTEMPTS) {
                log("ERROR", "Join request from ${current.userId} in ${current.chatId} dropped: ${e.message}")
                return Outcome.Done
            }
            log("WARN", "Join request from ${current.userId} failed (attempt $attempts), will retry: ${e.message}")
            return Outcome.Retry(current.copy(attempts = attempts))
        }
    }

    private fun loadPending(): MutableList<PendingJoin> {
        val f = pendingFile ?: return mutableListOf()
        return runCatching {
            if (f.exists()) json.decodeFromString(ListSerializer(PendingJoin.serializer()), f.readText()).toMutableList()
            else mutableListOf()
        }.getOrElse { mutableListOf() }
    }

    private fun persist() {
        val f = pendingFile ?: return
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(json.encodeToString(ListSerializer(PendingJoin.serializer()), pending.toList()))
            if (!tmp.renameTo(f)) f.writeText(tmp.readText())
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 5
    }
}
