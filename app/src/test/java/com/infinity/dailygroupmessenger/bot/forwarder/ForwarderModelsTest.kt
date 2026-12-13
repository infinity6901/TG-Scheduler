package com.infinity.dailygroupmessenger.bot.forwarder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwarderModelsTest {

    private fun info(
        media: Boolean = true,
        photo: Boolean = true,
        text: String = "",
        links: List<String> = emptyList(),
        buttonUrls: List<String> = emptyList(),
        buttonLabels: List<String> = emptyList(),
        fwd: Boolean = false,
        doc: Boolean = false,
        fileNames: List<String> = emptyList()
    ) = FwdMessageInfo(media, photo, text, links, buttonUrls, buttonLabels, fwd, doc, fileNames)

    private val src = FwdSource("mychan", -1001234567890L)

    @Test
    fun plainPhotoPassesDefaults() {
        assertNull(ForwardFilter.skipReason(info(), ForwarderConfig()))
    }

    @Test
    fun mediaOnlySkipsTextButNotWhenDisabled() {
        assertEquals("not media", ForwardFilter.skipReason(info(media = false, photo = false, text = "hi"), ForwarderConfig()))
        assertNull(ForwardFilter.skipReason(info(media = false, photo = false, text = "hi"), ForwarderConfig(mediaOnly = false)))
    }

    @Test
    fun photosOnlySkipsVideos() {
        assertEquals("not a photo", ForwardFilter.skipReason(info(photo = false), ForwarderConfig(photosOnly = true)))
    }

    @Test
    fun documentsOnlySkipsNonDocuments() {
        assertEquals("not a document", ForwardFilter.skipReason(info(doc = false), ForwarderConfig(documentsOnly = true)))
        assertNull(ForwardFilter.skipReason(info(photo = false, doc = true, fileNames = listOf("guide.pdf")), ForwarderConfig(documentsOnly = true)))
    }

    @Test
    fun fileExtensionsFilterIsCaseInsensitiveAndHandlesLeadingDots() {
        val cfg = ForwarderConfig(documentsOnly = true, fileExtensions = listOf("pdf", ".ZIP"))
        assertNull(ForwardFilter.skipReason(info(doc = true, fileNames = listOf("Notes.PDF")), cfg))
        assertNull(ForwardFilter.skipReason(info(doc = true, fileNames = listOf("pack.zip")), cfg))
        assertEquals("file extension mismatch", ForwardFilter.skipReason(info(doc = true, fileNames = listOf("clip.mp4")), cfg))
        assertEquals("file extension mismatch", ForwardFilter.skipReason(info(doc = true, fileNames = emptyList()), cfg))
    }

    @Test
    fun requireTagsMatchesAnyTagCaseInsensitively() {
        val cfg = ForwarderConfig(requireTags = listOf("#Share", "#files"))
        assertNull(ForwardFilter.skipReason(info(text = "Here is the build #share"), cfg))
        assertNull(ForwardFilter.skipReason(info(text = "#FILES archive"), cfg))
        assertEquals("missing required tag", ForwardFilter.skipReason(info(text = "private note"), cfg))
    }

    @Test
    fun albumCombinesDocumentsAndFileNames() {
        val combined = ForwardFilter.combine(
            listOf(
                info(doc = false, text = "#share"),
                info(doc = true, fileNames = listOf("chapter1.cbz"))
            )
        )
        assertTrue(combined.isDocument)
        assertEquals(listOf("chapter1.cbz"), combined.fileNames)
        assertNull(ForwardFilter.skipReason(combined, ForwarderConfig(documentsOnly = true, requireTags = listOf("#share"), fileExtensions = listOf("cbz"))))
    }

    @Test
    fun flagsSkipLinksButtonsAndForwards() {
        assertNotNull(ForwardFilter.skipReason(info(links = listOf("https://x.example/a")), ForwarderConfig(skipLinks = true)))
        assertNotNull(ForwardFilter.skipReason(info(buttonUrls = listOf("https://x.example")), ForwarderConfig(skipButtons = true)))
        assertNotNull(ForwardFilter.skipReason(info(fwd = true), ForwarderConfig(skipForwards = true)))
        val all = info(links = listOf("https://x.example"), buttonUrls = listOf("https://x.example"), fwd = true)
        assertNull(ForwardFilter.skipReason(all, ForwarderConfig()))
    }

    @Test
    fun skipWordsAreCaseInsensitiveAndAlsoCheckButtonLabels() {
        val cfg = ForwarderConfig(skipWords = listOf(" ", "PROMO"))
        assertEquals("skip word \"PROMO\"", ForwardFilter.skipReason(info(text = "big promo today"), cfg))
        assertNotNull(ForwardFilter.skipReason(info(buttonLabels = listOf("Get Promo")), cfg))
        assertNull(ForwardFilter.skipReason(info(text = "nothing here"), cfg))
    }

    @Test
    fun longCaptionsAreSkippedOnlyWhenLimitIsSet() {
        val long = info(text = "x".repeat(141))
        assertNotNull(ForwardFilter.skipReason(long, ForwarderConfig(maxCaptionLen = 140)))
        assertNull(ForwardFilter.skipReason(long, ForwarderConfig(maxCaptionLen = 0)))
        assertNull(ForwardFilter.skipReason(info(text = "x".repeat(140)), ForwarderConfig(maxCaptionLen = 140)))
    }

    @Test
    fun linksBackToTheSourceChannelAreAllowed() {
        val cfg = ForwarderConfig(skipLinks = true, skipButtons = true)
        val own = info(
            links = listOf("https://t.me/MyChan/123", "@mychan", "https://t.me/c/1234567890/5", "https://t.me/boost/mychan"),
            buttonUrls = listOf("https://t.me/mychan")
        )
        assertNull(ForwardFilter.skipReason(own, cfg, src))
        assertNotNull(ForwardFilter.skipReason(info(links = listOf("https://t.me/otherchan")), cfg, src))
        assertNotNull(ForwardFilter.skipReason(info(links = listOf("@spammer")), cfg, src))
    }

    @Test
    fun allowListCoversDomainsHandlesAndPaths() {
        val cfg = ForwarderConfig(skipLinks = true, allowLinks = listOf("pixiv.net", "@friend", "t.me/pals"))
        assertNull(ForwardFilter.skipReason(info(links = listOf("https://www.pixiv.net/art/1")), cfg, src))
        assertNull(ForwardFilter.skipReason(info(links = listOf("@friend")), cfg, src))
        assertNull(ForwardFilter.skipReason(info(links = listOf("https://t.me/pals/9")), cfg, src))
        assertNotNull(ForwardFilter.skipReason(info(links = listOf("https://evilpixiv.net/x")), cfg, src))
        assertNotNull(ForwardFilter.skipReason(info(links = listOf("@stranger")), cfg, src))
    }

    @Test
    fun linksInTextFindsUrlsAndMentionsButNotEmailLocalParts() {
        val found = ForwardFilter.linksInText("see https://a.example/x and t.me/chan, ask @someone or mail me@host.com")
        assertTrue(found.contains("https://a.example/x"))
        assertTrue(found.contains("t.me/chan,") || found.contains("t.me/chan"))
        assertTrue(found.contains("@someone"))
        assertFalse(found.contains("@host"))
    }

    @Test
    fun bareChannelIdStripsTheSupergroupPrefix() {
        assertEquals(1234567890L, ForwardFilter.bareChannelId(-1001234567890L))
        assertEquals(1234567890L, ForwardFilter.bareChannelId(1234567890L))
    }

    @Test
    fun albumIsJudgedByCombinedCaptionsAndFlags() {
        val combined = ForwardFilter.combine(listOf(info(text = "a"), info(text = "buy now", links = listOf("https://x.example"))))
        assertEquals("a buy now", combined.text)
        assertTrue(combined.links.isNotEmpty())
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
