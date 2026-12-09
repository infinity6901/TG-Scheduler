package com.infinity.dailygroupmessenger.model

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
    val accounts: List<AccountConfig> = emptyList()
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
