package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.KeywordResponderConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.KeywordMatcher
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.bool
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.serialization.json.JsonObject

/** Replies to messages that match configured keyword/regex rules, with a per-chat cooldown. */
class KeywordResponderModule(private val config: KeywordResponderConfig) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("message")

    private val cooldowns = mutableMapOf<String, Long>()

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val message = update.obj("message") ?: return
        if (message.obj("from")?.bool("is_bot") == true) return
        val chatId = message.obj("chat")?.number("id")?.toString() ?: return
        if (config.allowedChatIds.isNotEmpty() && config.allowedChatIds.none { it == chatId }) return

        val text = message.text("text") ?: return
        val now = System.currentTimeMillis()
        // The cooldown is only consumed after a successful reply (a blank or failed reply must not silence the rule).
        val match = KeywordMatcher.firstMatch(config.rules, text, chatId, now, cooldowns, consumeCooldown = false)
            ?: return
        val rule = match.second
        if (rule.replyText.isBlank()) return

        val result = runCatching {
            client.sendMessage(chatId, rule.replyText, replyToMessageId = message.number("message_id"))
        }
        result.onSuccess {
            KeywordMatcher.commitCooldown(rule, chatId, match.first, now, cooldowns)
            log("INFO", "Replied to keyword '${rule.pattern}' in $chatId.")
        }.onFailure {
            log("ERROR", "Keyword reply in $chatId failed: ${it.message}")
        }
    }
}
