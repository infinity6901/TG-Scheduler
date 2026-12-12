package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderBridge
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

class QueuePosterForwarderCommandTest {
    private lateinit var server: FakeHttpServer
    private lateinit var workDir: File
    private val calls = ArrayList<String>()
    private val config = QueuePosterConfig(adminUserIds = listOf(42L), targetChatId = "-100500")
    private val log: (String, String) -> Unit = { _, _ -> }

    @Before
    fun setUp() {
        workDir = Files.createTempDirectory("fwdcmd").toFile()
        server = FakeHttpServer { _, _ -> 200 to """{"ok":true,"result":{"message_id":1,"id":7,"username":"my_poster"}}""" }
    }

    @After
    fun tearDown() {
        server.close()
        workDir.deleteRecursively()
    }

    private fun client() = TelegramBotApiClient("123456789:" + "A".repeat(35), "http://127.0.0.1:${server.port}")

    private fun update(from: Long, text: String) = Json.parseToJsonElement(
        """{"update_id":1,"message":{"message_id":9,"chat":{"id":99},"from":{"id":$from},"text":"$text"}}"""
    ).jsonObject

    private fun module(bridge: ForwarderBridge) = QueuePosterModule(config, workDir, forwarder = bridge)

    @Test
    fun adminFwdCommandIsPassedToTheForwarderAndAnswered() = runBlocking {
        val m = module { text, poster -> calls += "$text|$poster"; "FORWARDER OK" }
        m.onUpdate(client(), update(42, "/fwd status"), log)
        assertEquals(listOf("/fwd status|my_poster"), calls)
        assertEquals(1, server.methods.count { it == "sendMessage" })
    }

    @Test
    fun backfillIsPassedToo() = runBlocking {
        val m = module { text, _ -> calls += text; "ok" }
        m.onUpdate(client(), update(42, "/backfill 50 dry"), log)
        assertEquals(listOf("/backfill 50 dry"), calls)
    }

    @Test
    fun nonAdminsCannotDriveTheForwarder() = runBlocking {
        val m = module { text, _ -> calls += text; "ok" }
        m.onUpdate(client(), update(7, "/fwd pause"), log)
        assertTrue(calls.isEmpty())
        assertEquals(0, server.methods.count { it == "sendMessage" })
    }

    @Test
    fun noForwarderRunningStillGetsAnAnswer() = runBlocking {
        val m = module { _, _ -> null }
        m.onUpdate(client(), update(42, "/fwd"), log)
        assertEquals(1, server.methods.count { it == "sendMessage" })
    }
}
