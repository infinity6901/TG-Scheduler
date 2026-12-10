package com.infinity.dailygroupmessenger.bot.runtime

/**
 * Crash-restart policy: capped exponential backoff (5s, 15s, 30s, 60s, 300s). More than
 * [maxCrashes] crashes inside [windowMs] halts restarts, so a broken bot cannot drain the battery.
 * The delays and clock are injectable for tests.
 */
class CrashBackoff(
    private val delaysMs: LongArray = DELAYS_MS,
    private val maxCrashes: Int = MAX_CRASHES,
    private val windowMs: Long = WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val crashTimes = ArrayDeque<Long>()

    /** Records a crash. Returns the delay before the next attempt, or null when restarts must stop. */
    @Synchronized
    fun onCrash(): Long? {
        val now = clock()
        crashTimes.addLast(now)
        while (crashTimes.isNotEmpty() && now - crashTimes.first() > windowMs) crashTimes.removeFirst()
        val count = crashTimes.size
        if (count > maxCrashes) return null
        return delaysMs[minOf(count - 1, delaysMs.lastIndex)]
    }

    @Synchronized
    fun reset() = crashTimes.clear()

    companion object {
        val DELAYS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 300_000L)
        const val MAX_CRASHES = 5
        const val WINDOW_MS = 10 * 60_000L
    }
}
