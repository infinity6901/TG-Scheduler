package com.infinity.dailygroupmessenger.bot.data

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * A daily run window such as `08:00-23:00` or, wrapping midnight, `22:00-06:00`. The start is
 * inclusive and the end exclusive. Equal start and end is not a window.
 */
class RunWindow private constructor(private val startMinute: Int, private val endMinute: Int) {

    fun contains(minuteOfDay: Int): Boolean =
        if (startMinute < endMinute) minuteOfDay in startMinute until endMinute
        else minuteOfDay >= startMinute || minuteOfDay < endMinute

    fun contains(now: ZonedDateTime): Boolean = contains(now.hour * 60 + now.minute)

    /** Epoch millis of the next window start or end strictly after [now]. */
    fun nextBoundaryMs(now: ZonedDateTime): Long {
        val zone = now.zone
        val today: LocalDate = now.toLocalDate()
        return listOf(today, today.plusDays(1))
            .flatMap { day -> listOf(startMinute, endMinute).map { minute -> at(day, minute, zone) } }
            .filter { it.isAfter(now) }
            .minOf { it.toInstant().toEpochMilli() }
    }

    private fun at(day: LocalDate, minute: Int, zone: java.time.ZoneId): ZonedDateTime =
        ZonedDateTime.of(day, LocalTime.of(minute / 60, minute % 60), zone)

    override fun toString(): String = "%02d:%02d-%02d:%02d".format(startMinute / 60, startMinute % 60, endMinute / 60, endMinute % 60)

    companion object {
        private val PATTERN = Regex("""(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})""")

        /** @return null for blank text or anything that is not a valid `HH:MM-HH:MM` window. */
        fun parse(text: String): RunWindow? {
            val match = PATTERN.matchEntire(text.trim()) ?: return null
            val (h1, m1, h2, m2) = match.destructured
            val start = minuteOf(h1.toInt(), m1.toInt()) ?: return null
            val end = minuteOf(h2.toInt(), m2.toInt()) ?: return null
            return if (start == end) null else RunWindow(start, end)
        }

        /** Blank means "no window", which is valid. */
        fun isValidOrBlank(text: String): Boolean = text.isBlank() || parse(text) != null

        private fun minuteOf(hour: Int, minute: Int): Int? =
            if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
    }
}

/** The bot's parsed run window, or null when it has none (or an unreadable one). */
val BotConfig.window: RunWindow? get() = RunWindow.parse(runWindow)

/** False only when the bot has a window and [now] is outside it. */
fun BotConfig.windowAllows(now: ZonedDateTime = ZonedDateTime.now()): Boolean =
    window?.contains(now) ?: true
