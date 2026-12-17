package com.infinity.dailygroupmessenger.bot.forwarder

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/** One backfill run: which past posts of which sources to forward. */
data class BackfillRequest(
    /** `all`, or the number of newest posts to look at; blank when only dates or ids bound the run. */
    val spec: String = "",
    val fromId: Long = 0L,
    val toId: Long = 0L,
    /** Epoch seconds, inclusive; 0 = unbounded. */
    val fromSec: Long = 0L,
    val toSec: Long = 0L,
    /** Blank = every source; otherwise an @username, a numeric id or part of the title. */
    val source: String = "",
    /** Redo posts an earlier run already handled. */
    val reset: Boolean = false,
    val dryRun: Boolean = false
) {
    val isAll: Boolean get() = spec.isBlank() || spec.equals("all", ignoreCase = true)
    val limit: Int get() = if (isAll) 0 else spec.trim().toIntOrNull() ?: 0
}

data class SourceDesc(val chatId: Long, val title: String, val username: String)

object BackfillParser {

    sealed class Result {
        data class Ok(val request: BackfillRequest) : Result()
        data class Error(val message: String) : Result()
    }

    /** Parses what a person typed. Dates are `YYYY-MM-DD` or `YYYY-MM-DD HH:MM` in [zone]. */
    fun parse(
        spec: String,
        from: String,
        to: String,
        fromId: String,
        toId: String,
        source: String,
        reset: Boolean,
        dryRun: Boolean,
        zone: ZoneId = ZoneId.systemDefault()
    ): Result {
        val s = spec.trim()
        if (s.isNotEmpty() && !s.equals("all", true) && (s.toIntOrNull() ?: 0) <= 0) {
            return Result.Error("The amount must be a positive number or 'all'.")
        }
        val hasBounds = from.isNotBlank() || to.isNotBlank() || fromId.isNotBlank() || toId.isNotBlank()
        if (s.isEmpty() && !hasBounds) return Result.Error("Give an amount (e.g. 50 or all) or a from/to date.")
        val fromSec = parseDate(from, endOfDay = false, zone) ?: if (from.isNotBlank()) return badDate(from) else 0L
        val toSec = parseDate(to, endOfDay = true, zone) ?: if (to.isNotBlank()) return badDate(to) else 0L
        if (fromSec > 0 && toSec > 0 && fromSec > toSec) return Result.Error("'From' must not be later than 'to'.")
        val fid = fromId.trim().ifEmpty { "0" }.toLongOrNull()?.takeIf { it >= 0 }
            ?: return Result.Error("'From id' must be a message number.")
        val tid = toId.trim().ifEmpty { "0" }.toLongOrNull()?.takeIf { it >= 0 }
            ?: return Result.Error("'To id' must be a message number.")
        return Result.Ok(BackfillRequest(s, fid, tid, fromSec, toSec, source.trim(), reset, dryRun))
    }

    private fun badDate(raw: String) = Result.Error("Invalid date '$raw'. Use YYYY-MM-DD or YYYY-MM-DD HH:MM.")

    /** Epoch seconds, or null when blank or invalid. A bare date for an end bound means the end of that day. */
    fun parseDate(raw: String, endOfDay: Boolean, zone: ZoneId): Long? {
        val text = raw.trim().replace('T', ' ')
        if (text.isEmpty()) return null
        return try {
            if (text.length > 10) {
                LocalDateTime.parse(text.replace(' ', 'T')).atZone(zone).toEpochSecond()
            } else {
                val day = LocalDate.parse(text)
                if (endOfDay) day.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1
                else day.atStartOfDay(zone).toEpochSecond()
            }
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** All sources when [wanted] is blank, else those matching a username, numeric id or part of the title. */
    fun matchSources(all: List<SourceDesc>, wanted: String): List<SourceDesc> {
        val w = wanted.trim().lowercase()
        if (w.isEmpty()) return all
        val exact = exactMatches(all, w)
        if (exact.isNotEmpty()) return exact
        // No exact match: a part of a title only counts when it points at one single source.
        return partialMatches(all, w).takeIf { it.size == 1 } ?: emptyList()
    }

    /** Sources a partial title would match when it is ambiguous (more than one and no exact match); else empty. */
    fun ambiguousMatches(all: List<SourceDesc>, wanted: String): List<SourceDesc> {
        val w = wanted.trim().lowercase()
        if (w.isEmpty() || exactMatches(all, w).isNotEmpty()) return emptyList()
        return partialMatches(all, w).takeIf { it.size > 1 } ?: emptyList()
    }

    private fun exactMatches(all: List<SourceDesc>, w: String): List<SourceDesc> {
        val numeric = w.toLongOrNull()
        return all.filter { src ->
            (src.username.isNotEmpty() && w.removePrefix("@") == src.username.lowercase()) ||
                w == src.title.trim().lowercase() ||
                (numeric != null && ForwardFilter.bareChannelId(numeric) == ForwardFilter.bareChannelId(src.chatId))
        }
    }

    private fun partialMatches(all: List<SourceDesc>, w: String): List<SourceDesc> =
        all.filter { w in it.title.lowercase() }

    fun describe(req: BackfillRequest): String {
        val bits = ArrayList<String>()
        bits += when {
            req.fromSec > 0 || req.toSec > 0 -> "dates ${day(req.fromSec)} to ${day(req.toSec)}"
            req.isAll -> "all history"
            else -> "last ${req.spec}"
        }
        if (req.fromId > 0) bits += "from id ${req.fromId}"
        if (req.toId > 0) bits += "up to id ${req.toId}"
        if (req.source.isNotBlank()) bits += "source ${req.source}"
        if (req.reset) bits += "redoing handled posts"
        if (req.dryRun) bits += "DRY RUN"
        return bits.joinToString(", ")
    }

    private fun day(sec: Long): String =
        if (sec <= 0) "…" else java.time.Instant.ofEpochSecond(sec).atZone(ZoneId.systemDefault()).toLocalDate().toString()
}
