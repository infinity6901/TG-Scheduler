package com.infinity.dailygroupmessenger.bot.pythonengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotPoolTest {
    // "Aa" and "BB" share a String.hashCode(), so they prefer the same slot.
    private val a = "Aa"
    private val b = "BB"

    @Test
    fun collidingBotsGetDifferentSlots() {
        assertEquals(a.hashCode(), b.hashCode())
        val pool = SlotPool(4)
        val first = pool.lease(a)
        val second = pool.lease(b)
        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first, second)
    }

    @Test
    fun fullPoolReturnsNullAndReleaseFreesASlot() {
        val pool = SlotPool(2)
        assertNotNull(pool.lease("x1"))
        assertNotNull(pool.lease("x2"))
        assertNull(pool.lease("x3"))
        pool.release("x1")
        assertNotNull(pool.lease("x3"))
    }

    @Test
    fun leaseIsStableWhileHeldAndPrefersHashSlotAfterRelease() {
        val pool = SlotPool(4)
        val slot = pool.lease("bot-1")
        assertEquals(slot, pool.lease("bot-1"))
        assertEquals(1, pool.inUse())
        pool.release("bot-1")
        assertEquals(slot, pool.lease("bot-1"))
    }

    @Test
    fun minValueHashDoesNotProduceNegativeSlot() {
        // "polygenelubricants".hashCode() == Int.MIN_VALUE
        val slot = SlotPool(4).lease("polygenelubricants")
        assertTrue(slot != null && slot in 0..3)
    }

    @Test
    fun `a restarted bot returns to the slot it last used`() {
        val pool = SlotPool(4)
        val first = pool.lease(a)!!
        pool.release(a)
        // Another bot takes a's preferred slot while it is stopped.
        val other = pool.lease(b)!!
        pool.release(b)
        assertEquals(first, pool.lease(a))
        assertNotNull(other)
    }
}
