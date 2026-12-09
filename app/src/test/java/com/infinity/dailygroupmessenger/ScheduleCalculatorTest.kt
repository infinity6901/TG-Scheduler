package com.infinity.dailygroupmessenger

import com.infinity.dailygroupmessenger.scheduler.ScheduleCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ScheduleCalculatorTest {

    private val zone = ZoneId.of("Asia/Kolkata")

    @Test
    fun beforeWindowSchedulesTodayInsideBounds() {
        val now = ZonedDateTime.of(2026, 12, 9, 8, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", null, null)
        assertEquals("2026-12-09", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(ZonedDateTime.of(2026, 12, 9, 9, 0, 0, 0, zone)))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 9, 21, 0, 0, 0, zone)))
    }

    @Test
    fun midWindowSchedulesBetweenNowAndEnd() {
        val now = ZonedDateTime.of(2026, 12, 9, 17, 30, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", null, null)
        assertEquals("2026-12-09", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(now))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 9, 21, 0, 0, 0, zone)))
    }

    @Test
    fun alreadySentTodaySchedulesTomorrow() {
        val now = ZonedDateTime.of(2026, 12, 9, 14, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", "2026-12-09", null)
        assertEquals("2026-12-10", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(ZonedDateTime.of(2026, 12, 10, 9, 0, 0, 0, zone)))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 10, 21, 0, 0, 0, zone)))
    }

    @Test
    fun overnightWindowSpansMidnight() {
        val now = ZonedDateTime.of(2026, 12, 9, 21, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "22:00", "02:00", null, null)
        assertEquals("2026-12-09", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(ZonedDateTime.of(2026, 12, 9, 22, 0, 0, 0, zone)))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 10, 2, 0, 0, 0, zone)))
    }

    @Test
    fun overnightWindowAfterMidnightUsesActiveWindow() {
        val now = ZonedDateTime.of(2026, 12, 10, 1, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "22:00", "02:00", null, null)
        assertEquals("2026-12-09", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(now))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 10, 2, 0, 0, 0, zone)))
    }

    @Test
    fun templateExpandsDateAndDay() {
        val now = ZonedDateTime.of(2026, 12, 9, 10, 0, 0, 0, zone)
        val expanded = ScheduleCalculator.expandMessageTemplate("Check-in {date} ({day})", now, Locale.ENGLISH)
        assertTrue(expanded.contains("2026-12-09"))
        assertTrue(expanded.contains("Wednesday"))
    }

    @Test
    fun overnightWindowAfterMidnightAlreadySentYesterdaySchedulesTodaysWindow() {
        val now = ZonedDateTime.of(2026, 12, 10, 1, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "22:00", "02:00", "2026-12-09", null)
        assertEquals("2026-12-10", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(ZonedDateTime.of(2026, 12, 10, 22, 0, 0, 0, zone)))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 11, 2, 0, 0, 0, zone)))
    }

    @Test
    fun savedPlanInsideWindowIsReused() {
        val now = ZonedDateTime.of(2026, 12, 9, 8, 0, 0, 0, zone)
        val saved = ZonedDateTime.of(2026, 12, 9, 15, 30, 0, 0, zone).toInstant().toEpochMilli()
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", null, saved)
        assertEquals("2026-12-09", plan.runDay)
        assertEquals(saved, plan.epochMs)
    }

    @Test
    fun savedPlanOutsideWindowIsRepicked() {
        val now = ZonedDateTime.of(2026, 12, 9, 8, 0, 0, 0, zone)
        val stale = ZonedDateTime.of(2026, 12, 9, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", null, stale)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(plan.epochMs != stale)
        assertTrue(!chosen.isBefore(ZonedDateTime.of(2026, 12, 9, 9, 0, 0, 0, zone)))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 9, 21, 0, 0, 0, zone)))
    }

    @Test
    fun afterWindowEndSchedulesTomorrow() {
        val now = ZonedDateTime.of(2026, 12, 9, 22, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "21:00", null, null)
        assertEquals("2026-12-10", plan.runDay)
    }

    @Test
    fun invalidTimesAreRejected() {
        assertFalse(ScheduleCalculator.isValidTime("25:00"))
        assertFalse(ScheduleCalculator.isValidTime("12:60"))
        assertFalse(ScheduleCalculator.isValidTime("abc"))
        assertFalse(ScheduleCalculator.isValidTime("9"))
        assertFalse(ScheduleCalculator.isValidTime(""))
        assertTrue(ScheduleCalculator.isValidTime("09:00"))
        assertTrue(ScheduleCalculator.isValidTime("9:05"))
        assertTrue(ScheduleCalculator.isValidTime("23:59:59"))
    }

    @Test
    fun endOfDayTwentyFourHundredRunsUntilMidnight() {
        assertTrue(ScheduleCalculator.isValidTime("24:00"))
        val now = ZonedDateTime.of(2026, 12, 9, 20, 0, 0, 0, zone)
        val plan = ScheduleCalculator.resolveNextRun(now, "09:00", "24:00", null, null)
        assertEquals("2026-12-09", plan.runDay)
        val chosen = Instant.ofEpochMilli(plan.epochMs).atZone(zone)
        assertTrue(!chosen.isBefore(now))
        assertTrue(!chosen.isAfter(ZonedDateTime.of(2026, 12, 10, 0, 0, 0, 0, zone)))
    }
}
