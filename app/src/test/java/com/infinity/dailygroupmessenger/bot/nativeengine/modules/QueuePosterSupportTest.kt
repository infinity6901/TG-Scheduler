package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuePosterSupportTest {

    @Test
    fun quietHoursParseAndWrapOverMidnight() {
        val w = QueuePosterSupport.parseQuietHours("23:30-07:00")!!
        assertTrue(w.contains(23 * 60 + 45))
        assertTrue(w.contains(3 * 60))
        assertFalse(w.contains(7 * 60))
        assertFalse(w.contains(12 * 60))
        val day = QueuePosterSupport.parseQuietHours("09.00-17.30")!!
        assertTrue(day.contains(10 * 60))
        assertFalse(day.contains(18 * 60))
    }

    @Test
    fun quietHoursRejectGarbage() {
        assertNull(QueuePosterSupport.parseQuietHours(""))
        assertNull(QueuePosterSupport.parseQuietHours("night"))
        assertNull(QueuePosterSupport.parseQuietHours("10:00-10:00"))
        assertNull(QueuePosterSupport.parseQuietHours("25:00-07:00"))
    }

    @Test
    fun hashtagsAreExtractedOnceCaseInsensitive() {
        assertEquals(
            listOf("#Cat", "#dog"),
            QueuePosterSupport.extractHashtags("look #Cat and #dog, #cat!")
        )
    }

    @Test
    fun captionModes() {
        val tags = listOf("#a", "#b")
        assertEquals("#a #b #c", QueuePosterSupport.buildCaption("hello #a #b", tags, "tags", "c"))
        assertEquals("", QueuePosterSupport.buildCaption("hello", emptyList(), "none", ""))
        assertEquals("#x", QueuePosterSupport.buildCaption("hello", tags, "none", "#x"))
        assertEquals("hello #a\n#z", QueuePosterSupport.buildCaption("hello #a", listOf("#a"), "full", "#A #z"))
        assertEquals(1024, QueuePosterSupport.buildCaption("x".repeat(3000), emptyList(), "full", "").length)
    }

    @Test
    fun planSendsKeepsDocumentsSeparateAndCapsAtTen() {
        val media = (1..12).map { MediaRef("photo", "p$it") } + MediaRef("document", "d1")
        val groups = QueuePosterSupport.planSends(media)
        assertEquals(listOf(10, 2, 1), groups.map { it.size })
        assertEquals("document", groups.last().first().type)
    }

    @Test
    fun channelRefParsing() {
        assertEquals("@mychannel", QueuePosterSupport.parseChannelRef("https://t.me/mychannel"))
        assertEquals("@mychannel", QueuePosterSupport.parseChannelRef("@mychannel"))
        assertEquals("-1001234567890", QueuePosterSupport.parseChannelRef("-1001234567890"))
        assertNull(QueuePosterSupport.parseChannelRef("no"))
    }

    @Test
    fun extractMediaAndOriginKey() {
        val msg = Json.parseToJsonElement(
            """{"photo":[{"file_id":"s","file_unique_id":"us"},{"file_id":"big","file_unique_id":"ubig"}],
               "forward_origin":{"type":"channel","chat":{"id":-100777},"message_id":9}}"""
        ).jsonObject
        val media = QueuePosterSupport.extractMedia(msg)
        assertNotNull(media)
        assertEquals("big", media!!.fileId)
        assertEquals("orig:-100777:9", QueuePosterSupport.extractOriginKey(msg))
        assertNull(QueuePosterSupport.extractMedia(Json.parseToJsonElement("""{"text":"hi"}""").jsonObject))
    }

    @Test
    fun dedupeKeysCombineGroupOriginAndFile() {
        val keys = QueuePosterSupport.dedupeKeys(
            listOf(MediaRef("photo", "f", "u1")), "g1", listOf("orig:1:2", "")
        )
        assertEquals(listOf("mg:g1", "orig:1:2", "fuid:u1"), keys)
    }
}
