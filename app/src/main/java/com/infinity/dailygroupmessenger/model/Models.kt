package com.infinity.dailygroupmessenger.model

import com.infinity.dailygroupmessenger.BuildConfig
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class AppConfig(
    val paused: Boolean = false,
    val defaultApiId: Int = 0,
    val defaultApiHash: String = "",
    val windowStart: String = "09:00",
    val windowEnd: String = "21:00",
    val message: String = "",
    val groups: List<String> = emptyList(),
    val shuffleGroups: Boolean = false,
    val minDelayBetweenGroupsSec: Int = 3,
    val maxDelayBetweenGroupsSec: Int = 8,
    val accounts: List<AccountConfig> = emptyList(),
    val bots: List<BotConfig> = emptyList()
) {
    companion object {
        /**
         * Bot-instance defaults, sourced from the build environment via the `DAILY_BOT_*` Gradle env vars
         * (e.g. a dedicated `.env` per bot: DAILY_BOT_MESSAGE, DAILY_BOT_GROUPS, DAILY_BOT_WINDOW_START/END,
         * DAILY_BOT_API_ID, DAILY_BOT_API_HASH, DAILY_BOT_PAUSED, DAILY_BOT_SHUFFLE_GROUPS,
         * DAILY_BOT_MIN/MAX_DELAY_BETWEEN_GROUPS_SEC). A fresh install with no saved config runs the bot
         * defined by the current build's environment. Bot API tokens are entered at runtime and never
         * embedded in the APK.
         */
        fun fromBotEnv(): AppConfig = AppConfig(
            paused = BuildConfig.DAILY_BOT_PAUSED,
            defaultApiId = BuildConfig.DAILY_BOT_API_ID,
            defaultApiHash = BuildConfig.DAILY_BOT_API_HASH,
            windowStart = BuildConfig.DAILY_BOT_WINDOW_START,
            windowEnd = BuildConfig.DAILY_BOT_WINDOW_END,
            message = BuildConfig.DAILY_BOT_MESSAGE,
            groups = BuildConfig.DAILY_BOT_GROUPS.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toList(),
            shuffleGroups = BuildConfig.DAILY_BOT_SHUFFLE_GROUPS,
            minDelayBetweenGroupsSec = BuildConfig.DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC,
            maxDelayBetweenGroupsSec = BuildConfig.DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC,
            bots = listOf(
                BotConfig(
                    name = "Daily Bot",
                    token = "",
                    chatIds = BuildConfig.DAILY_BOT_GROUPS.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toList(),
                    message = BuildConfig.DAILY_BOT_MESSAGE,
                    windowStart = BuildConfig.DAILY_BOT_WINDOW_START,
                    windowEnd = BuildConfig.DAILY_BOT_WINDOW_END,
                    shuffleChats = BuildConfig.DAILY_BOT_SHUFFLE_GROUPS,
                    minDelayBetweenChatsSec = BuildConfig.DAILY_BOT_MIN_DELAY_BETWEEN_GROUPS_SEC,
                    maxDelayBetweenChatsSec = BuildConfig.DAILY_BOT_MAX_DELAY_BETWEEN_GROUPS_SEC,
                    enabled = BuildConfig.DAILY_BOT_ENABLED
                )
            )
        )
    }
}

@Serializable
data class BotConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val token: String = "",
    val chatIds: List<String> = emptyList(),
    val message: String = "",
    val windowStart: String = "09:00",
    val windowEnd: String = "21:00",
    val shuffleChats: Boolean = false,
    val minDelayBetweenChatsSec: Int = 3,
    val maxDelayBetweenChatsSec: Int = 8,
    val enabled: Boolean = true
)

@Serializable
data class AccountConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val apiId: Int = 0,
    val apiHash: String = "",
    val enabled: Boolean = true,
    val authorized: Boolean = false,
    val displayUser: String = "",
    val windowStartOverride: String? = null,
    val windowEndOverride: String? = null,
    val messageOverride: String? = null,
    val groupsOverride: List<String>? = null,
    val shuffleGroupsOverride: Boolean? = null
)

@Serializable
data class AccountState(
    val accountId: String,
    val plannedDay: String? = null,
    val plannedEpochMs: Long? = null,
    val lastSentDay: String? = null,
    val lastSentEpochMs: Long? = null,
    val lastSentOk: Int = 0,
    val lastSentFailed: Int = 0,
    val retryCount: Int = 0
)

@Serializable
data class LogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val accountName: String,
    val level: String = "INFO",
    val text: String
)
