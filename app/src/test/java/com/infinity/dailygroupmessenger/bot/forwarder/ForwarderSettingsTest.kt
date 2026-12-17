package com.infinity.dailygroupmessenger.bot.forwarder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwarderSettingsTest {
    private val base = ForwarderConfig(sources = listOf("@a"), target = "@bot", skipWords = listOf("promo"))

    private fun ok(key: String, raw: String, cfg: ForwarderConfig = base): String =
        (ForwarderSettings.parse(key, raw, cfg) as ForwarderSettings.Parsed.Ok).value

    private fun isError(key: String, raw: String) = ForwarderSettings.parse(key, raw, base) is ForwarderSettings.Parsed.Error

    @Test
    fun nonFiniteAndHugeNumbersAreRejected() {
        assertTrue(isError("forward_delay", "NaN"))
        assertTrue(isError("forward_delay", "Infinity"))
        assertTrue(isError("backfill_delay", "-Infinity"))
        assertTrue(isError("forward_delay", "1e300"))
        assertTrue(isError("joins_delay", "99999"))
        assertEquals("3600", ok("forward_delay", "3600"))
    }

    @Test
    fun booleansAcceptCommonWords() {
        assertEquals("on", ok("media_only", "YES"))
        assertEquals("off", ok("dry_run", "0"))
        assertTrue(isError("media_only", "maybe"))
    }

    @Test
    fun numbersRoundUpAndRespectMinimums() {
        assertEquals("3", ok("forward_delay", "2.5"))
        assertEquals("0", ok("max_caption_len", "0"))
        assertTrue(isError("joins_delay", "0"))
        assertTrue(isError("forward_delay", "fast"))
    }

    @Test
    fun listsReplaceAddRemoveAndClear() {
        assertEquals("vip,ads", ok("skip_words", "VIP ads"))
        assertEquals("promo,ads", ok("skip_words", "+ads"))
        assertEquals("", ok("skip_words", "-promo"))
        assertEquals("", ok("skip_words", "none"))
        assertEquals("promo,ads", ok("skip_words", "+ADS +promo"))
    }

    @Test
    fun negativeChannelIdsAreValuesNotRemovals() {
        assertEquals("-1001234567890,@b", ok("sources", "-1001234567890 @b"))
        assertEquals("@a,@b", ok("sources", "+@b"))
        assertEquals("@a", ok("sources", "+@a"))
    }

    @Test
    fun sourcesCannotBeEmptied() {
        assertTrue(isError("sources", "none"))
        assertTrue(isError("sources", "-@a"))
    }

    @Test
    fun unknownKeyIsRejected() {
        assertTrue(isError("nope", "1"))
    }

    @Test
    fun overridesApplyOnTopOfTheSavedConfig() {
        val eff = ForwarderSettings.effective(
            base, mapOf("media_only" to "off", "skip_words" to "a,b", "target" to "@other", "forward_delay" to "7", "bogus" to "x")
        )
        assertEquals(false, eff.mediaOnly)
        assertEquals(listOf("a", "b"), eff.skipWords)
        assertEquals("@other", eff.target)
        assertEquals(7, eff.forwardDelaySec)
        assertEquals(listOf("@a"), eff.sources)
    }

    @Test
    fun displayShowsNoneForEmptyLists() {
        assertEquals("(none)", ForwarderSettings.display(base, "allow_links"))
        assertEquals("promo", ForwarderSettings.display(base, "skip_words"))
        assertEquals("on", ForwarderSettings.display(base, "media_only"))
    }

    @Test
    fun documentsOnlyRequireTagsAndFileExtsRoundTrip() {
        assertEquals("on", ok("documents_only", "yes"))
        assertEquals("on", ok("backfill_all", "yes"))
        assertEquals("#share,#files", ok("require_tags", "#Share #FILES"))
        assertEquals("pdf,zip", ok("file_exts", "PDF, zip"))
        val eff = ForwarderSettings.effective(
            base,
            mapOf("documents_only" to "on", "backfill_all" to "on", "require_tags" to "#share,#files", "file_exts" to "pdf,zip")
        )
        assertEquals(true, eff.documentsOnly)
        assertEquals(true, eff.backfillAllOnStart)
        assertEquals(listOf("#share", "#files"), eff.requireTags)
        assertEquals(listOf("pdf", "zip"), eff.fileExtensions)
    }

    @Test
    fun everyKeyHasADisplayValue() {
        ForwarderSettings.KEYS.forEach { assertTrue(it, ForwarderSettings.display(base, it).isNotEmpty()) }
    }
}
