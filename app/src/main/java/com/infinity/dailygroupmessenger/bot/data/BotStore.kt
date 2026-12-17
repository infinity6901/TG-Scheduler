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

    /**
     * Non-null while the stored bot list could not be read. Writes are refused meanwhile (an empty
     * list must never overwrite the real, merely unreadable, file); a timestamped copy of the file is
     * kept. Call [acknowledgeResetAndAllowWrites] to accept the loss explicitly.
     */
    val loadFailure: String? get() = loadFailureMessage

    fun acknowledgeResetAndAllowWrites() {
        synchronized(LOCK) { loadFailureMessage = null }
    }

    fun loadBots(): List<BotConfig> = synchronized(LOCK) {
        try {
            val stored = SecretFiles.store.read(configFile)
            if (stored == null) {
                loadFailureMessage = null
                emptyList()
            } else {
                val bots = json.decodeFromString(botsSerializer, stored.text).filter { BOT_ID_PATTERN.matches(it.id) }
                if (stored.wasPlaintext) {
                    // Legacy plaintext bot list: re-save it encrypted and drop the old plaintext env files.
                    SecretFiles.store.write(configFile, stored.text)
                    bots.forEach { removeLegacyEnvFile(it.id) }
                }
                loadFailureMessage = null
                bots
            }
        } catch (e: Exception) {
            if (loadFailureMessage == null) {
                runCatching {
                    configFile.copyTo(File(configFile.parentFile, "$CONFIG_FILE_NAME.corrupt-${System.currentTimeMillis()}"))
                }
            }
            loadFailureMessage = "Saved bots could not be read (${e.javaClass.simpleName}); " +
                "changes are not saved until you restore a backup or reset."
            emptyList()
        }
    }

    fun saveBots(bots: List<BotConfig>) {
        require(bots.all { BOT_ID_PATTERN.matches(it.id) }) { INVALID_BOT_ID_MESSAGE }
        synchronized(LOCK) {
            if (loadFailureMessage == null) {
                SecretFiles.store.write(configFile, json.encodeToString(botsSerializer, bots))
            }
        }
    }

    fun addBot(bot: BotConfig): BotConfig = synchronized(LOCK) {
        val bots = loadBots().toMutableList()
        bots.add(bot)
        saveBots(bots)
        bot
    }

    fun updateBot(bot: BotConfig) {
        synchronized(LOCK) { saveBots(loadBots().map { if (it.id == bot.id) bot else it }) }
    }

    fun findBot(botId: String): BotConfig? = loadBots().firstOrNull { it.id == botId }

    fun deleteBot(botId: String) {
        require(BOT_ID_PATTERN.matches(botId)) { INVALID_BOT_ID_MESSAGE }
        synchronized(LOCK) {
            if (loadBots().none { it.id == botId } && loadFailureMessage != null) return
            saveBots(loadBots().filterNot { it.id == botId })
        }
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
        // Redact ANY non-blank token (a malformed one would slip past the token regex).
        botToken = if (bot.botToken.isBlank()) "" else SecretRedactor.TOKEN_PLACEHOLDER,
        envVars = bot.envVars.mapValues { (key, value) -> SecretRedactor.redactEnvValue(key, value) }
    )

    private fun safeBotId(botId: String): String {
        require(BOT_ID_PATTERN.matches(botId)) { INVALID_BOT_ID_MESSAGE }
        return botId
    }

    private fun botsRoot(): File = File(appContext.filesDir, "bots").apply { mkdirs() }

    companion object {
        /** One process-wide lock: the ViewModel, service and receivers each create their own store. */
        private val LOCK = Any()

        @Volatile
        private var loadFailureMessage: String? = null

        const val CONFIG_FILE_NAME = "bots_config.json"
        private val BOT_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
        private const val INVALID_BOT_ID_MESSAGE = "Bot id contains unsupported path characters"
    }
}
