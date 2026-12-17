package com.infinity.dailygroupmessenger.bot.forwarder

import kotlinx.coroutines.delay

sealed class ApproveOutcome {
    object Approved : ApproveOutcome()
    data class RetryAfter(val seconds: Int) : ApproveOutcome()
    data class Failed(val reason: String) : ApproveOutcome()
}

/** Where the next page of pending requests starts: just after the last request of the previous page. */
data class JoinCursor(val userId: Long, val date: Int)

/** One page of pending requests; [error] is set when the page could not be fetched (not the same as "no more"). */
data class JoinPage(val userIds: List<Long>, val next: JoinCursor? = null, val error: String? = null)

/** The few things the approver needs from Telegram, so the loop can be tested without TDLib. */
interface JoinRequestApi {
    /** Pending requests, or null when they cannot be read (not an admin, chat not found, ...). */
    suspend fun total(): Int?

    /** Up to [limit] user ids with a pending request, oldest first as Telegram lists them. */
    suspend fun nextPage(limit: Int): List<Long>

    suspend fun approve(userId: Long): ApproveOutcome

    /**
     * Pending requests after [after] (null = from the start). The default has no cursor support: it returns the
     * head of the list, and the approver then skips users it already failed on.
     */
    suspend fun page(limit: Int, after: JoinCursor?): JoinPage = JoinPage(nextPage(limit))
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
    data class Result(
        val approved: Int,
        val failed: Int,
        val total: Int,
        val wanted: Int,
        val stopped: Boolean,
        /** Telegram kept answering with a flood wait; the run was aborted without blaming any user. */
        val rateLimited: Boolean = false,
        /** Set when the pending list could not be read mid-run; the result is partial. */
        val error: String = ""
    )

    /** [limit] 0 means every pending request. */
    suspend fun run(
        limit: Int,
        shouldStop: () -> Boolean,
        onProgress: (approved: Int, wanted: Int) -> Unit = { _, _ -> }
    ): Result {
        val total = api.total()
            ?: return Result(0, 0, 0, 0, false, error = "could not read the pending join requests")
        val wanted = if (limit <= 0) total else minOf(limit, total)
        var approved = 0
        var failed = 0
        val failedIds = HashSet<Long>()
        var cursor: JoinCursor? = null
        while (approved < wanted && !shouldStop()) {
            val page = api.page(PAGE, cursor)
            if (page.error != null) {
                log("WARN", "Could not read the join requests: ${page.error}")
                return Result(approved, failed, total, wanted, false, error = page.error)
            }
            if (page.userIds.isEmpty()) break // nothing more pending
            val batch = page.userIds.filter { it !in failedIds }
            // Without a cursor the same head of the list comes back; stop when it holds only known failures.
            if (batch.isEmpty() && page.next == null) break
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
                    is ApproveOutcome.RetryAfter -> {
                        log("WARN", "Still rate limited after $MAX_FLOOD_RETRIES waits; stopping the run.")
                        return Result(approved, failed, total, wanted, shouldStop(), rateLimited = true)
                    }
                }
                sleep(delayMs)
            }
            cursor = page.next
        }
        return Result(approved, failed, total, wanted, shouldStop())
    }

    /** Returns Approved/Failed, or RetryAfter when the flood limit persisted through every retry. */
    private suspend fun approveWithRetry(userId: Long): ApproveOutcome {
        var last = ApproveOutcome.RetryAfter(5)
        repeat(MAX_FLOOD_RETRIES) {
            when (val outcome = api.approve(userId)) {
                is ApproveOutcome.RetryAfter -> {
                    last = outcome
                    log("WARN", "Flood wait while approving joins: sleeping ${outcome.seconds}s")
                    sleep((outcome.seconds + 2) * 1000L)
                }
                else -> return outcome
            }
        }
        return last
    }

    companion object {
        const val PAGE = 100
        const val NOTIFY_EVERY = 100
        const val MAX_FLOOD_RETRIES = 5
    }
}
