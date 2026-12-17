package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.data.TargetList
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

    /** Logged once: with no sources configured the module ignores every chat instead of copying all of them. */
    @Volatile
    private var warnedNoSources = false

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val message = update.obj("message") ?: update.obj("channel_post") ?: return
        val chatId = message.obj("chat")?.number("id")?.toString() ?: return
        if (config.sourceChatIds.isEmpty()) {
            if (!warnedNoSources) {
                warnedNoSources = true
                log("ERROR", "Clean-copy has no source chats configured; ignoring all messages. Add at least one source.")
            }
            return
        }
        if (config.sourceChatIds.none { it == chatId }) return
        val destinations = TargetList.merge(config.destChatId, config.extraDestChatIds)
        if (destinations.isEmpty()) {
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

        // One bad destination must not stop the others.
        for (destination in destinations) {
            runCatching { client.copyMessage(destination, chatId, messageId, caption) }
                .onSuccess { log("INFO", "Copied message $messageId from $chatId to $destination.") }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    log("ERROR", "Copy of message $messageId from $chatId to $destination failed: ${it.message}")
                }
        }
    }
}
