package com.infinity.dailygroupmessenger.bot.data

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BotBackupTest {
    private val token = "123456789:ABCdefGHIjklMNOpqrSTUvwxYZ_0123456789"

    private fun pyBot(id: String = "bot1", env: Map<String, String> = mapOf("API_KEY" to "k-123", "MODE" to "fast")) =
        BotConfig(id = id, name = "Py $id", engine = BotEngineType.PYTHON_SCRIPT, envVars = env, botToken = token)

    private fun backupOf(entry: BotBackupEntry) = BotBackup.parse(BotBackup.create(listOf(entry), 1L).first)

    @Test
    fun exportRemovesSecretsButKeepsPlainSettings() {
        val (raw, _) = BotBackup.create(listOf(BotBackupEntry(pyBot())), 1L)
        assertFalse(raw.contains(token))
        assertFalse(raw.contains("k-123"))
        assertTrue(raw.contains("fast"))
    }

    @Test
    fun scriptTokensAreScrubbedWithAWarning() {
        val entry = BotBackupEntry(pyBot(), script = "TOKEN = \"$token\"\nprint(1)")
        val (raw, warnings) = BotBackup.create(listOf(entry), 1L)
        assertFalse(raw.contains(token))
        assertEquals(1, warnings.size)
    }

    @Test
    fun restoreKeepsExistingSecretsForKnownBots() {
        val existing = pyBot()
        val plan = BotBackup.plan(listOf(existing), backupOf(BotBackupEntry(pyBot(env = mapOf("API_KEY" to "other", "MODE" to "slow")))))
        val restored = plan.bots.single()
        assertEquals(token, restored.botToken)
        assertEquals("k-123", restored.envVars["API_KEY"])
        assertEquals("slow", restored.envVars["MODE"])
        assertEquals(setOf("bot1"), plan.updatedIds)
        assertEquals(0, plan.added)
    }

    @Test
    fun newBotsComeInDisabledWithoutSecrets() {
        val plan = BotBackup.plan(emptyList(), backupOf(BotBackupEntry(pyBot("fresh"), script = "print(1)")))
        val bot = plan.bots.single()
        assertFalse(bot.enabled)
        assertEquals("", bot.botToken)
        assertEquals("", bot.envVars["API_KEY"])
        assertEquals(1, plan.added)
        assertEquals("print(1)", plan.scripts["fresh"])
        assertTrue(plan.warnings.isNotEmpty())
    }

    @Test
    fun redactedScriptDoesNotOverwriteAnExistingOne() {
        val entry = BotBackupEntry(pyBot(), script = "T = \"$token\"")
        val plan = BotBackup.plan(listOf(pyBot()), backupOf(entry))
        assertTrue(plan.scripts.isEmpty())
    }

    @Test
    fun unsafeIdsAndHelperNamesAreSkipped() {
        val file = BotBackupFile(
            bots = listOf(
                BotBackupEntry(pyBot("../evil")),
                BotBackupEntry(pyBot("ok"), helpers = mapOf("good.py" to "x=1", "../bad.py" to "x", "notpy.txt" to "x"))
            )
        )
        val plan = BotBackup.plan(emptyList(), file)
        assertEquals(1, plan.skipped)
        assertEquals(listOf("ok"), plan.bots.map { it.id })
        assertEquals(setOf("good.py"), plan.helpers["ok"]?.keys)
    }

    @Test
    fun badFilesGiveReadableErrors() {
        assertThrows(IllegalArgumentException::class.java) { BotBackup.parse("not json") }
        assertThrows(IllegalArgumentException::class.java) { BotBackup.parse("""{"version":99,"bots":[]}""") }
    }
}
