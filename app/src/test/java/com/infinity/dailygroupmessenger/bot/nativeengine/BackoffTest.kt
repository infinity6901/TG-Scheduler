package com.infinity.dailygroupmessenger.bot.nativeengine

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {

    @Test
    fun `exponential backoff doubles and caps at thirty seconds`() {
        assertEquals(2_000L, Backoff.next(1_000L))
        assertEquals(4_000L, Backoff.next(2_000L))
        assertEquals(8_000L, Backoff.next(4_000L))
        assertEquals(30_000L, Backoff.next(20_000L))
        assertEquals(30_000L, Backoff.next(60_000L))
    }

    @Test
    fun `crash restart delays follow the spec ladder`() {
        assertEquals(5_000L, Backoff.crashDelayMs(1))
        assertEquals(15_000L, Backoff.crashDelayMs(2))
        assertEquals(30_000L, Backoff.crashDelayMs(3))
        assertEquals(60_000L, Backoff.crashDelayMs(4))
        assertEquals(300_000L, Backoff.crashDelayMs(5))
        assertEquals(300_000L, Backoff.crashDelayMs(9))
    }
}
