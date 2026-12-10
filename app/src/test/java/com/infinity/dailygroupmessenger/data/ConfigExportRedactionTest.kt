package com.infinity.dailygroupmessenger.data

import com.infinity.dailygroupmessenger.model.AccountConfig
import com.infinity.dailygroupmessenger.model.AppConfig
import com.infinity.dailygroupmessenger.model.BotConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfigExportRedactionTest {
    @Test
    fun exportClearsApiHashesAndBotTokens() {
        val cfg = AppConfig(
            defaultApiHash = "default-hash",
            accounts = listOf(AccountConfig(name = "a", apiHash = "acc-hash")),
            bots = listOf(BotConfig(name = "b", token = "tok-1"), BotConfig(name = "c", token = "tok-2"))
        )
        val out = ConfigStore.redactForExport(cfg)
        assertEquals("", out.defaultApiHash)
        assertEquals(listOf(""), out.accounts.map { it.apiHash })
        assertEquals(listOf("", ""), out.bots.map { it.token })
        assertEquals(listOf("b", "c"), out.bots.map { it.name })
    }
}
