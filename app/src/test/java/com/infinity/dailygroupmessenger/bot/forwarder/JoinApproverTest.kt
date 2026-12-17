package com.infinity.dailygroupmessenger.bot.forwarder

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JoinApproverTest {

    private class FakeApi(
        pending: List<Long>,
        private val onApprove: (Long, Int) -> ApproveOutcome = { _, _ -> ApproveOutcome.Approved }
    ) : JoinRequestApi {
        val queue = pending.toMutableList()
        val approvedIds = ArrayList<Long>()
        private val attempts = HashMap<Long, Int>()
        var readable = true

        override suspend fun total(): Int? = if (readable) queue.size else null
        override suspend fun nextPage(limit: Int): List<Long> = queue.take(limit)
        override suspend fun approve(userId: Long): ApproveOutcome {
            val n = attempts.merge(userId, 1, Int::plus) ?: 1
            val outcome = onApprove(userId, n)
            if (outcome == ApproveOutcome.Approved) {
                queue.remove(userId)
                approvedIds += userId
            }
            return outcome
        }
    }

    private fun approver(api: JoinRequestApi, sleeps: MutableList<Long> = ArrayList()) =
        JoinApprover(api, delayMs = 1_500L, sleep = { sleeps += it })

    @Test
    fun approvesUpToTheLimitInOrder() = runBlocking {
        val api = FakeApi((1L..10L).toList())
        val r = approver(api).run(limit = 3, shouldStop = { false })
        assertEquals(3, r.approved)
        assertEquals(listOf(1L, 2L, 3L), api.approvedIds)
        assertEquals(7, api.queue.size)
    }

    @Test
    fun zeroLimitMeansEverything() = runBlocking {
        val api = FakeApi((1L..250L).toList())
        val r = approver(api).run(limit = 0, shouldStop = { false })
        assertEquals(250, r.approved)
        assertEquals(250, r.total)
        assertTrue(api.queue.isEmpty())
    }

    @Test
    fun pausesBetweenEveryApproval() = runBlocking {
        val sleeps = ArrayList<Long>()
        approver(FakeApi(listOf(1L, 2L, 3L)), sleeps).run(0, { false })
        assertEquals(listOf(1_500L, 1_500L, 1_500L), sleeps)
    }

    @Test
    fun aFailedUserIsNotRetriedAndDoesNotStopTheRun() = runBlocking {
        val api = FakeApi(listOf(1L, 2L, 3L), onApprove = { id, _ ->
            if (id == 2L) ApproveOutcome.Failed("USER_CHANNELS_TOO_MUCH") else ApproveOutcome.Approved
        })
        val r = approver(api).run(0, { false })
        assertEquals(2, r.approved)
        assertEquals(1, r.failed)
        assertEquals(listOf(1L, 3L), api.approvedIds)
    }

    @Test
    fun floodWaitSleepsThenRetriesTheSameUser() = runBlocking {
        val sleeps = ArrayList<Long>()
        val api = FakeApi(listOf(1L), onApprove = { _, attempt ->
            if (attempt == 1) ApproveOutcome.RetryAfter(30) else ApproveOutcome.Approved
        })
        val r = approver(api, sleeps).run(0, { false })
        assertEquals(1, r.approved)
        assertTrue(sleeps.contains(32_000L))
    }

    @Test
    fun stopRequestEndsAfterTheCurrentUser() = runBlocking {
        val api = FakeApi((1L..10L).toList())
        var stop = false
        val r = approver(api).run(0, { stop }, onProgress = { _, _ -> })
        assertEquals(10, r.approved)
        val api2 = FakeApi((1L..10L).toList(), onApprove = { id, _ ->
            if (id == 4L) stop = true
            ApproveOutcome.Approved
        })
        stop = false
        val r2 = approver(api2).run(0, { stop })
        assertEquals(4, r2.approved)
        assertTrue(r2.stopped)
    }

    @Test
    fun unreadableRequestsGiveAnEmptyResult() = runBlocking {
        val api = FakeApi(listOf(1L)).also { it.readable = false }
        val r = approver(api).run(0, { false })
        assertEquals(0, r.approved)
        assertEquals(0, r.total)
    }

    /** A cursor-aware fake: users are listed by ascending id, and a page starts after the cursor. */
    private class CursorApi(
        pending: List<Long>,
        private val failIds: Set<Long> = emptySet(),
        private val floodForever: Boolean = false
    ) : JoinRequestApi {
        val queue = pending.toMutableList()
        val approvedIds = ArrayList<Long>()
        var pageError: String? = null
        var pageCalls = 0
        override suspend fun total(): Int? = queue.size
        override suspend fun nextPage(limit: Int): List<Long> = queue.take(limit)
        override suspend fun page(limit: Int, after: JoinCursor?): JoinPage {
            pageCalls++
            pageError?.let { return JoinPage(emptyList(), null, it) }
            val ids = queue.filter { after == null || it > after.userId }.take(limit)
            return JoinPage(ids, ids.lastOrNull()?.let { JoinCursor(it, it.toInt()) })
        }
        override suspend fun approve(userId: Long): ApproveOutcome = when {
            floodForever -> ApproveOutcome.RetryAfter(1)
            userId in failIds -> ApproveOutcome.Failed("nope")
            else -> { queue.remove(userId); approvedIds += userId; ApproveOutcome.Approved }
        }
    }

    @Test
    fun paginatesPastMoreThanAPageOfFailedUsers() = runBlocking {
        val failing = (1L..150L).toSet()
        val api = CursorApi((1L..300L).toList(), failIds = failing)
        val r = approver(api).run(limit = 0, shouldStop = { false })
        assertEquals(150, r.failed)
        assertEquals(150, r.approved)
        assertEquals((151L..300L).toList(), api.approvedIds)
    }

    @Test
    fun persistentFloodLimitAbortsWithoutBlamingUsers() = runBlocking {
        val api = CursorApi(listOf(1L, 2L, 3L), floodForever = true)
        val r = approver(api).run(0, { false })
        assertTrue(r.rateLimited)
        assertEquals(0, r.failed)
        assertEquals(0, r.approved)
    }

    @Test
    fun fetchErrorIsReportedNotTreatedAsDone() = runBlocking {
        val api = CursorApi(listOf(1L, 2L)).also { it.pageError = "CHAT_ADMIN_REQUIRED" }
        val r = approver(api).run(0, { false })
        assertEquals("CHAT_ADMIN_REQUIRED", r.error)
        assertEquals(0, r.approved)
    }
}
