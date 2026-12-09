package com.infinity.dailygroupmessenger.bot.nativeengine

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class TelegramBotApiClientTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()

    private val rateLimited =
        """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":1}}"""
    private val okMessage = """{"ok":true,"result":{"message_id":7}}"""

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
    }

    @After
    fun tearDown() = server.stop(0)

    private fun respondWith(handler: (Int) -> Pair<Int, String>) {
        server.createContext("/") { ex ->
            val (code, body) = handler(hits.incrementAndGet())
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    private fun client() =
        TelegramBotApiClient("123456789:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw", "http://127.0.0.1:${server.address.port}")

    @Test
    fun sendMessageWaitsOutRateLimitAndRetries() = runBlocking {
        respondWith { n -> if (n == 1) 429 to rateLimited else 200 to okMessage }
        val result = client().sendMessage("1", "hi")
        assertEquals("7", result["message_id"]!!.jsonPrimitive.content)
        assertEquals(2, hits.get())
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
        assertEquals(1 + TelegramBotApiClient.MAX_RATE_LIMIT_RETRIES, hits.get())
    }

    @Test
    fun getUpdatesRateLimitIsLeftToThePollingLoop() = runBlocking {
        respondWith { 429 to rateLimited }
        try {
            client().getUpdates()
            fail("expected rate limit")
        } catch (e: TelegramRateLimitException) {
            assertEquals(1, hits.get())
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
