package com.infinity.dailygroupmessenger.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.infinity.dailygroupmessenger.bot.data.BotHostSettings
import com.infinity.dailygroupmessenger.bot.data.BotHostSettingsStore
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.data.HeartbeatMode
import com.infinity.dailygroupmessenger.bot.data.WakeLockMode
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotLogLine
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import com.infinity.dailygroupmessenger.bot.service.BotWindowScheduler
import com.infinity.dailygroupmessenger.bot.runtime.TokenScrubber
import com.infinity.dailygroupmessenger.bot.service.BotHostService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.infinity.dailygroupmessenger.bot.data.BotBackup
import com.infinity.dailygroupmessenger.bot.data.BotBackupEntry
import com.infinity.dailygroupmessenger.bot.data.RestorePlan
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/** Result of a live `getMe` token check. */
data class TokenTestResult(val ok: Boolean, val message: String)

/**
 * UI state + actions for the Bots tab. Hosted-bot runtime state lives in the process-wide
 * [BotManager], so this ViewModel only mirrors it and performs persistence/SAF work.
 */
class BotsViewModel(application: Application) : AndroidViewModel(application) {

    private val store = BotStore(application)

    private val _bots = MutableStateFlow(store.loadBots())
    val bots: StateFlow<List<BotConfig>> = _bots.asStateFlow()

    private val hostSettingsStore = BotHostSettingsStore.get(application)

    /** Doze keep-alive + CPU wake-lock settings; BotHostService reacts to changes live. */
    val hostSettings: StateFlow<BotHostSettings> = hostSettingsStore.settings

    fun setHeartbeat(mode: HeartbeatMode) = hostSettingsStore.update { it.copy(heartbeat = mode) }

    fun setWakeLock(mode: WakeLockMode) = hostSettingsStore.update { it.copy(wakeLock = mode) }

    val runningStates: StateFlow<Map<String, BotRunState>> = BotManager.states
    val runningCount: StateFlow<Int> = BotManager.runningCount

    private val _tokenTest = MutableStateFlow<TokenTestResult?>(null)
    val tokenTest: StateFlow<TokenTestResult?> = _tokenTest.asStateFlow()

    private val _importMessage = MutableStateFlow<String?>(null)
    val importMessage: StateFlow<String?> = _importMessage.asStateFlow()

    fun refresh() {
        _bots.value = store.loadBots()
        // Bots were added, edited or removed: keep the run-window alarm in step.
        BotWindowScheduler.reschedule(getApplication())
    }

    fun logsFor(botId: String): StateFlow<List<BotLogLine>> = BotManager.logsFor(botId)

    fun clearLogs(botId: String) = BotManager.clearLogs(botId)

    fun logFileText(botId: String): String = BotManager.logFileText(botId)

