package com.infinity.dailygroupmessenger.bot.forwarder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwarderCommandsTest {
    private fun cmd(text: String) = ForwarderCommands.parse(text)

    @Test
    fun recognisesOnlyForwarderCommands() {
        assertTrue(ForwarderCommands.isForwarderCommand("/fwd"))
        assertTrue(ForwarderCommands.isForwarderCommand("/FWD@my_bot set x y"))
        assertTrue(ForwarderCommands.isForwarderCommand("/backfill 50"))
        assertFalse(ForwarderCommands.isForwarderCommand("/post"))
        assertFalse(ForwarderCommands.isForwarderCommand("hello /fwd"))
    }

    @Test
    fun simpleCommands() {
        assertEquals(FwdCommand.Status, cmd("/fwd"))
        assertEquals(FwdCommand.Pause, cmd("/fwd pause"))
        assertEquals(FwdCommand.Resume, cmd("/fwd resume"))
        assertEquals(FwdCommand.Cancel, cmd("/fwd cancel"))
        assertEquals(FwdCommand.Restart, cmd("/fwd restart"))
        assertEquals(FwdCommand.Reset("@chan"), cmd("/fwd reset @chan"))
        assertEquals(FwdCommand.Reset(""), cmd("/fwd reset"))
    }

    @Test
    fun backfillAmountDatesAndFlags() {
        val req = (cmd("/backfill 50 source=@chan dry reset from_id=7") as FwdCommand.Backfill).request
        assertEquals(50, req.limit)
        assertEquals("@chan", req.source)
        assertTrue(req.dryRun)
        assertTrue(req.reset)
        assertEquals(7L, req.fromId)
    }

    @Test
    fun backfillDateWindowWithTime() {
        val req = (cmd("/backfill from=2026-11-30T09:00 to=2026-12-06") as FwdCommand.Backfill).request
        assertTrue(req.fromSec > 0 && req.toSec > req.fromSec)
        assertTrue(req.isAll)
    }

    @Test
    fun backfillAlsoWorksUnderFwd() {
        assertTrue(cmd("/fwd backfill all") is FwdCommand.Backfill)
    }

    @Test
    fun badBackfillsAreInvalid() {
        assertTrue(cmd("/backfill") is FwdCommand.Invalid)
        assertTrue(cmd("/backfill 0") is FwdCommand.Invalid)
        assertTrue(cmd("/backfill 5 bogus=1") is FwdCommand.Invalid)
        assertTrue(cmd("/backfill 5 6") is FwdCommand.Invalid)
    }

    @Test
    fun setKeepsTheRestOfTheLineAsTheValue() {
        assertEquals(FwdCommand.SetSetting("skip_words", "+ads -promo"), cmd("/fwd set skip-words +ads -promo"))
        assertEquals(FwdCommand.SetSetting(null, ""), cmd("/fwd set"))
    }

    @Test
    fun sourceCommands() {
        assertEquals(FwdCommand.Sources("list", emptyList()), cmd("/fwd source"))
        assertEquals(FwdCommand.Sources("add", listOf("@a", "@b")), cmd("/fwd source add @a,@b"))
        assertEquals(FwdCommand.Sources("set", listOf("@a", "@b")), cmd("/fwd source set @a @b"))
        assertTrue(cmd("/fwd source add") is FwdCommand.Invalid)
        assertTrue(cmd("/fwd source wipe @a") is FwdCommand.Invalid)
    }

    @Test
    fun targetAndJoins() {
        assertEquals(FwdCommand.Target(""), cmd("/fwd target"))
        assertEquals(FwdCommand.Target("here"), cmd("/fwd target here"))
        assertEquals(FwdCommand.Joins("count", 0), cmd("/fwd joins"))
        assertEquals(FwdCommand.Joins("approve", 50), cmd("/fwd joins approve 50"))
        assertEquals(FwdCommand.Joins("approve", 0), cmd("/fwd joins approve all"))
        assertEquals(FwdCommand.Joins("stop", 0), cmd("/fwd joins stop"))
        assertTrue(cmd("/fwd joins approve") is FwdCommand.Invalid)
        assertTrue(cmd("/fwd joins approve -3") is FwdCommand.Invalid)
    }

    @Test
    fun unknownSubcommandIsInvalid() {
        assertTrue(cmd("/fwd dance") is FwdCommand.Invalid)
    }
}
