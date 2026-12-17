package com.infinity.dailygroupmessenger.scheduler

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.random.Random

data class PlannedRun(
    val runDay: String,
    val epochMs: Long
)

object ScheduleCalculator {

    fun parseLocalTime(hhmm: String): LocalTime {
        val trimmed = hhmm.trim()
        // "24:00" means end of day; as a window end it is midnight, i.e. a window that runs until 00:00.
        if (trimmed == "24:00" || trimmed == "24:00:00") return LocalTime.MIDNIGHT
        val parts = trimmed.split(":")
        require(parts.size in 2..3) { "Invalid HH:MM time: $hhmm" }
        val h = parts[0].toInt()
        val m = parts[1].toInt()
        val s = if (parts.size == 3) parts[2].toInt() else 0
        return LocalTime.of(h, m, s)
    }

    fun isValidTime(hhmm: String): Boolean = runCatching { parseLocalTime(hhmm) }.isSuccess

    /** A window START may not be "24:00" (that value only makes sense as an end-of-day boundary). */
    fun isValidStartTime(hhmm: String): Boolean {
        val trimmed = hhmm.trim()
        return trimmed != "24:00" && trimmed != "24:00:00" && isValidTime(trimmed)
    }

    /**
     * The window day a run started NOW belongs to: during the after-midnight part of an overnight
     * window (e.g. 01:00 inside 22:00-02:00) that is yesterday, otherwise today.
     */
    fun currentWindowDay(now: ZonedDateTime, windowStart: String, windowEnd: String): LocalDate {
        val startT = parseLocalTime(windowStart)
        val endT = parseLocalTime(windowEnd)
        val today = now.toLocalDate()
        if (endT.isAfter(startT)) return today
        val yesterday = today.minusDays(1)
        val (_, endYesterday) = windowBounds(yesterday, startT, endT, now.zone)
        return if (now.isBefore(endYesterday)) yesterday else today
    }

    fun expandMessageTemplate(
        template: String,
        now: ZonedDateTime = ZonedDateTime.now(),
        locale: Locale = Locale.getDefault()
    ): String {
        val dayName = now.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
        return template
            .replace("{date}", now.toLocalDate().toString())
            .replace("{day}", dayName)
    }

    fun windowBounds(
        day: LocalDate,
        startTime: LocalTime,
        endTime: LocalTime,
        zone: ZoneId
    ): Pair<ZonedDateTime, ZonedDateTime> {
        val start = ZonedDateTime.of(day, startTime, zone)
        var end = ZonedDateTime.of(day, endTime, zone)
        if (!end.isAfter(start)) {
            end = end.plusDays(1)
        }
        return start to end
    }

    fun resolveNextRun(
        now: ZonedDateTime,
        windowStart: String,
        windowEnd: String,
        lastSentDay: String?,
        savedPlannedEpochMs: Long?
    ): PlannedRun {
        val zone = now.zone
        val startT = parseLocalTime(windowStart)
        val endT = parseLocalTime(windowEnd)
        val today = now.toLocalDate()
        val todayStr = today.toString()
        val isOvernight = !endT.isAfter(startT)

        // Check if we are currently inside yesterday's overnight window (e.g. 01:00 inside 22:00-02:00)
        val yesterday = today.minusDays(1)
        val yesterdayStr = yesterday.toString()
        val (startYesterday, endYesterday) = windowBounds(yesterday, startT, endT, zone)
        val (startToday, endToday) = windowBounds(today, startT, endT, zone)

        val (runDay, effectiveStart, effectiveEnd) = when {
            isOvernight && lastSentDay != yesterdayStr && now.isBefore(endYesterday) -> {
                val effStart = if (now.isAfter(startYesterday)) now else startYesterday
                Triple(yesterdayStr, effStart, endYesterday)
            }
            lastSentDay != todayStr && now.isBefore(endToday) -> {
                val effStart = if (now.isAfter(startToday)) now else startToday
                Triple(todayStr, effStart, endToday)
            }
            else -> {
                val tomorrow = today.plusDays(1)
                val (sTom, eTom) = windowBounds(tomorrow, startT, endT, zone)
                Triple(tomorrow.toString(), sTom, eTom)
            }
        }

        if (savedPlannedEpochMs != null) {
            val saved = Instant.ofEpochMilli(savedPlannedEpochMs).atZone(zone)
            if (!saved.isBefore(effectiveStart) && !saved.isAfter(effectiveEnd)) {
                return PlannedRun(runDay, savedPlannedEpochMs)
            }
        }

        val startMs = effectiveStart.toInstant().toEpochMilli()
        val endMs = effectiveEnd.toInstant().toEpochMilli()
        val chosenMs = if (endMs <= startMs) {
            startMs
        } else {
            Random.nextLong(startMs, endMs + 1)
        }
        return PlannedRun(runDay, chosenMs)
    }
}
