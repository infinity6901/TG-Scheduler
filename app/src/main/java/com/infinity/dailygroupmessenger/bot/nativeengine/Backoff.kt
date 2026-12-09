package com.infinity.dailygroupmessenger.bot.nativeengine

/**
 * Capped exponential backoff used while a native bot is reconnecting to the Telegram Bot API.
 * Pure math so it can be validated by unit tests without Android dependencies.
 */
object Backoff {

    const val INITIAL_MS = 2_000L
    const val MAX_MS = 30_000L

    fun next(currentMs: Long): Long {
        val safe = if (currentMs <= 0L) INITIAL_MS else currentMs
        return (safe * 2L).coerceAtMost(MAX_MS)
    }

    /** Crash-restart backoff from the spec: 5s -> 15s -> 30s -> 60s -> 300s. */
    fun crashDelayMs(consecutiveCrashes: Int): Long = when {
        consecutiveCrashes <= 0 -> 5_000L
        consecutiveCrashes == 1 -> 5_000L
        consecutiveCrashes == 2 -> 15_000L
        consecutiveCrashes == 3 -> 30_000L
        consecutiveCrashes == 4 -> 60_000L
        else -> 300_000L
    }
}
