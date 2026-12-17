package com.infinity.dailygroupmessenger.bot.nativeengine

import com.infinity.dailygroupmessenger.bot.model.KeywordRule

/**
 * Pure filtering / matching logic for the native bot modules. Kept out of the Android-bound
 * modules so JUnit can pin down the tricky behaviour (hashtag requirements, blocked words,
 * keyword cooldowns).
 */
object CleanCopyFilter {

    /** Returns true when [text] should be copied, i.e. all required hashtags are present and no blocked word is. */
    fun allows(
        text: String,
        requiredHashtags: List<String>,
        blockedWords: List<String>
    ): Boolean {
        val haystack = text.lowercase()
        for (tag in requiredHashtags) {
            val trimmed = tag.trim().lowercase()
            if (trimmed.isEmpty()) continue
            val needle = trimmed.removePrefix("#")
            if (needle.isEmpty()) continue
            val present = if (trimmed.startsWith("#")) {
                haystack.contains("#$needle")
            } else {
                haystack.contains(needle)
            }
            if (!present) return false
        }
        for (word in blockedWords) {
            val needle = word.trim().lowercase()
            if (needle.isEmpty()) continue
            if (haystack.contains(needle)) return false
        }
        return true
    }

    /** Applies optional caption stripping and a footer. Returns null when the caption should be omitted. */
    fun buildCaption(original: String?, stripCaption: Boolean, footerText: String): String? {
        var caption = original.orEmpty()
        if (stripCaption) caption = ""
        val footer = footerText.trim()
        if (footer.isNotEmpty()) {
            caption = if (caption.isBlank()) footer else "$caption\n\n$footer"
        }
        return if (caption.isBlank() && stripCaption) "" else caption.ifBlank { null }
    }
}

object KeywordMatcher {

    /** Case-insensitive match. [isRegex] switches from substring matching to regex matching. */
    fun matches(pattern: String, isRegex: Boolean, text: String): Boolean {
        if (pattern.isBlank()) return false
        return if (isRegex) {
            runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
        } else {
            text.contains(pattern, ignoreCase = true)
        }
    }

    /**
     * Returns the first rule whose pattern matches [text] and whose cooldown has elapsed for
     * [chatKey]. [cooldownUntilMs] is a mutable per-bot map of rule index -> epoch millis.
     */
    fun firstMatch(
        rules: List<KeywordRule>,
        text: String,
        chatKey: String,
        nowMs: Long,
        cooldownUntilMs: MutableMap<String, Long>,
        /** When false the cooldown is not consumed; call [commitCooldown] after the reply was sent. */
        consumeCooldown: Boolean = true
    ): Pair<Int, KeywordRule>? {
        rules.forEachIndexed { index, rule ->
            if (!matches(rule.pattern, rule.isRegex, text)) return@forEachIndexed
            val key = "$chatKey#$index"
            val until = cooldownUntilMs[key] ?: 0L
            if (nowMs < until) return@forEachIndexed
            if (consumeCooldown) commitCooldown(rule, chatKey, index, nowMs, cooldownUntilMs)
            return index to rule
        }
        return null
    }

    /** Starts the cooldown of rule [index] for [chatKey] (call once the reply was actually sent). */
    fun commitCooldown(
        rule: KeywordRule,
        chatKey: String,
        index: Int,
        nowMs: Long,
        cooldownUntilMs: MutableMap<String, Long>
    ) {
        cooldownUntilMs["$chatKey#$index"] = nowMs + rule.cooldownSec.coerceAtLeast(0) * 1_000L
    }
}
