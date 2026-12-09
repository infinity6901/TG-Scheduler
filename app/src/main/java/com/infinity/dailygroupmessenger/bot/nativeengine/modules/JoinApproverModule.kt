package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.JoinApproverConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** Approves (or declines) Telegram chat join requests, optionally after a delay and with a welcome DM. */
class JoinApproverModule(private val config: JoinApproverConfig) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("chat_join_request")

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

        if (config.delaySec > 0) delay(config.delaySec * 1_000L)

        if (config.mode == JoinApproverConfig.MODE_DECLINE_ALL) {
            client.declineChatJoinRequest(chatId, userId)
            log("INFO", "Declined join request from $userName ($userId) in $chatId.")
            return
        }

        client.approveChatJoinRequest(chatId, userId)
        log("INFO", "Approved join request from $userName ($userId) in $chatId.")

        if (config.welcomeDmText.isNotBlank()) {
            val dmChatId = request.number("user_chat_id")?.toString() ?: userId.toString()
            runCatching { client.sendMessage(dmChatId, config.welcomeDmText) }
                .onFailure { log("WARN", "Welcome DM to $userId failed: ${it.message}") }
        }
    }
}
