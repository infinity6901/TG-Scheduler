package com.infinity.dailygroupmessenger.bot.data

import android.content.Context
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * File-backed bot store. Bot configs live in `filesDir/bots_config.json` so the existing
 * `messenger_config.json` (TDLib multi-account scheduler) stays untouched.
 *
 * Every bot also gets an isolated workspace: `filesDir/bots/<id>/` with `data/`, `extra/` and a
 * materialized `bot.env` for Python scripts that read `.env` from disk.
 */
class BotStore(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val botsSerializer = ListSerializer(BotConfig.serializer())
    private val configFile: File get() = File(appContext.filesDir, CONFIG_FILE_NAME)

    fun loadBots(): List<BotConfig> = runCatching {
        if (!configFile.exists()) emptyList()
        else json.decodeFromString(botsSerializer, configFile.readText())
    }.getOrDefault(emptyList())

    fun saveBots(bots: List<BotConfig>) {
        configFile.parentFile?.mkdirs()
        configFile.writeText(json.encodeToString(botsSerializer, bots))
    }

    fun addBot(bot: BotConfig): BotConfig {
        val bots = loadBots().toMutableList()
        bots.add(bot)
        saveBots(bots)
        return bot
    }

    fun updateBot(bot: BotConfig) {
        saveBots(loadBots().map { if (it.id == bot.id) bot else it })
    }

    fun findBot(botId: String): BotConfig? = loadBots().firstOrNull { it.id == botId }

    fun deleteBot(botId: String) {
        saveBots(loadBots().filterNot { it.id == botId })
        botsRoot().resolve(botId).deleteRecursively()
    }

    fun workspaceDir(botId: String): File = botsRoot().resolve(botId).apply { mkdirs() }

    fun dataDir(botId: String): File = File(workspaceDir(botId), "data").apply { mkdirs() }

    fun extraDir(botId: String): File = File(workspaceDir(botId), "extra").apply { mkdirs() }

    /** Exported config with bot tokens and secret-looking env vars masked. */
    fun exportJson(redactSecrets: Boolean = true): String {
        val bots = if (redactSecrets) loadBots().map(::redact) else loadBots()
        return json.encodeToString(botsSerializer, bots)
    }

    fun redact(bot: BotConfig): BotConfig = bot.copy(
        botToken = SecretRedactor.redactToken(bot.botToken),
        envVars = bot.envVars.mapValues { (key, value) -> SecretRedactor.redactEnvValue(key, value) }
    )

    private fun botsRoot(): File = File(appContext.filesDir, "bots").apply { mkdirs() }

    companion object {
        const val CONFIG_FILE_NAME = "bots_config.json"
    }
}
