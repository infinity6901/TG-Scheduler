package com.infinity.dailygroupmessenger.bot.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenScrubberTest {

    private val token = "123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"

    @Test
    fun `scrubs telegram bot tokens`() {
        val scrubbed = TokenScrubber.scrub("GET https://api.telegram.org/bot$token/getMe failed")
        assertFalse(scrubbed.contains(token))
        assertTrue(scrubbed.contains(TokenScrubber.PLACEHOLDER))
    }

    @Test
    fun `leaves ordinary text untouched`() {
        val text = "Delivered 3 of 4 messages to -1001234567890"
        assertEquals(text, TokenScrubber.scrub(text))
    }
}
