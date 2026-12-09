package com.infinity.dailygroupmessenger.bot.runtime

/**
 * Redacts Telegram bot tokens before log lines ever reach storage, the UI, or an exported report.
 * Bot API URLs embed the token as `.../bot<id>:<secret>/...`, so a scrubbed line is still useful
 * for debugging while never leaking credentials into screenshots.
 */
object TokenScrubber {

    private val TOKEN_REGEX = Regex("""\b\d{8,12}:[A-Za-z0-9_-]{30,50}\b""")
    const val PLACEHOLDER = "<REDACTED_TOKEN>"

    fun scrub(text: String): String = TOKEN_REGEX.replace(text, PLACEHOLDER)
}
