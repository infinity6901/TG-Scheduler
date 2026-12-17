package com.infinity.dailygroupmessenger.bot.data

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One bot in a backup file: its config plus the Python script and helper modules it needs. */
@Serializable
data class BotBackupEntry(
    val bot: BotConfig,
    val script: String? = null,
    val helpers: Map<String, String> = emptyMap()
)

@Serializable
data class BotBackupFile(
    val version: Int = BotBackup.VERSION,
    val exportedAtMs: Long = 0,
    val bots: List<BotBackupEntry> = emptyList()
)

/** What a restore will do, computed without touching any files. */
class RestorePlan(
    val bots: List<BotConfig>,
    /** Bot id -> script source to write. */
    val scripts: Map<String, String>,
    /** Bot id -> helper file name -> source. */
    val helpers: Map<String, Map<String, String>>,
    /** Ids of bots that already existed and are being overwritten (stop them first). */
    val updatedIds: Set<String>,
    val added: Int,
    val skipped: Int,
    val warnings: List<String>
)

/**
 * Backup and restore of bot definitions. Secrets never leave the device: bot tokens, secret-looking
 * env values and anything shaped like a bot token (also inside scripts) are replaced by placeholders on
 * export, and a restore keeps the existing secret when the file only has a placeholder.
 */
object BotBackup {
    const val VERSION = 1
    const val MAX_FILE_BYTES = 8 * 1024 * 1024
    const val MAX_SOURCE_CHARS = 512 * 1024
    const val MAX_HELPERS_PER_BOT = 50
    private const val MAX_BOTS = 100

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val BOT_ID = Regex("[A-Za-z0-9_-]{1,128}")
    private val HELPER_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}\\.py")

    /** Returns the backup JSON and warnings about scripts that had to be altered. */
    fun create(entries: List<BotBackupEntry>, nowMs: Long): Pair<String, List<String>> {
        val warnings = mutableListOf<String>()
        val redacted = entries.map { entry ->
            val name = entry.bot.name.ifBlank { entry.bot.id }
            val script = entry.script?.let { scrubSource(it, "script of $name", warnings) }
            val helpers = entry.helpers.mapValues { (file, text) -> scrubSource(text, "$file of $name", warnings) }
            BotBackupEntry(redactBot(entry.bot), script, helpers)
        }
        return json.encodeToString(BotBackupFile(VERSION, nowMs, redacted)) to warnings
    }

    /** @throws IllegalArgumentException with a user-readable message when the file is unusable. */
    fun parse(raw: String): BotBackupFile {
        require(raw.length <= MAX_FILE_BYTES) { "Backup file is too large" }
        val file = try {
            json.decodeFromString<BotBackupFile>(raw)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("This is not a bot backup file", e)
        }
        require(file.version in 1..VERSION) { "This backup was made by a newer app version" }
        require(file.bots.size <= MAX_BOTS) { "Backup contains too many bots" }
        return file
    }

    fun plan(existing: List<BotConfig>, file: BotBackupFile): RestorePlan {
        val byId = existing.associateBy { it.id }.toMutableMap()
        val order = existing.map { it.id }.toMutableList()
        val scripts = mutableMapOf<String, String>()
        val helpers = mutableMapOf<String, Map<String, String>>()
        val updated = mutableSetOf<String>()
        val warnings = mutableListOf<String>()
        var added = 0
        var skipped = 0

        for (entry in file.bots) {
            val incoming = entry.bot
            if (!BOT_ID.matches(incoming.id)) {
                skipped++
                continue
            }
            val old = byId[incoming.id]
            val label = incoming.name.ifBlank { incoming.id }
            if (old == null) {
                added++
                order += incoming.id
                // Imported bots start switched off so nothing runs with missing secrets.
                byId[incoming.id] = withSecrets(incoming, null).copy(enabled = false)
                if (needsSecrets(incoming)) warnings += "$label: enter its token/secrets before starting"
            } else {
                updated += incoming.id
                byId[incoming.id] = withSecrets(incoming, old).copy(enabled = old.enabled)
            }
            val isNew = old == null
            entry.script?.let { text ->
                val redacted = text.contains(SecretRedactor.TOKEN_PLACEHOLDER)
                when {
                    text.length > MAX_SOURCE_CHARS -> warnings += "$label: script too large, skipped"
                    redacted && !isNew -> warnings += "$label: kept your current script (the backup's copy had a token removed)"
                    else -> {
                        scripts[incoming.id] = text
                        if (redacted) warnings += "$label: script contains <REDACTED_TOKEN>; edit it before starting"
                    }
                }
            }
            val safeHelpers = entry.helpers.filter { (name, text) ->
                // A redacted helper must not replace the working copy of an existing bot.
                HELPER_NAME.matches(name) && text.length <= MAX_SOURCE_CHARS &&
                    (isNew || !text.contains(SecretRedactor.TOKEN_PLACEHOLDER))
            }.entries.take(MAX_HELPERS_PER_BOT).associate { it.key to it.value }
            if (safeHelpers.size < entry.helpers.size) warnings += "$label: some helper files were skipped"
            if (safeHelpers.isNotEmpty()) helpers[incoming.id] = safeHelpers
        }
        val bots = order.mapNotNull { byId[it] }
        return RestorePlan(bots, scripts, helpers, updated, added, skipped, warnings)
    }

    private fun needsSecrets(bot: BotConfig) =
        bot.envVars.any { (key, _) -> SecretRedactor.isSecretKey(key) } || bot.engine == BotEngineType.KOTLIN_NATIVE

    private fun redactBot(bot: BotConfig): BotConfig = bot.copy(
        botToken = "",
        envVars = bot.envVars.mapValues { (key, value) -> SecretRedactor.redactEnvValue(key, value) },
        moduleConfigJson = SecretRedactor.redactToken(bot.moduleConfigJson)
    )

    private fun isRedacted(value: String) =
        value.contains(SecretRedactor.PLACEHOLDER) || value.contains(SecretRedactor.TOKEN_PLACEHOLDER)

    /** Takes secrets from [old] wherever [incoming] only carries a placeholder or nothing. */
    private fun withSecrets(incoming: BotConfig, old: BotConfig?): BotConfig {
        val env = incoming.envVars.mapValues { (key, value) ->
            if (isRedacted(value)) old?.envVars?.get(key).orEmpty() else value
        }
        return incoming.copy(
            botToken = if (incoming.botToken.isBlank() || isRedacted(incoming.botToken)) old?.botToken.orEmpty() else incoming.botToken,
            envVars = env,
            moduleConfigJson = if (isRedacted(incoming.moduleConfigJson)) old?.moduleConfigJson ?: "{}" else incoming.moduleConfigJson
        )
    }

    private fun scrubSource(text: String, label: String, warnings: MutableList<String>): String {
        val scrubbed = SecretRedactor.redactToken(text)
        if (scrubbed != text) warnings += "$label contained a bot token; it was removed from the backup"
        return scrubbed
    }
}
