package com.infinity.dailygroupmessenger.bot.nativeengine

import com.infinity.dailygroupmessenger.bot.testutil.FakeHttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class TelegramBotApiClientTest {
    private var server: FakeHttpServer? = null

    private val rateLimited =
        """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":1}}"""
    private val okMessage = """{"ok":true,"result":{"message_id":7}}"""

    @After
    fun tearDown() {
        server?.close()
    }

    private fun respondWith(handler: (Int) -> Pair<Int, String>) {
        server = FakeHttpServer { hit, _ -> handler(hit) }
    }

    private fun hits() = server!!.hitCount

    private fun client() = TelegramBotApiClient(
        "123456789:" + "A".repeat(35),
        "http://127.0.0.1:${server!!.port}"
    )

    @Test
    fun sendMessageWaitsOutRateLimitAndRetries() = runBlocking {
        respondWith { n -> if (n == 1) 429 to rateLimited else 200 to okMessage }
        val result = client().sendMessage("1", "hi")
        assertEquals("7", result["message_id"]!!.jsonPrimitive.content)
        assertEquals(2, hits())
    }

    @Test
    fun sendMessageGivesUpAfterMaxRetries() = runBlocking {
        respondWith { 429 to rateLimited }
        try {
            client().sendMessage("1", "hi")
            fail("expected rate limit")
        } catch (e: TelegramRateLimitException) {
            assertEquals(1L, e.retryAfterSec)
        }
        assertEquals(1 + TelegramBotApiClient.MAX_RATE_LIMIT_RETRIES, hits())
    }

    @Test
    fun getUpdatesRateLimitIsLeftToThePollingLoop() = runBlocking {
        respondWith { 429 to rateLimited }
        try {
            client().getUpdates()
            fail("expected rate limit")
        } catch (e: TelegramRateLimitException) {
            assertEquals(1, hits())
        }
    }

    @Test
    fun unauthorizedIsAnApiExceptionAndConflictIsDistinct() = runBlocking {
        respondWith { n ->
            if (n == 1) 401 to """{"ok":false,"error_code":401,"description":"Unauthorized"}"""
            else 409 to """{"ok":false,"error_code":409,"description":"Conflict: terminated by other getUpdates request"}"""
        }
        try {
            client().getMe()
            fail("expected 401")
        } catch (e: TelegramApiException) {
            assertEquals(401, e.code)
        }
        try {
            client().getUpdates()
            fail("expected 409")
        } catch (e: TelegramConflictException) {
            // expected
        }
    }
}
