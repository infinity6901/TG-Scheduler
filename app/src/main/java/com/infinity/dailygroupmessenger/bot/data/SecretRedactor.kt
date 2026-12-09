package com.infinity.dailygroupmessenger.bot.data

/**
 * Pure redaction helpers shared by [BotStore] export and [com.infinity.dailygroupmessenger.bot.runtime.TokenScrubber].
 * Kept free of Android APIs so the rules are unit-testable on the JVM.
 */
object SecretRedactor {

    const val PLACEHOLDER = "<REDACTED>"
    const val TOKEN_PLACEHOLDER = "<REDACTED_TOKEN>"

    private val SECRET_KEY_REGEX =
        Regex("(?i).*(TOKEN|KEY|SECRET|HASH|PASSWORD|COOKIE|API_ID|AUTH).*")
    private val TOKEN_REGEX = Regex("""\b\d{8,12}:[A-Za-z0-9_-]{30,50}\b""")

    fun isSecretKey(key: String): Boolean = SECRET_KEY_REGEX.matches(key)

    fun redactEnvValue(key: String, value: String): String =
        if (isSecretKey(key)) PLACEHOLDER else redactToken(value)

    fun redactToken(value: String): String =
        if (value.isBlank()) "" else TOKEN_REGEX.replace(value, TOKEN_PLACEHOLDER)
}
