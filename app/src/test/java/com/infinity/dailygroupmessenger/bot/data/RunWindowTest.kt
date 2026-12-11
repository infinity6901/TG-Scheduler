package com.infinity.dailygroupmessenger.bot.data

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class RunWindowTest {
    private val zone = ZoneId.of("UTC")
    private fun at(h: Int, m: Int = 0, day: Int = 10) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, zone)

    @Test
    fun parsesValidAndRejectsInvalid() {
        assertNotNull(RunWindow.parse("08:00-23:00"))
        assertNotNull(RunWindow.parse(" 8:05 - 9:10 "))
        assertNull(RunWindow.parse("08:00-08:00"))
        assertNull(RunWindow.parse("24:00-01:00"))
        assertNull(RunWindow.parse("08:60-09:00"))
        assertNull(RunWindow.parse("abc"))
        assertNull(RunWindow.parse(""))
        assertTrue(RunWindow.isValidOrBlank(""))
        assertFalse(RunWindow.isValidOrBlank("nope"))
    }

    @Test
    fun sameDayWindowContains() {
        val w = RunWindow.parse("08:00-23:00")!!
        assertTrue(w.contains(at(8)))
        assertTrue(w.contains(at(22, 59)))
        assertFalse(w.contains(at(23)))
        assertFalse(w.contains(at(7, 59)))
    }

    @Test
    fun overnightWindowContains() {
        val w = RunWindow.parse("22:00-06:00")!!
        assertTrue(w.contains(at(23)))
        assertTrue(w.contains(at(0)))
        assertTrue(w.contains(at(5, 59)))
        assertFalse(w.contains(at(6)))
        assertFalse(w.contains(at(12)))
    }

    @Test
    fun nextBoundaryIsStrictlyAfterNow() {
        val w = RunWindow.parse("08:00-23:00")!!
        assertEquals(at(8).toInstant().toEpochMilli(), w.nextBoundaryMs(at(3)))
        assertEquals(at(23).toInstant().toEpochMilli(), w.nextBoundaryMs(at(8)))
        assertEquals(at(8, day = 11).toInstant().toEpochMilli(), w.nextBoundaryMs(at(23)))
    }

    @Test
    fun overnightNextBoundary() {
        val w = RunWindow.parse("22:00-06:00")!!
        assertEquals(at(6, day = 11).toInstant().toEpochMilli(), w.nextBoundaryMs(at(23, day = 10).plusMinutes(30)))
        assertEquals(at(22).toInstant().toEpochMilli(), w.nextBoundaryMs(at(12)))
    }
}
