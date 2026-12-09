package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.CleanCopyConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.CleanCopyFilter
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.serialization.json.JsonObject

/**
 * Watches source chats/channels and re-posts matching messages to a destination chat with
 * `copyMessage` (media preserved, forward header stripped), applying hashtag/word filters.
 */
class CleanCopyModule(private val config: CleanCopyConfig) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("message", "channel_post")

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val message = update.obj("message") ?: update.obj("channel_post") ?: return
        val chatId = message.obj("chat")?.number("id")?.toString() ?: return
        if (config.sourceChatIds.isNotEmpty() && config.sourceChatIds.none { it == chatId }) return
        if (config.destChatId.isBlank()) {
            log("WARN", "Clean-copy destination chat is not configured; ignored message from $chatId.")
            return
        }

        val text = message.text("text") ?: message.text("caption") ?: ""
        if (!CleanCopyFilter.allows(text, config.requiredHashtags, config.blockedWords)) return

        val messageId = message.number("message_id") ?: return
        val hasMedia = listOf("photo", "document", "video", "audio", "animation", "voice", "video_note")
            .any { message.containsKey(it) }
        val caption = if (hasMedia) {
            CleanCopyFilter.buildCaption(message.text("caption"), config.stripCaption, config.footerText)
        } else {
            null
        }

        val result = runCatching {
            client.copyMessage(config.destChatId, chatId, messageId, caption)
        }
        result.onSuccess {
            log("INFO", "Copied message $messageId from $chatId to ${config.destChatId}.")
        }.onFailure {
            log("ERROR", "Copy of message $messageId from $chatId failed: ${it.message}")
        }
    }
}
