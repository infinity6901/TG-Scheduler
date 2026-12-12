package com.infinity.dailygroupmessenger.bot.forwarder

import kotlinx.coroutines.delay

sealed class ApproveOutcome {
    object Approved : ApproveOutcome()
    data class RetryAfter(val seconds: Int) : ApproveOutcome()
    data class Failed(val reason: String) : ApproveOutcome()
}

/** The few things the approver needs from Telegram, so the loop can be tested without TDLib. */
interface JoinRequestApi {
    /** Pending requests, or null when they cannot be read (not an admin, chat not found, ...). */
    suspend fun total(): Int?

    /** Up to [limit] user ids with a pending request, oldest first as Telegram lists them. */
    suspend fun nextPage(limit: Int): List<Long>

    suspend fun approve(userId: Long): ApproveOutcome
}

/**
 * Approves a backlog of join requests slowly (a burst of thousands of joins looks like a raid), one
 * at a time, honouring flood waits, and never retrying a user it already failed on.
 */
class JoinApprover(
    private val api: JoinRequestApi,
    private val delayMs: Long,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val log: (String, String) -> Unit = { _, _ -> }
) {
    data class Result(val approved: Int, val failed: Int, val total: Int, val wanted: Int, val stopped: Boolean)

    /** [limit] 0 means every pending request. */
    suspend fun run(
        limit: Int,
        shouldStop: () -> Boolean,
        onProgress: (approved: Int, wanted: Int) -> Unit = { _, _ -> }
    ): Result {
        val total = api.total() ?: return Result(0, 0, 0, 0, false)
        val wanted = if (limit <= 0) total else minOf(limit, total)
        var approved = 0
        var failed = 0
        val failedIds = HashSet<Long>()
        while (approved < wanted && !shouldStop()) {
            val batch = api.nextPage(PAGE).filter { it !in failedIds }
            if (batch.isEmpty()) break
            for (userId in batch) {
                if (approved >= wanted || shouldStop()) break
                when (val outcome = approveWithRetry(userId)) {
                    ApproveOutcome.Approved -> {
                        approved++
                        if (approved % NOTIFY_EVERY == 0) onProgress(approved, wanted)
                    }
                    is ApproveOutcome.Failed -> {
                        log("WARN", "Could not approve user $userId: ${outcome.reason}")
                        failedIds += userId
                        failed++
                    }
                    is ApproveOutcome.RetryAfter -> Unit // approveWithRetry never returns this
                }
                sleep(delayMs)
            }
        }
        return Result(approved, failed, total, wanted, shouldStop())
    }

    private suspend fun approveWithRetry(userId: Long): ApproveOutcome {
        repeat(MAX_FLOOD_RETRIES) {
            when (val outcome = api.approve(userId)) {
                is ApproveOutcome.RetryAfter -> {
                    log("WARN", "Flood wait while approving joins: sleeping ${outcome.seconds}s")
                    sleep((outcome.seconds + 2) * 1000L)
                }
                else -> return outcome
            }
        }
        return ApproveOutcome.Failed("still rate limited")
    }

    companion object {
        const val PAGE = 100
        const val NOTIFY_EVERY = 100
        const val MAX_FLOOD_RETRIES = 5
    }
}
