package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Coroutine `delay()` uses the monotonic clock, which pauses in CPU deep sleep. The heartbeat nudge
 * must therefore fire overdue posts based on the wall clock alone.
 */
class QueuePosterHeartbeatTest {
    private lateinit var server: HttpServer
    private lateinit var workDir: File
    private val paths = ConcurrentLinkedQueue<String>()
    private var now = 1_000_000_000_000L

    private val config = QueuePosterConfig(
        adminUserIds = listOf(42L),
        targetChatId = "-100500",
        postsPerBatch = 1,
        intervalHours = 1,
        quietHoursStart = 0,
        quietHoursEnd = 0 // start == end disables quiet hours
    )

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("queueposter").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            paths.add(ex.requestURI.path.substringAfterLast('/'))
            val bytes = """{"ok":true,"result":{"message_id":1}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        workDir.deleteRecursively()
    }

    private fun client() =
        TelegramBotApiClient("123456789:" + "A".repeat(35), "http://127.0.0.1:${server.address.port}")

    private fun adminPost(messageId: Int) = Json.parseToJsonElement(
        """{"update_id":$messageId,"message":{"message_id":$messageId,"chat":{"id":99},"from":{"id":42},"text":"post $messageId"}}"""
    ).jsonObject

    private fun copies() = paths.count { it == "copyMessage" }

    @Test
    fun heartbeatFlushesOverduePostByWallClock() = runBlocking {
        val module = QueuePosterModule(config, workDir, clock = { now })
        val client = client()
        val log: (String, String) -> Unit = { _, _ -> }
        module.onUpdate(client, adminPost(5), log)

        // Not yet due: 30 minutes later nothing is posted.
        now += 30 * 60_000L
        module.onHeartbeat(client, log, now)
        assertEquals(0, copies())

        // Device "slept" past the interval without the ticker running: heartbeat posts it.
        now += 31 * 60_000L
        assertTrue(module.isFlushDue(now))
        module.onHeartbeat(client, log, now)
        assertEquals(1, copies())

        // Immediately after, it is not due again (no double flush).
        module.onHeartbeat(client, log, now)
        assertEquals(1, copies())
    }

    @Test
    fun nextPostTimeAndDueBoundary() {
        val module = QueuePosterModule(config, workDir, clock = { now })
        val next = now + 3_600_000L
        assertEquals(next, module.nextPostAtMs)
        assertFalse(module.isFlushDue(next - 1))
        assertTrue(module.isFlushDue(next))
    }

    @Test
    fun regularTickAndHeartbeatTogetherFlushOnce() = runBlocking {
        val module = QueuePosterModule(config, workDir, clock = { now })
        val client = client()
        val log: (String, String) -> Unit = { _, _ -> }
        module.onUpdate(client, adminPost(6), log)
        module.onUpdate(client, adminPost(7), log)
        now += 61 * 60_000L

        module.onTick(client, log)
        module.onHeartbeat(client, log, now)
        assertEquals(1, copies()) // postsPerBatch = 1, and the second call found nothing due
    }
}
