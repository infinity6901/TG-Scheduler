package com.infinity.dailygroupmessenger.bot.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class BotEngineType {
    PYTHON_SCRIPT,
    KOTLIN_NATIVE,

    /** Forwards channel posts as the user's own logged-in Telegram account (TDLib). */
    ACCOUNT_FORWARDER,

    /** Shares files/media from the user's own Saved Messages chat to groups or channels (TDLib). */
    SAVED_MESSAGES_SHARER
}

@Serializable
enum class NativeModuleType {
    JOIN_APPROVER,
    CLEAN_COPY,
    QUEUE_POSTER,
    KEYWORD_RESPONDER
}

/** Lifecycle status strings surfaced to the UI. */
object BotStatus {
    const val STOPPED = "STOPPED"
    const val STARTING = "STARTING"
    const val RUNNING = "RUNNING"
    const val RECONNECTING = "RECONNECTING"
    const val STOPPING = "STOPPING"
    const val ERROR = "ERROR"
}

@Serializable
data class BotConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val engine: BotEngineType,
    val enabled: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val autoRestartOnCrash: Boolean = true,
    /** Optional daily run window `HH:MM-HH:MM`; blank means the bot is not time-limited. */
    val runWindow: String = "",
    // Option A (Python)
    val pythonScriptFileName: String? = null,
    val pythonEntryFunction: String? = null,
    val envVars: Map<String, String> = emptyMap(),
    // Option B (Kotlin Native)
    val nativeModule: NativeModuleType? = null,
    val botToken: String = "",
    val moduleConfigJson: String = "{}"
)

@Serializable
data class BotRunState(
    val botId: String = "",
    val status: String = BotStatus.STOPPED,
    val startedAtEpochMs: Long? = null,
    val lastError: String? = null,
    val lastLogLine: String? = null,
    /** True when retrying cannot help (bad token, 409 conflict, ...): the manager must not auto-restart. */
    val fatal: Boolean = false,
    /** Automatic restarts since the bot was last started by hand. */
    val restarts: Int = 0
)

@Serializable
data class BotLogLine(
    val timestampMs: Long = System.currentTimeMillis(),
    val botId: String,
    val level: String = "INFO",
    val text: String
)

// ---------------------------------------------------------------------------------------------
// Typed per-module configuration payloads (stored serialized inside BotConfig.moduleConfigJson).
// ---------------------------------------------------------------------------------------------

@Serializable
data class JoinApproverConfig(
    val targetChatIds: List<String> = emptyList(),
    val mode: String = MODE_APPROVE_ALL,
    val delaySec: Int = 0,
    val welcomeDmText: String = ""
) {
    companion object {
        const val MODE_APPROVE_ALL = "APPROVE_ALL"
        const val MODE_DECLINE_ALL = "DECLINE_ALL"
    }
}

@Serializable
data class CleanCopyConfig(
    val sourceChatIds: List<String> = emptyList(),
    val destChatId: String = "",
    /** More destinations; every matching message is copied to the primary and to each of these. */
    val extraDestChatIds: List<String> = emptyList(),
    val stripCaption: Boolean = false,
    val footerText: String = "",
    val requiredHashtags: List<String> = emptyList(),
    val blockedWords: List<String> = emptyList()
)

@Serializable
data class QueuePosterConfig(
    val adminUserIds: List<Long> = emptyList(),
    val targetChatId: String = "",
    /** More chats that receive every post, in addition to [targetChatId]. */
    val extraTargetChatIds: List<String> = emptyList(),
    val postsPerBatch: Int = 1,
    val intervalHours: Int = 24,
    val quietHoursStart: Int = 23,
    val quietHoursEnd: Int = 8,
    val shuffleQueue: Boolean = false,
    /** Fixed interval in minutes; 0 = use [intervalHours]. */
    val intervalMinutes: Int = 0,
    /** Random interval window in minutes (both > 0 and max >= min enables it). */
    val randomMinMinutes: Int = 0,
    val randomMaxMinutes: Int = 0,
    /** `HH:MM-HH:MM`, `none` to disable; blank = legacy [quietHoursStart]/[quietHoursEnd] (whole hours). */
    val quietHours: String = "",
    /** `tags` (only hashtags), `full` or `none`. Applies to photo/video/document posts. */
    val captionMode: String = "tags",
    val extraHashtags: String = "",
    /** Forwarder bot that answers `/fwd` and `/backfill`; required only when several forwarders run. */
    val forwarderBotId: String = ""
)

@Serializable
data class KeywordRule(
    val pattern: String = "",
    val isRegex: Boolean = false,
    val replyText: String = "",
    val cooldownSec: Int = 60
)

@Serializable
data class KeywordResponderConfig(
    val rules: List<KeywordRule> = emptyList(),
    val allowedChatIds: List<String> = emptyList()
)
