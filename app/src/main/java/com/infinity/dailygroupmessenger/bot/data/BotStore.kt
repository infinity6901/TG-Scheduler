package com.infinity.dailygroupmessenger.bot.data

import android.content.Context
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.pythonengine.RuntimeCompanion
import com.infinity.dailygroupmessenger.data.SecretFiles
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * File-backed bot store. Bot configs live in `filesDir/bots_config.json` so the existing
 * `messenger_config.json` (TDLib multi-account scheduler) stays untouched.
 *
 * The file is encrypted with an Android Keystore key (see [SecretFiles]); a legacy plaintext file is
 * migrated on first read. Every bot also gets a workspace: `filesDir/bots/<id>/` with `data/` and `extra/`.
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
        val stored = SecretFiles.store.read(configFile)
        if (stored == null) emptyList()
        else {
            val bots = json.decodeFromString(botsSerializer, stored.text).filter { BOT_ID_PATTERN.matches(it.id) }
            if (stored.wasPlaintext) {
                // Legacy plaintext bot list: re-save it encrypted and drop the old plaintext env files.
                SecretFiles.store.write(configFile, stored.text)
                bots.forEach { removeLegacyEnvFile(it.id) }
            }
            bots
        }
    }.getOrDefault(emptyList())

    fun saveBots(bots: List<BotConfig>) {
        require(bots.all { BOT_ID_PATTERN.matches(it.id) }) { INVALID_BOT_ID_MESSAGE }
        SecretFiles.store.write(configFile, json.encodeToString(botsSerializer, bots))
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
        require(BOT_ID_PATTERN.matches(botId)) { INVALID_BOT_ID_MESSAGE }
        saveBots(loadBots().filterNot { it.id == botId })
        botsRoot().resolve(botId).deleteRecursively()
        RuntimeCompanion.requestDeleteBotData(appContext, botId)
    }

    fun workspaceDir(botId: String): File = botsRoot().resolve(safeBotId(botId)).apply { mkdirs() }

    fun dataDir(botId: String): File = File(workspaceDir(botId), "data").apply { mkdirs() }

    fun extraDir(botId: String): File = File(workspaceDir(botId), "extra").apply { mkdirs() }

    fun scriptFile(botId: String): File = File(workspaceDir(botId), "script.py")

    fun envFile(botId: String): File = File(workspaceDir(botId), "bot.env")

    /**
     * Older versions wrote the bot's env vars (tokens included) to a plaintext `bot.env`. Nothing reads
     * that file any more (the runtime receives the env directly), so it is removed.
     */
    fun removeLegacyEnvFile(botId: String) {
        runCatching { envFile(botId).delete() }
    }

    /** Parses a `.env` file body into key/value pairs, ignoring blanks and `#` comments. */
    fun parseEnv(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val withoutExport = line.removePrefix("export ").trim()
            val idx = withoutExport.indexOf('=')
            if (idx <= 0) return@forEach
            val key = withoutExport.substring(0, idx).trim()
            var value = withoutExport.substring(idx + 1).trim()
            if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                value = value.substring(1, value.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            } else if (value.length >= 2 && value.startsWith('\'') && value.endsWith('\'')) {
                value = value.substring(1, value.length - 1)
            }
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    /** Exported config with bot tokens and secret-looking env vars masked. */
    fun exportJson(redactSecrets: Boolean = true): String {
        val bots = if (redactSecrets) loadBots().map(::redact) else loadBots()
        return json.encodeToString(botsSerializer, bots)
    }

    fun redact(bot: BotConfig): BotConfig = bot.copy(
        botToken = SecretRedactor.redactToken(bot.botToken),
        envVars = bot.envVars.mapValues { (key, value) -> SecretRedactor.redactEnvValue(key, value) }
    )

    private fun safeBotId(botId: String): String {
        require(BOT_ID_PATTERN.matches(botId)) { INVALID_BOT_ID_MESSAGE }
        return botId
    }

    private fun botsRoot(): File = File(appContext.filesDir, "bots").apply { mkdirs() }

    companion object {
        const val CONFIG_FILE_NAME = "bots_config.json"
        private val BOT_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
        private const val INVALID_BOT_ID_MESSAGE = "Bot id contains unsupported path characters"
    }
}
