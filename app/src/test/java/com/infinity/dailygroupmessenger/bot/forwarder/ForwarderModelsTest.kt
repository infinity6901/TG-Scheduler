package com.infinity.dailygroupmessenger.bot.forwarder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwarderModelsTest {

    private fun info(
        kind: String = "photo",
        text: String = "",
        link: Boolean = false,
        buttons: Boolean = false,
        fwd: Boolean = false
    ) = FwdMessageInfo(kind, text, link, buttons, fwd)

    @Test
    fun plainPhotoPassesDefaults() {
        assertNull(ForwardFilter.skipReason(info(), ForwarderConfig()))
    }

    @Test
    fun mediaOnlySkipsTextButNotWhenDisabled() {
        assertEquals("not media", ForwardFilter.skipReason(info(kind = "text", text = "hi"), ForwarderConfig()))
        assertNull(ForwardFilter.skipReason(info(kind = "text", text = "hi"), ForwarderConfig(mediaOnly = false)))
    }

    @Test
    fun photosOnlySkipsVideos() {
        assertEquals("not a photo", ForwardFilter.skipReason(info(kind = "video"), ForwarderConfig(photosOnly = true)))
    }

    @Test
    fun flagsSkipLinksButtonsAndForwards() {
        assertNotNull(ForwardFilter.skipReason(info(link = true), ForwarderConfig(skipLinks = true)))
        assertNotNull(ForwardFilter.skipReason(info(buttons = true), ForwarderConfig(skipButtons = true)))
        assertNotNull(ForwardFilter.skipReason(info(fwd = true), ForwarderConfig(skipForwards = true)))
        assertNull(ForwardFilter.skipReason(info(link = true, buttons = true, fwd = true), ForwarderConfig()))
    }

    @Test
    fun skipWordsAreCaseInsensitiveAndIgnoreBlank() {
        val cfg = ForwarderConfig(skipWords = listOf(" ", "PROMO"))
        assertEquals("skip word \"PROMO\"", ForwardFilter.skipReason(info(text = "big promo today"), cfg))
        assertNull(ForwardFilter.skipReason(info(text = "nothing here"), cfg))
    }

    @Test
    fun albumIsJudgedByCombinedCaptionsAndFlags() {
        val combined = ForwardFilter.combine(listOf(info(text = "a"), info(text = "buy now", link = true)))
        assertEquals("a\nbuy now", combined.text)
        assertTrue(combined.hasLink)
        assertNotNull(ForwardFilter.skipReason(combined, ForwarderConfig(skipLinks = true)))
    }

    @Test
    fun stateTracksHandledAndNewestAndIsBounded() {
        var s = ForwarderState()
        s = s.markHandled(7, listOf(10, 11))
        assertTrue(s.isHandled(7, 10))
        assertFalse(s.isHandled(7, 12))
        assertEquals(11L, s.lastSeen["7"])
        s = s.withLastSeen(7, 5) // never moves backwards
        assertEquals(11L, s.lastSeen["7"])
        s = s.markHandled(7, (1L..6_000L).toList())
        assertEquals(ForwarderState.MAX_HANDLED_PER_CHAT, s.handled.getValue("7").size)
        assertEquals(6_000L, s.lastSeen["7"])
    }

    @Test
    fun groupingKeepsAlbumsTogetherInIdOrder() {
        data class M(val id: Long, val album: Long)
        val units = ForwardGrouping.group(
            listOf(M(5, 0), M(3, 9), M(2, 9), M(4, 9), M(1, 0)),
            { it.id }, { it.album }
        )
        assertEquals(listOf(listOf(1L), listOf(2L, 3L, 4L), listOf(5L)), units.map { u -> u.map { it.id } })
    }
}

class ForwarderRetryStateTest {
    @Test
    fun failedPostsAreRememberedAndClearedWhenHandled() {
        var s = ForwarderState().markFailed(7, listOf(10, 11))
        assertEquals(listOf(10L, 11L), s.failed["7"])
        assertEquals(11L, s.lastSeen["7"])
        s = s.markHandled(7, listOf(10))
        assertEquals(listOf(11L), s.failed["7"])
        s = s.markHandled(7, listOf(11))
        assertFalse(s.failed.containsKey("7"))
    }
}
