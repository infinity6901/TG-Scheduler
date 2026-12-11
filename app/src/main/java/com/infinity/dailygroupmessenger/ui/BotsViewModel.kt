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
import java.io.File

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
            store.writeEnvFile(bot.id, bot.envVars)
        }
        refresh()
        if (bot.enabled) startBot(bot)
    }

    fun updateBot(bot: BotConfig) {
        val wasRunning = BotManager.isRunning(bot.id)
        if (wasRunning) BotManager.stop(bot.id)
        store.updateBot(bot)
        if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
            store.writeEnvFile(bot.id, bot.envVars)
        }
        refresh()
        if (bot.enabled && (wasRunning || bot.autoStartOnBoot)) startBot(bot)
    }

    fun deleteBot(botId: String) {
        BotManager.stop(botId)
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
        BotHostService.start(getApplication<Application>())
        BotManager.start(getApplication<Application>(), bot)
    }

    fun startAll() {
        val enabled = _bots.value.filter { it.enabled }
        if (enabled.isEmpty()) return
        BotHostService.start(getApplication<Application>())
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

    fun clearImportMessage() {
        _importMessage.value = null
    }

    /** Copies a SAF-picked `.py` into the bot workspace and records its display name. */
    fun importScript(bot: BotConfig, uri: Uri, displayName: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val target = store.scriptFile(bot.id)
                target.parentFile?.mkdirs()
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Cannot open the selected file")
                target.length() > 0
            }.getOrDefault(false)
            if (!ok) {
                _importMessage.value = "Import failed: could not read the selected .py file"
                return@launch
            }
            val name = displayName?.takeIf { it.isNotBlank() } ?: "script.py"
            store.updateBot(bot.copy(pythonScriptFileName = name))
            refresh()
            _importMessage.value = "Imported $name (${readableSize(store.scriptFile(bot.id))})"
        }
    }

    /** Copies a SAF-picked file into `extra/` so helper modules are importable. */
    fun importHelper(bot: BotConfig, uri: Uri, displayName: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val name = displayName?.takeIf { it.isNotBlank() } ?: "helper.py"
            val ok = runCatching {
                val target = File(store.extraDir(bot.id), name)
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Cannot open the selected file")
                true
            }.getOrDefault(false)
            _importMessage.value =
                if (ok) "Imported helper $name" else "Import failed: could not read $name"
        }
    }

    /** Reads a `.env` file via SAF and returns its parsed key/value pairs. */
    fun readEnvFile(uri: Uri, onParsed: (Map<String, String>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val parsed = runCatching {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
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
