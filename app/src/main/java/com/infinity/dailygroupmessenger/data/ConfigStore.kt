package com.infinity.dailygroupmessenger.data

import android.content.Context
import com.infinity.dailygroupmessenger.bot.runtime.TokenScrubber
import com.infinity.dailygroupmessenger.model.AccountState
import com.infinity.dailygroupmessenger.model.AppConfig
import com.infinity.dailygroupmessenger.model.LogEntry
import com.infinity.dailygroupmessenger.scheduler.ScheduleCalculator
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

data class ImportOutcome(
    val config: AppConfig,
    val removedAccountIds: List<String>,
    val removedBotIds: List<String> = emptyList()
)

/**
 * File-backed store. The service, receivers, scheduler and ViewModel each create their own instance,
 * so ALL locking goes through the single process-wide [LOCK] (an instance-level @Synchronized would not
 * protect against concurrent writers and lost updates).
 */
class ConfigStore(context: Context) {

    private val appContext = context.applicationContext
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val configFile = File(appContext.filesDir, "messenger_config.json")
    private val stateFile = File(appContext.filesDir, "messenger_state.json")
    private val logsFile = File(appContext.filesDir, "messenger_logs.json")

    // ---------------------------------------------------------------- config

    fun loadConfig(): AppConfig = synchronized(LOCK) { loadConfigLocked() }

    /**
     * Non-null while the stored config could not be read (corrupt file or unavailable Keystore key).
     * Writes are refused meanwhile so an empty default can never overwrite the real file; a
     * timestamped copy of the unreadable file is kept. Call [acknowledgeResetAndAllowWrites] to
     * accept the loss explicitly (importing a config also clears it).
     */
    val loadFailure: String? get() = loadFailureMessage

    fun acknowledgeResetAndAllowWrites() {
        synchronized(LOCK) { loadFailureMessage = null }
    }

    private fun loadConfigLocked(): AppConfig {
        if (!configFile.exists()) return AppConfig.fromBotEnv()
        return try {
            val stored = SecretFiles.store.read(configFile) ?: return AppConfig.fromBotEnv()
            val config = json.decodeFromString<AppConfig>(stored.text)
            // Legacy plaintext config: re-save it encrypted straight away.
            if (stored.wasPlaintext) SecretFiles.store.write(configFile, stored.text)
            loadFailureMessage = null
            config
        } catch (e: Exception) {
            // Keep the unreadable file (once per failure, never overwriting an earlier copy) and
            // block writes so a later save cannot silently destroy the user's data.
            if (loadFailureMessage == null) {
                runCatching {
                    configFile.copyTo(
                        File(configFile.parentFile, "messenger_config.json.corrupt-${System.currentTimeMillis()}")
                    )
                }
            }
            loadFailureMessage = "Saved settings could not be read (${e.javaClass.simpleName}); " +
                "changes are not saved until you import a backup or reset."
            AppConfig()
        }
    }

    fun saveConfig(config: AppConfig) {
        synchronized(LOCK) {
            if (loadFailureMessage == null) SecretFiles.store.write(configFile, json.encodeToString(config))
        }
    }

    /** Atomic read-modify-write; use this instead of load + copy + save to avoid lost updates. */
    fun updateConfig(transform: (AppConfig) -> AppConfig): AppConfig = synchronized(LOCK) {
        val base = loadConfigLocked()
        if (loadFailureMessage != null) return@synchronized base
        val updated = transform(base)
        SecretFiles.store.write(configFile, json.encodeToString(updated))
        updated
    }

    fun exportConfigJson(redactSecrets: Boolean = true): String {
        val cfg = loadConfig()
        val out = if (redactSecrets) redactForExport(cfg) else cfg
        return json.encodeToString(out)
    }

    /**
     * Imports an exported config. Redacted fields keep their current values, login status is never
     * taken from the JSON (an imported account has no session unless it already exists here), and the
     * ids of accounts that disappear are reported so the caller can cancel their alarms.
     */
    fun importConfigJson(raw: String): Result<ImportOutcome> = runCatching {
        val parsed = json.decodeFromString<AppConfig>(raw)
        synchronized(LOCK) {
            val current = loadConfigLocked()
            val currentById = current.accounts.associateBy { it.id }

            val accounts = parsed.accounts.distinctBy { it.id }.map { imported ->
                val existing = currentById[imported.id]
                if (existing != null) {
                    imported.copy(
                        apiHash = imported.apiHash.ifBlank { existing.apiHash },
                        authorized = existing.authorized,
                        displayUser = existing.displayUser
                    )
                } else {
                    imported.copy(authorized = false, displayUser = "")
                }
            }

            // Exports redact bot tokens: keep the current token of a bot that already exists here.
            val currentBots = current.bots.associateBy { it.id }
            val bots = parsed.bots.map { imported ->
                val existing = currentBots[imported.id]
                if (imported.token.isBlank() && existing != null) imported.copy(token = existing.token) else imported
            }
            val minDelay = parsed.minDelayBetweenGroupsSec.coerceAtLeast(0)
            val merged = parsed.copy(
                bots = bots,
                defaultApiHash = parsed.defaultApiHash.ifBlank { current.defaultApiHash },
                windowStart = parsed.windowStart.takeIf { ScheduleCalculator.isValidTime(it) } ?: current.windowStart,
                windowEnd = parsed.windowEnd.takeIf { ScheduleCalculator.isValidTime(it) } ?: current.windowEnd,
                minDelayBetweenGroupsSec = minDelay,
                maxDelayBetweenGroupsSec = parsed.maxDelayBetweenGroupsSec.coerceAtLeast(minDelay),
                accounts = accounts
            )
            val keptIds = accounts.map { it.id }.toSet()
            val removed = current.accounts.map { it.id }.filterNot { it in keptIds }
            val removedBots = current.bots.map { it.id }.filterNot { id -> bots.any { it.id == id } }
            SecretFiles.store.write(configFile, json.encodeToString(merged))
            loadFailureMessage = null
            ImportOutcome(merged, removed, removedBots)
        }
    }

