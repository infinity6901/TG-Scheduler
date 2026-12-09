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