    fun addBot(bot: BotConfig) {
        store.addBot(bot)
        if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
            store.removeLegacyEnvFile(bot.id)
        }
        refresh()
        if (bot.enabled) startBot(bot)
    }

    fun updateBot(bot: BotConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val wasRunning = BotManager.isRunning(bot.id)
            // Wait for the old runner to really stop: two runners polling one token => 409 conflict.
            if (wasRunning) BotManager.stopAndJoin(bot.id)
            store.updateBot(bot)
            if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
                store.removeLegacyEnvFile(bot.id)
            }
            refresh()
            if (bot.enabled && (wasRunning || bot.autoStartOnBoot)) startBot(bot)
        }
    }

    fun deleteBot(botId: String) {
        viewModelScope.launch(Dispatchers.IO) { deleteBotNow(botId) }
    }

    private suspend fun deleteBotNow(botId: String) {
        // The workspace is removed below: the runner must be fully gone first.
        BotManager.stopAndJoin(botId)
        store.deleteBot(botId)
        refresh()
    }

    fun toggleBot(bot: BotConfig, enabled: Boolean) {
        val updated = bot.copy(enabled = enabled)
        store.updateBot(updated)
        refresh()
        if (updated.enabled) startBot(updated) else BotManager.stop(updated.id)
    }

    fun startBot(bot: BotConfig) {
        BotHostService.start(getApplication<Application>(), listOf(bot.id))
        BotManager.start(getApplication<Application>(), bot)
    }

    fun startAll() {
        val enabled = _bots.value.filter { it.enabled }
        if (enabled.isEmpty()) return
        BotHostService.start(getApplication<Application>(), enabled.map { it.id })
        enabled.forEach { BotManager.start(getApplication<Application>(), it) }
    }

    fun stopAll() {
        BotManager.stopAll()
    }

    fun testToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            _tokenTest.value = TokenTestResult(false, "Token is empty")
            return
        }
        _tokenTest.value = null
        viewModelScope.launch(Dispatchers.IO) {
            _tokenTest.value = try {
                val me = TelegramBotApiClient(trimmed).getMe()
                val handle = me.username?.let { "@$it" } ?: me.firstName ?: me.id.toString()
                TokenTestResult(true, "OK · $handle")
            } catch (e: Exception) {
                TokenTestResult(false, TokenScrubber.scrub(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun clearTokenTest() {
        _tokenTest.value = null
    }

    private val _backupMessage = MutableStateFlow<String?>(null)
    val backupMessage: StateFlow<String?> = _backupMessage.asStateFlow()
    private val _pendingRestore = MutableStateFlow<RestorePlan?>(null)
    val pendingRestore: StateFlow<RestorePlan?> = _pendingRestore.asStateFlow()

    fun clearBackupMessage() {
        _backupMessage.value = null
    }

    fun cancelRestore() {
        _pendingRestore.value = null
    }

    /** Writes every bot (config, script and helper modules; no secrets) to a SAF-picked file. */
    fun exportBackup(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val entries = store.loadBots().map { bot ->
                    BotBackupEntry(bot, script = readSource(store.scriptFile(bot.id)), helpers = readHelpers(bot.id))
                }
                val (raw, warnings) = BotBackup.create(entries, System.currentTimeMillis())
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                    ?.use { it.write(raw.toByteArray(Charsets.UTF_8)) }
                    ?: error("Cannot write to the selected location")
                entries.size to warnings
            }
            _backupMessage.value = result.fold(
                { (count, warnings) -> "Backed up $count bot(s). Tokens and secrets are not included.${bulletList(warnings)}" },
                { "Backup failed: ${TokenScrubber.scrub(it.message ?: it.javaClass.simpleName)}" }
            )
        }
    }

    /** Reads a backup file and stages a restore plan for the user to confirm. */
    fun prepareRestore(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val raw = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.use { readCapped(it, BotBackup.MAX_FILE_BYTES) }
                    ?: error("Cannot open the selected file")
                BotBackup.plan(store.loadBots(), BotBackup.parse(raw))
            }.onSuccess { plan ->
                if (plan.bots.isEmpty()) _backupMessage.value = "The backup contains no bots."
                else _pendingRestore.value = plan
            }.onFailure {
                _backupMessage.value = "Restore failed: ${TokenScrubber.scrub(it.message ?: it.javaClass.simpleName)}"
            }
        }
    }

    fun applyRestore() {
        val plan = _pendingRestore.value ?: return
        _pendingRestore.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                plan.updatedIds.forEach { BotManager.stopAndJoin(it) }
                store.saveBots(plan.bots)
                plan.scripts.forEach { (id, text) ->
                    store.scriptFile(id).apply { parentFile?.mkdirs() }.writeText(text)
                }
                plan.helpers.forEach { (id, files) ->
                    files.forEach { (name, text) -> File(store.extraDir(id), name).writeText(text) }
                }
            }
            refresh()
            _backupMessage.value = result.fold(
                {
                    "Restored: ${plan.added} added, ${plan.updatedIds.size} updated" +
                        (if (plan.skipped > 0) ", ${plan.skipped} skipped" else "") +
                        ". Newly added bots are switched off until you enable them; updated bots keep their on/off state.${bulletList(plan.warnings)}"
                },
                { "Restore failed: ${TokenScrubber.scrub(it.message ?: it.javaClass.simpleName)}" }
            )
        }
    }

    private fun readSource(file: File): String? =
        file.takeIf { it.isFile && it.length() <= BotBackup.MAX_SOURCE_CHARS * 4L }?.readText()

    private fun readHelpers(botId: String): Map<String, String> =
        store.extraDir(botId).listFiles { f -> f.isFile && f.name.endsWith(".py") }.orEmpty()
            .sortedBy { it.name }
            .take(BotBackup.MAX_HELPERS_PER_BOT)
            .mapNotNull { f -> readSource(f)?.let { f.name to it } }
            .toMap()

    private fun readCapped(input: InputStream, max: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            require(total <= max) { "Backup file is too large" }
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun bulletList(lines: List<String>): String =
        if (lines.isEmpty()) "" else "\n\n" + lines.take(8).joinToString("\n") { "• $it" } +
            (if (lines.size > 8) "\n• …and ${lines.size - 8} more" else "")

    fun clearImportMessage() {
        _importMessage.value = null
    }

    /** Copies a SAF-picked `.py` into the bot workspace and records its display name. */
    fun importScript(bot: BotConfig, uri: Uri, displayName: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val target = store.scriptFile(bot.id)
                val written = getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    ImportSupport.copyBounded(input, target, ImportSupport.MAX_SCRIPT_BYTES)
                } ?: error("Cannot open the selected file")
                check(written > 0) { "The selected file is empty" }
            }
            if (result.isFailure) {
                val why = result.exceptionOrNull()?.message ?: "could not read the selected .py file"
                _importMessage.value = "Import failed: ${TokenScrubber.scrub(why)}"
                return@launch
            }
            val name = displayName?.takeIf { it.isNotBlank() } ?: "script.py"
            // Re-read the bot: the snapshot passed in may be stale and must not overwrite newer edits.
            store.updateBot((store.findBot(bot.id) ?: bot).copy(pythonScriptFileName = name))
            refresh()
            _importMessage.value = "Imported $name (${readableSize(store.scriptFile(bot.id))})"
        }
    }

    /** Copies a SAF-picked file into `extra/` so helper modules are importable. */
    fun importHelper(bot: BotConfig, uri: Uri, displayName: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            // The display name comes from the content provider: never use it as a path unchecked.
            val name = ImportSupport.sanitizeHelperName(displayName?.takeIf { it.isNotBlank() } ?: "helper.py")
            if (name == null) {
                _importMessage.value =
                    "Import failed: helper files must be plain .py names (letters, digits, _ . -)"
                return@launch
            }
            val extra = store.extraDir(bot.id)
            val target = File(extra, name)
            val result = runCatching {
                check(ImportSupport.isInside(extra, target)) { "Unsafe helper path" }
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    ImportSupport.copyBounded(input, target, ImportSupport.MAX_HELPER_BYTES)
                } ?: error("Cannot open the selected file")
            }
            _importMessage.value = if (result.isSuccess) {
                "Imported helper $name"
            } else {
                "Import failed: ${TokenScrubber.scrub(result.exceptionOrNull()?.message ?: "could not read $name")}"
            }
        }
    }

    /** Reads a `.env` file via SAF and returns its parsed key/value pairs. */
    fun readEnvFile(uri: Uri, onParsed: (Map<String, String>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val parsed = runCatching {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.use { ImportSupport.readTextBounded(it, ImportSupport.MAX_ENV_BYTES) }.orEmpty()
                store.parseEnv(text)
            }.getOrDefault(emptyMap())
            withContext(Dispatchers.Main) {
                if (parsed.isEmpty()) {
                    _importMessage.value = "No KEY=VALUE pairs found in the selected .env file"
                } else {
                    onParsed(parsed)
                    _importMessage.value = "Imported ${parsed.size} env var(s)"
                }
            }
        }
    }

    fun parseEnvText(text: String): Map<String, String> = store.parseEnv(text)

    private fun readableSize(file: File): String {
        val bytes = runCatching { file.length() }.getOrDefault(0L)
        return when {
            bytes >= 1_048_576 -> "${bytes / 1_048_576} MB"
            bytes >= 1_024 -> "${bytes / 1_024} KB"
            else -> "$bytes B"
        }
    }
}
