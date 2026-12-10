package com.infinity.dailygroupmessenger.bot.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CrashBackoffTest {
    @Test
    fun followsScheduleThenHaltsOnSixthCrashInWindow() {
        var now = 0L
        val b = CrashBackoff(clock = { now })
        val delays = (1..5).map { now += 1_000; b.onCrash() }
        assertEquals(listOf(5_000L, 15_000L, 30_000L, 60_000L, 300_000L), delays)
        now += 1_000
        assertNull(b.onCrash())
    }

    @Test
    fun oldCrashesAgeOutOfWindow() {
        var now = 0L
        val b = CrashBackoff(clock = { now })
        repeat(5) { now += 1_000; b.onCrash() }
        now += CrashBackoff.WINDOW_MS + 10_000
        assertEquals(5_000L, b.onCrash())
    }

    @Test
    fun resetClearsHistory() {
        var now = 0L
        val b = CrashBackoff(clock = { now })
        repeat(3) { now += 1; b.onCrash() }
        b.reset()
        assertEquals(5_000L, b.onCrash())
    }
}
