package com.infinity.dailygroupmessenger.bot.nativeengine

import com.infinity.dailygroupmessenger.bot.model.KeywordRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeFiltersTest {

    @Test
    fun `clean copy requires every hashtag`() {
        assertTrue(CleanCopyFilter.allows("new post #cats", listOf("#cats"), emptyList()))
        assertTrue(CleanCopyFilter.allows("new post cats", listOf("cats"), emptyList()))
        assertFalse(CleanCopyFilter.allows("new post", listOf("#cats"), emptyList()))
        assertFalse(CleanCopyFilter.allows("cats and dogs #cats", listOf("#cats", "#dogs"), listOf("birds")))
    }

    @Test
    fun `clean copy blocks forbidden words case-insensitively`() {
        assertFalse(CleanCopyFilter.allows("BUY SPAM now #deal", listOf("#deal"), listOf("spam")))
        assertTrue(CleanCopyFilter.allows("BUY COFFEE now #deal", listOf("#deal"), listOf("spam")))
    }

    @Test
    fun `caption strips, keeps, and appends a footer`() {
        assertEquals("original\n\n-- footer --", CleanCopyFilter.buildCaption("original", false, "-- footer --"))
        assertEquals("-- footer --", CleanCopyFilter.buildCaption("original", true, "-- footer --"))
        assertEquals("original", CleanCopyFilter.buildCaption("original", false, ""))
        assertEquals("", CleanCopyFilter.buildCaption("original", true, ""))
        assertNull(CleanCopyFilter.buildCaption(null, false, ""))
    }

    @Test
    fun `keyword matcher supports substring and regex`() {
        assertTrue(KeywordMatcher.matches("hello", false, "HELLO there"))
        assertFalse(KeywordMatcher.matches("hello", false, "goodbye"))
        assertTrue(KeywordMatcher.matches("^hi\\b", true, "hi there"))
        assertFalse(KeywordMatcher.matches("^hi\\b", true, "this hi"))
        assertFalse(KeywordMatcher.matches("[", true, "invalid regex is ignored"))
    }

    @Test
    fun `keyword cooldown is per chat and per rule`() {
        val rules = listOf(KeywordRule(pattern = "price", replyText = "DM me", cooldownSec = 60))
        val cooldowns = mutableMapOf<String, Long>()

        assertNotNull(KeywordMatcher.firstMatch(rules, "what price?", "chat-a", 1_000L, cooldowns))
        assertNull(KeywordMatcher.firstMatch(rules, "what price?", "chat-a", 30_000L, cooldowns))
        assertNotNull(KeywordMatcher.firstMatch(rules, "what price?", "chat-b", 30_000L, cooldowns))
        assertNotNull(KeywordMatcher.firstMatch(rules, "what price?", "chat-a", 62_000L, cooldowns))
    }

    @Test
    fun `zero cooldown always matches`() {
        val rules = listOf(KeywordRule(pattern = "yo", replyText = "hi", cooldownSec = 0))
        val cooldowns = mutableMapOf<String, Long>()
        assertNotNull(KeywordMatcher.firstMatch(rules, "yo", "c", 1L, cooldowns))
        assertNotNull(KeywordMatcher.firstMatch(rules, "yo", "c", 1L, cooldowns))
    }
}
