package com.infinity.dailygroupmessenger.bot.forwarder

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwarderBackfillTest {
    private val utc = ZoneId.of("UTC")

    private fun parse(
        spec: String = "", from: String = "", to: String = "", fromId: String = "", toId: String = "",
        source: String = "", reset: Boolean = false, dry: Boolean = false
    ) = BackfillParser.parse(spec, from, to, fromId, toId, source, reset, dry, utc)

    @Test
    fun rangesMergeOverlappingAndTouchingAndSkipDone() {
        val s = ForwarderState()
            .withCovered(1, 10, 20)
            .withCovered(1, 21, 30)
            .withCovered(1, 50, 60)
            .withCovered(1, 15, 22)
        assertEquals(listOf(listOf(10L, 30L), listOf(50L, 60L)), s.ranges["1"])
        assertTrue(s.isHandled(1, 25))
        assertTrue(s.isCovered(1, 50))
        assertFalse(s.isCovered(1, 40))
        assertFalse(s.isCovered(2, 25))
    }

    @Test
    fun withoutProgressForgetsOnlyTheGivenSources() {
        val s = ForwarderState().withCovered(1, 1, 5).withCovered(2, 1, 5).markHandled(1, listOf(3L))
        val cleared = s.withoutProgress(listOf(1L))
        assertFalse(cleared.isHandled(1, 3))
        assertTrue(cleared.isHandled(2, 3))
        assertEquals(3L, cleared.lastSeen["1"]) // the newest-seen marker is kept on purpose
    }

    @Test
    fun oldStateFilesWithoutRangesStillLoad() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val s = json.decodeFromString(ForwarderState.serializer(), """{"lastSeen":{"7":9},"handled":{"7":[9]}}""")
        assertTrue(s.isHandled(7, 9))
        assertTrue(s.ranges.isEmpty())
    }

    @Test
    fun parsesAmountDatesAndIds() {
        val ok = parse(spec = "50", from = "2026-11-01", to = "2026-12-01", fromId = "5", toId = "99", source = "@chan", dry = true)
        val req = (ok as BackfillParser.Result.Ok).request
        assertEquals(50, req.limit)
        assertEquals(1_793_491_200L, req.fromSec)             // 2026-11-01 00:00 UTC
        assertEquals(1_796_169_599L, req.toSec)               // 2026-12-01 23:59:59 UTC
        assertEquals(5L, req.fromId)
        assertEquals(99L, req.toId)
        assertTrue(req.dryRun)
    }

    @Test
    fun allAndDateTimeWork() {
        val req = (parse(spec = "ALL", from = "2026-11-01 08:30") as BackfillParser.Result.Ok).request
        assertTrue(req.isAll)
        assertEquals(1_793_521_800L, req.fromSec)
    }

    @Test
    fun rejectsBadInput() {
        assertTrue(parse() is BackfillParser.Result.Error)
        assertTrue(parse(spec = "0") is BackfillParser.Result.Error)
        assertTrue(parse(spec = "abc") is BackfillParser.Result.Error)
        assertTrue(parse(spec = "5", from = "01/11/2026") is BackfillParser.Result.Error)
        assertTrue(parse(from = "2026-12-02", to = "2026-12-01") is BackfillParser.Result.Error)
        assertTrue(parse(spec = "5", fromId = "x") is BackfillParser.Result.Error)
    }

    @Test
    fun datesAloneAreEnough() {
        assertTrue(parse(from = "2026-11-01") is BackfillParser.Result.Ok)
    }

    @Test
    fun matchesSourcesByUsernameIdOrTitle() {
        val all = listOf(
            SourceDesc(-1001234567890L, "Art Daily", "artdaily"),
            SourceDesc(-1009999999999L, "Cats", "")
        )
        assertEquals(2, BackfillParser.matchSources(all, "").size)
        assertEquals(1, BackfillParser.matchSources(all, "@ArtDaily").size)
        assertEquals(1, BackfillParser.matchSources(all, "cat").size)
        assertEquals(-1009999999999L, BackfillParser.matchSources(all, "9999999999").single().chatId)
        assertTrue(BackfillParser.matchSources(all, "nope").isEmpty())
    }

    @Test
    fun partialTitleMustBeUniqueAndExactTitleWins() {
        val all = listOf(
            SourceDesc(-1001L, "Art Daily", "artdaily"),
            SourceDesc(-1002L, "Cats", ""),
            SourceDesc(-1003L, "Art", "")
        )
        // "a" is in every title: ambiguous, matches nothing.
        assertTrue(BackfillParser.matchSources(all, "a").isEmpty())
        assertEquals(3, BackfillParser.ambiguousMatches(all, "a").size)
        // exact (case-insensitive) title beats the longer "Art Daily".
        assertEquals(-1003L, BackfillParser.matchSources(all, "ART").single().chatId)
        assertTrue(BackfillParser.ambiguousMatches(all, "ART").isEmpty())
        assertEquals(-1002L, BackfillParser.matchSources(all, "cat").single().chatId)
    }
}
