package com.infinity.dailygroupmessenger.bot.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretRedactorTest {

    private val sampleToken = "123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"

    @Test
    fun `secret-looking keys are detected case-insensitively`() {
        assertTrue(SecretRedactor.isSecretKey("BOT_TOKEN"))
        assertTrue(SecretRedactor.isSecretKey("api_hash"))
        assertTrue(SecretRedactor.isSecretKey("PASSWORD"))
        assertTrue(SecretRedactor.isSecretKey("client_secret"))
        assertTrue(SecretRedactor.isSecretKey("session_cookie"))
        assertFalse(SecretRedactor.isSecretKey("BOT_NAME"))
        assertFalse(SecretRedactor.isSecretKey("MESSAGE"))
    }

    @Test
    fun `secret env values are fully masked`() {
        assertEquals(SecretRedactor.PLACEHOLDER, SecretRedactor.redactEnvValue("API_HASH", "deadbeef"))
        assertEquals(SecretRedactor.PLACEHOLDER, SecretRedactor.redactEnvValue("bot_token", sampleToken))
    }

    @Test
    fun `non-secret env values keep their text but tokens are scrubbed`() {
        val result = SecretRedactor.redactEnvValue("CHAT_ID", "url=bot$sampleToken")
        assertFalse(result.contains(sampleToken))
        assertTrue(result.contains(SecretRedactor.TOKEN_PLACEHOLDER))
    }

    @Test
    fun `bot token inside a URL is redacted`() {
        val out = SecretRedactor.redactToken("https://api.telegram.org/bot$sampleToken/sendMessage")
        assertTrue(out.contains("https://api.telegram.org/bot${SecretRedactor.TOKEN_PLACEHOLDER}/sendMessage"))
        assertFalse(out.contains(sampleToken))
    }
}
