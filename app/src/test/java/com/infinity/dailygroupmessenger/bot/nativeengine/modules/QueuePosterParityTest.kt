package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.testutil.FakeHttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QueuePosterParityTest {
    private lateinit var server: FakeHttpServer
    private lateinit var workDir: File
    private var now = 1_000_000_000_000L
    private var failSends = false

    private val config = QueuePosterConfig(
        adminUserIds = listOf(42L),
        targetChatId = "-100500",
        postsPerBatch = 1,
        intervalHours = 1,
        quietHoursStart = 0,
        quietHoursEnd = 0
    )
    private val log: (String, String) -> Unit = { _, _ -> }

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("queueparity").toFile()
        server = FakeHttpServer { _, method ->
            if (failSends && method.startsWith("send")) 400 to """{"ok":false,"description":"wrong file identifier"}"""
            else 200 to """{"ok":true,"result":{"message_id":1}}"""
        }
    }

    @After
    fun tearDown() {
        server.close()
        workDir.deleteRecursively()
    }

    private fun client() =
        TelegramBotApiClient("123456789:" + "A".repeat(35), "http://127.0.0.1:${server.port}")

    private fun module() = QueuePosterModule(config, workDir, clock = { now })

    private fun update(body: String) = Json.parseToJsonElement(
        """{"update_id":1,"message":{"chat":{"id":99},"from":{"id":42},$body}}"""
    ).jsonObject

    private fun photo(id: Int, unique: String, extra: String = "") =
        update(""""message_id":$id,"photo":[{"file_id":"f$id","file_unique_id":"$unique"}]$extra""")

    private fun cmd(text: String) = update(""""message_id":900,"text":"$text"""")

    private fun sent(method: String) = server.methods.count { it == method }

    @Test
    fun mediaIsSentByFileIdAndDuplicatesAreSkipped() = runBlocking {
        val m = module()
        val c = client()
        m.onUpdate(c, photo(1, "u1"), log)
        m.onUpdate(c, photo(2, "u1"), log) // same file again
        m.onUpdate(c, cmd("/post"), log)
        assertEquals(1, sent("sendPhoto"))
        assertEquals(0, sent("copyMessage"))
        m.onUpdate(c, photo(3, "u1"), log) // already posted: still deduped
        m.onUpdate(c, cmd("/post"), log)
        assertEquals(1, sent("sendPhoto"))
    }

    @Test
    fun albumPartsAreGroupedIntoOneMediaGroup() = runBlocking {
        val m = module()
        val c = client()
        m.onUpdate(c, photo(1, "a", ""","media_group_id":"g1""""), log)
        m.onUpdate(c, photo(2, "b", ""","media_group_id":"g1""""), log)
        m.onUpdate(c, cmd("/post"), log) // commands finalize buffered albums first
        assertEquals(1, sent("sendMediaGroup"))
        assertEquals(0, sent("sendPhoto"))
    }

    @Test
    fun rejectedItemIsFailedAndRetryRequeuesIt() = runBlocking {
        val m = module()
        val c = client()
        m.onUpdate(c, photo(1, "u9"), log)
        failSends = true
        m.onUpdate(c, cmd("/post"), log)
        failSends = false
        assertEquals(1, sent("sendPhoto"))
        m.onUpdate(c, cmd("/retry"), log)
        m.onUpdate(c, cmd("/post"), log)
        assertEquals(2, sent("sendPhoto"))
    }

    @Test
    fun setCommandsChangeScheduleAndPersist() = runBlocking {
        val m = module()
        val c = client()
        m.onUpdate(c, cmd("/set interval 10"), log)
        assertEquals(now + 10 * 60_000L, m.nextPostAtMs)
        m.onUpdate(c, cmd("/pause"), log)
        assertTrue(m.paused)
        val reloaded = module()
        assertTrue(reloaded.paused) // settings survived the restart
    }
}
