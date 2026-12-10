package com.infinity.dailygroupmessenger.bot.runtime

import com.infinity.dailygroupmessenger.service.BotAlerts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BotLogFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun appendsAndReadsBackOldestFirst() {
        val log = BotLogFile(File(tmp.root, "logs"))
        log.append("bot-1", "INFO", "first")
        log.append("bot-1", "ERROR", "second\nline")
        val text = log.read("bot-1")
        assertTrue(text.indexOf("first") < text.indexOf("second line"))
        assertTrue(text.contains("ERROR"))
    }

    @Test
    fun rotatesAtTheSizeLimitAndKeepsOnePreviousFile() {
        val dir = File(tmp.root, "logs")
        val log = BotLogFile(dir, maxBytes = 200)
        repeat(30) { log.append("b", "INFO", "line number $it padding padding") }
        val files = dir.list()!!.sorted()
        assertEquals(listOf("b.log", "b.log.1"), files)
        assertTrue(File(dir, "b.log").length() < 400)
        assertTrue(log.read("b").contains("line number 29"))
    }

    @Test
    fun readIsCappedToTheLastChars() {
        val log = BotLogFile(File(tmp.root, "logs"))
        repeat(50) { log.append("b", "INFO", "x".repeat(40)) }
        assertEquals(100, log.read("b", maxChars = 100).length)
    }

    @Test
    fun logLinesNeverLeakOtherBotsFiles() {
        val dir = File(tmp.root, "logs")
        val log = BotLogFile(dir)
        log.append("../evil", "INFO", "x")
        assertFalse(dir.list()!!.any { it.contains("..") || it.contains("/") })
    }

    @Test
    fun alertMessagesAreReadable() {
        assertEquals("Poster stopped: bad token", BotAlerts.message("Poster", "bad token"))
        assertEquals("A bot stopped and will not restart on its own.", BotAlerts.message(" ", null))
    }
}
