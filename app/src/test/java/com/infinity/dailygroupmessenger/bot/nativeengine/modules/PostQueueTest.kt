package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PostQueueTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun queue(name: String = "queue.json") =
        PostQueue(java.io.File(tmp.root, name))

    @Test
    fun `posts are added and counted`() {
        val q = queue()
        q.add(QueuedPost("chat-a", 1))
        q.add(QueuedPost("chat-a", 2))
        assertEquals(2, q.size())
        assertEquals(listOf(1L, 2L), q.snapshot().map { it.messageId })
    }

    @Test
    fun `takeNext removes exactly the requested posts in fifo order`() {
        val q = queue()
        (1L..5L).forEach { q.add(QueuedPost("chat-a", it)) }
        val batch = q.takeNext(2, shuffle = false)
        assertEquals(listOf(1L, 2L), batch.map { it.messageId })
        assertEquals(3, q.size())
        assertEquals(listOf(3L, 4L, 5L), q.snapshot().map { it.messageId })
    }

    @Test
    fun `shuffle returns the requested count without losing posts`() {
        val q = queue()
        (1L..10L).forEach { q.add(QueuedPost("chat-a", it)) }
        val batch = q.takeNext(4, shuffle = true)
        assertEquals(4, batch.size)
        assertEquals(6, q.size())
        assertEquals(4, batch.map { it.messageId }.distinct().size)
    }

    @Test
    fun `takeNext on an empty queue returns an empty list`() {
        assertTrue(queue().takeNext(3, shuffle = true).isEmpty())
    }

    @Test
    fun `clear empties the queue and returns the removed count`() {
        val q = queue()
        repeat(3) { q.add(QueuedPost("chat-a", it.toLong())) }
        assertEquals(3, q.clear())
        assertEquals(0, q.size())
    }

    @Test
    fun `queue survives a process restart`() {
        val file = java.io.File(tmp.root, "persisted.json")
        PostQueue(file).apply {
            add(QueuedPost("chat-a", 11, mediaGroupId = "g1"))
            add(QueuedPost("chat-b", 12))
        }

        val reloaded = PostQueue(file)
        assertEquals(2, reloaded.size())
        assertEquals("g1", reloaded.snapshot().first().mediaGroupId)
        assertEquals("chat-b", reloaded.snapshot().last().fromChatId)
    }
}

class PostQueueDedupeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun post(id: Long, vararg keys: String) =
        QueuedPost("c", id, media = listOf(MediaRef("photo", "f$id")), keys = keys.toList())

    @Test
    fun `enqueue rejects a repeated dedupe key even after the post was taken`() {
        val q = PostQueue(java.io.File(tmp.root, "q.json"))
        assertTrue(q.enqueue(post(1, "fuid:a")))
        assertTrue(!q.enqueue(post(2, "fuid:a")))
        q.takeNext(1, false)
        assertTrue(!q.enqueue(post(3, "fuid:a")))
    }

    @Test
    fun `clear forgets keys so cleared posts can be queued again`() {
        val q = PostQueue(java.io.File(tmp.root, "q.json"))
        q.enqueue(post(1, "fuid:a"))
        assertEquals(1, q.clear())
        assertTrue(q.enqueue(post(2, "fuid:a")))
    }

    @Test
    fun `failed posts are parked and retry puts them back`() {
        val q = PostQueue(java.io.File(tmp.root, "q.json"))
        q.enqueue(post(1, "k1"))
        val taken = q.takeNext(1, false).single()
        q.markFailed(taken)
        assertEquals(1, q.stats().failed)
        assertEquals(0, q.size())
        assertEquals(1, q.requeueFailed())
        assertEquals(1, q.size())
    }

    @Test
    fun `state and keys survive restart and the old list format still loads`() {
        val file = java.io.File(tmp.root, "q.json")
        PostQueue(file).apply { enqueue(post(1, "k1")); markPosted() }
        val reloaded = PostQueue(file)
        assertTrue(!reloaded.enqueue(post(2, "k1")))
        assertEquals(1, reloaded.stats().posted)

        val legacy = java.io.File(tmp.root, "legacy.json")
        legacy.writeText("""[{"fromChatId":"c","messageId":5}]""")
        assertEquals(5L, PostQueue(legacy).snapshot().single().messageId)
    }
}

class PostQueueInflightTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `posts taken but never acknowledged return to the queue after a restart`() {
        val file = java.io.File(tmp.root, "q.json")
        val q = PostQueue(file)
        q.add(QueuedPost("c", 1))
        q.add(QueuedPost("c", 2))
        val taken = q.takeNext(2, false) // process "dies" before posting
        assertEquals(2, taken.size)
        assertEquals(0, q.size())

        val reloaded = PostQueue(file)
        assertEquals(listOf(1L, 2L), reloaded.snapshot().map { it.messageId })
    }

    @Test
    fun `acknowledged posts do not come back`() {
        val file = java.io.File(tmp.root, "q.json")
        val q = PostQueue(file)
        q.add(QueuedPost("c", 1))
        q.add(QueuedPost("c", 2))
        val taken = q.takeNext(2, false)
        q.markPosted(taken[0])
        q.release(taken[1])
        val reloaded = PostQueue(file)
        assertEquals(listOf(2L), reloaded.snapshot().map { it.messageId })
    }

    @Test
    fun `add refuses posts beyond the pending cap`() {
        val q = PostQueue(java.io.File(tmp.root, "cap.json"), maxPending = 2)
        assertTrue(q.add(QueuedPost("c", 1)))
        assertTrue(q.add(QueuedPost("c", 2)))
        assertEquals(false, q.add(QueuedPost("c", 3)))
        assertEquals(EnqueueResult.FULL, q.enqueueResult(QueuedPost("c", 4, keys = listOf("k"))))
        assertEquals(2, q.size())
    }

    @Test
    fun `chunk progress of an in-flight post survives a restart`() {
        val file = java.io.File(tmp.root, "progress.json")
        val q = PostQueue(file)
        q.add(QueuedPost("c", 1))
        val taken = q.takeNext(1, shuffle = false).single()
        q.updateInflight(taken, taken.copy(sentChunks = mapOf("t1" to 2)))
        val reloaded = PostQueue(file)
        assertEquals(mapOf("t1" to 2), reloaded.snapshot().single().sentChunks)
    }

    @Test
    fun `release keeps the recorded progress`() {
        val q = queue("release.json")
        q.add(QueuedPost("c", 1))
        val taken = q.takeNext(1, shuffle = false).single()
        val updated = q.updateInflight(taken, taken.copy(sentChunks = mapOf("t1" to 1)))
        q.release(updated.copy(partialRetries = 1))
        val back = q.snapshot().single()
        assertEquals(1, back.partialRetries)
        assertEquals(mapOf("t1" to 1), back.sentChunks)
    }
}