    // ---------------------------------------------------------------- state

    fun loadStates(): Map<String, AccountState> = synchronized(LOCK) { loadStatesLocked() }

    private fun loadStatesLocked(): Map<String, AccountState> {
        if (!stateFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, AccountState>>(stateFile.readText())
        }.getOrDefault(emptyMap())
    }

    fun updateState(accountId: String, transform: (AccountState) -> AccountState): AccountState =
        synchronized(LOCK) {
            val all = loadStatesLocked().toMutableMap()
            val current = all[accountId] ?: AccountState(accountId = accountId)
            val updated = transform(current)
            all[accountId] = updated
            writeAtomic(stateFile, json.encodeToString(all))
            updated
        }

    fun removeState(accountId: String) {
        synchronized(LOCK) {
            val all = loadStatesLocked().toMutableMap()
            if (all.remove(accountId) != null) {
                writeAtomic(stateFile, json.encodeToString(all))
            }
        }
    }

    // ---------------------------------------------------------------- logs

    fun loadLogs(): List<LogEntry> = synchronized(LOCK) { loadLogsLocked() }

    private fun loadLogsLocked(): List<LogEntry> {
        if (!logsFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<LogEntry>>(logsFile.readText())
        }.getOrDefault(emptyList())
    }

    fun appendLog(accountName: String, text: String, level: String = "INFO") {
        synchronized(LOCK) {
            val logs = loadLogsLocked().toMutableList()
            logs.add(0, LogEntry(accountName = accountName, level = level, text = TokenScrubber.scrub(text)))
            val trimmed = if (logs.size > 300) logs.subList(0, 300) else logs
            writeAtomic(logsFile, json.encodeToString(trimmed))
        }
    }

    fun clearLogs() {
        synchronized(LOCK) { writeAtomic(logsFile, "[]") }
    }

    // ---------------------------------------------------------------- TDLib session files

    fun tdlibDirFor(accountId: String): File {
        return File(File(appContext.filesDir, "tdlib"), accountId).apply { mkdirs() }
    }

    /** Deletes the whole TDLib directory of an account (database, files and the wrapped key). */
    fun wipeSessionFiles(accountId: String) {
        File(File(appContext.filesDir, "tdlib"), accountId).deleteRecursively()
    }

    /**
     * Returns the (Keystore-wrapped) database key of the account. If a NEW key had to be created while a
     * database from an older key still exists, that database can never be opened again: it is removed and
     * the account is marked as logged out instead of failing on every run with "wrong key".
     */
    fun getOrCreateDbKey(accountId: String, accountName: String? = null): ByteArray {
        val dir = tdlibDirFor(accountId)
        val loaded = DbKeyVault.loadOrCreate(dir)
        if (loaded.fresh) {
            val dbDir = File(dir, "db")
            if (dbDir.list()?.isNotEmpty() == true) {
                dbDir.deleteRecursively()
                File(dir, "files").deleteRecursively()
                val name = listOfNotNull(
                    accountName,
                    loadConfig().accounts.firstOrNull { it.id == accountId }?.name,
                    accountId
                ).first()
                updateConfig { cfg ->
                    cfg.copy(accounts = cfg.accounts.map {
                        if (it.id == accountId) it.copy(authorized = false, displayUser = "") else it
                    })
                }
                appendLog(name, "Saved session could not be decrypted; please log in again.", "WARN")
            }
        }
        return loaded.key
    }

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            if (tmp.exists()) check(tmp.delete()) { "Unable to remove temporary config file: ${tmp.name}" }
        }
    }

    companion object {
        /** Process-wide lock shared by every ConfigStore instance. */
        private val LOCK = Any()

        @Volatile
        private var loadFailureMessage: String? = null

        /** Removes every credential (API hashes and daily bot tokens) from a config that is about to be shared. */
        fun redactForExport(cfg: AppConfig): AppConfig = cfg.copy(
            defaultApiHash = "",
            accounts = cfg.accounts.map { it.copy(apiHash = "") },
            bots = cfg.bots.map { it.copy(token = "") }
        )
    }
}

